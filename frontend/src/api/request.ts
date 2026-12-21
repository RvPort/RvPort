import type { AxiosError, AxiosRequestConfig, InternalAxiosRequestConfig } from 'axios'
import axios from 'axios'

import { useAuthStore } from '@/store'
import {
  getAuthGeneration,
  isAuthGenerationCurrent,
  SessionChangedError,
  subscribeAuthSession
} from '@/store/authSession'
import type { ApiErrorResponse, ApiResponse } from '@/types'
import { feedback } from '@/utils/feedback'

interface CsrfTokenResponse {
  headerName: string
  parameterName: string
  token: string
}

interface RequestConfig extends AxiosRequestConfig {
  authGeneration?: number
  skipCsrf?: boolean
  suppressAuthRedirect?: boolean
  suppressErrorToast?: boolean
}

const UNSAFE_METHODS = new Set(['post', 'put', 'patch', 'delete'])

export const DEFAULT_REQUEST_TIMEOUT_MS = 300_000

export const requestClient = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL ?? '/api',
  timeout: DEFAULT_REQUEST_TIMEOUT_MS,
  withCredentials: true,
  headers: { 'Content-Type': 'application/json' }
})

// 多个写请求可共用一次令牌读取。失败会经过令牌和各写请求的响应拦截器。
interface CsrfFeedback {
  notify: boolean
  handled: boolean
}

interface CsrfConfig extends RequestConfig {
  getCsrfFeedback?: () => CsrfFeedback
}

let csrfToken: CsrfTokenResponse | null = null
let csrfRead: { promise: Promise<CsrfTokenResponse>; feedback: CsrfFeedback } | null = null

subscribeAuthSession(() => {
  csrfToken = null
  csrfRead = null
})

function shouldAttachCsrf(config: InternalAxiosRequestConfig) {
  const requestConfig = config as InternalAxiosRequestConfig & RequestConfig
  const method = (config.method ?? 'get').toLowerCase()
  return !requestConfig.skipCsrf && UNSAFE_METHODS.has(method)
}

async function getCsrfToken(notify: boolean) {
  if (csrfToken) return csrfToken
  if (csrfRead) {
    csrfRead.feedback.notify ||= notify
    return csrfRead.promise
  }

  const generation = getAuthGeneration()
  const feedbackState = { notify, handled: false }
  const config: CsrfConfig = { skipCsrf: true, getCsrfFeedback: () => feedbackState }
  const pending = requestClient
    .get<unknown, CsrfTokenResponse>('/auth/csrf', config)
    .then((token) => {
      if (!isAuthGenerationCurrent(generation)) throw new SessionChangedError()
      csrfToken = token
      return token
    })
    .finally(() => {
      if (csrfRead?.promise === pending) csrfRead = null
    })

  csrfRead = { promise: pending, feedback: feedbackState }
  return pending
}

function setHeader(config: InternalAxiosRequestConfig, name: string, value: string) {
  if (typeof config.headers.set === 'function') {
    config.headers.set(name, value)
  } else {
    config.headers[name] = value
  }
}

requestClient.interceptors.request.use(async (config: InternalAxiosRequestConfig) => {
  const ownedConfig = config as InternalAxiosRequestConfig & RequestConfig
  ownedConfig.authGeneration ??= getAuthGeneration()
  if (!isAuthGenerationCurrent(ownedConfig.authGeneration)) throw new SessionChangedError()
  if (shouldAttachCsrf(config)) {
    const token = await getCsrfToken(!ownedConfig.suppressErrorToast)
    if (!isAuthGenerationCurrent(ownedConfig.authGeneration)) throw new SessionChangedError()
    setHeader(config, token.headerName, token.token)
  }
  return config
})

requestClient.interceptors.response.use(
  (response) => {
    const generation = (response.config as RequestConfig).authGeneration
    if (generation !== undefined && !isAuthGenerationCurrent(generation))
      throw new SessionChangedError()
    const res = response.data as ApiResponse
    return res.data as never
  },
  async (error: AxiosError<ApiErrorResponse>) => {
    if (axios.isCancel(error)) return Promise.reject(error)
    const status = error.response?.status
    const responseData = error.response?.data
    const requestConfig = (error.config ?? {}) as CsrfConfig
    if (
      error instanceof SessionChangedError ||
      (requestConfig.authGeneration !== undefined &&
        !isAuthGenerationCurrent(requestConfig.authGeneration))
    ) {
      return Promise.reject(new SessionChangedError())
    }
    const read = requestConfig.getCsrfFeedback?.()
    if (read?.handled) return Promise.reject(error)
    if (read) read.handled = true
    const notify = read?.notify ?? !requestConfig.suppressErrorToast
    const message = responseData?.error?.message ?? responseData?.message ?? error.message

    if (status === 401) {
      useAuthStore.getState().logout()
      if (notify) {
        feedback.error(message || '登录已失效，请重新登录')
      }
      if (!requestConfig.suppressAuthRedirect && window.location.pathname !== '/login') {
        window.location.href = '/login'
      }
    } else if (status === 403) {
      const errorCode = responseData?.error?.code ?? responseData?.code
      if (errorCode === 'PASSWORD_CHANGE_REQUIRED') {
        if (window.location.pathname !== '/force-change-password') {
          window.location.href = '/force-change-password'
        }
        return Promise.reject(error)
      }
      if (notify) feedback.error(message || '没有权限执行此操作')
    } else if (notify) {
      feedback.error(message || '网络异常，请稍后重试')
    }
    return Promise.reject(error)
  }
)

const request = {
  get<T>(url: string, config?: RequestConfig) {
    return requestClient.get<unknown, T>(url, {
      ...config,
      authGeneration: getAuthGeneration()
    } as RequestConfig)
  },
  post<T>(url: string, data?: unknown, config?: RequestConfig) {
    return requestClient.post<unknown, T>(url, data, {
      ...config,
      authGeneration: getAuthGeneration()
    } as RequestConfig)
  },
  put<T>(url: string, data?: unknown, config?: RequestConfig) {
    return requestClient.put<unknown, T>(url, data, {
      ...config,
      authGeneration: getAuthGeneration()
    } as RequestConfig)
  },
  patch<T>(url: string, data?: unknown, config?: RequestConfig) {
    return requestClient.patch<unknown, T>(url, data, {
      ...config,
      authGeneration: getAuthGeneration()
    } as RequestConfig)
  },
  delete<T>(url: string, config?: RequestConfig) {
    return requestClient.delete<unknown, T>(url, {
      ...config,
      authGeneration: getAuthGeneration()
    } as RequestConfig)
  }
}

export function resetRequestClientForTests() {
  csrfToken = null
  csrfRead = null
}

export default request
