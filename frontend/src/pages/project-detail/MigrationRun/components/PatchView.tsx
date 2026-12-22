import { lazy, Suspense, useMemo } from 'react'
import type { DiffOnMount } from '@monaco-editor/react'

import ContentState from '@/components/ContentState'
import { sourceLanguage } from '@/utils/sourceLanguage'

import { createPatchModels, type PatchLine } from '../patch'

import styles from '../index.module.scss'

const Editor = lazy(async () => {
  const [, { DiffEditor }] = await Promise.all([
    import('@/components/MonacoEditor/configureMonaco'),
    import('@monaco-editor/react')
  ])
  return { default: DiffEditor }
})

export default function PatchView({
  path,
  lines,
  split
}: {
  path: string
  lines: PatchLine[]
  split: boolean
}) {
  const { hasCode, original, modified } = useMemo(() => createPatchModels(lines), [lines])
  const setLineNumbers: DiffOnMount = (editor) => {
    editor.getOriginalEditor().updateOptions({
      ariaLabel: '修改前源码',
      lineNumbers: (line) => String(original.lineNumbers[line - 1] ?? '')
    })
    editor.getModifiedEditor().updateOptions({
      ariaLabel: '修改后源码',
      lineNumbers: (line) => String(modified.lineNumbers[line - 1] ?? '')
    })
  }

  if (!hasCode) return <ContentState description={lines[0]?.text ?? '此文件暂无代码差异'} compact />
  return (
    <div
      className={styles.patch}
      aria-label={split ? '并排代码差异' : '单列代码差异'}
      role="region"
    >
      <Suspense fallback={<ContentState kind="loading" description="正在加载代码编辑器" compact />}>
        <Editor
          height="100%"
          language={sourceLanguage(path)}
          theme="github-light"
          original={original.value}
          modified={modified.value}
          onMount={setLineNumbers}
          // 卸载时不销毁 model：DiffEditorWidget dispose 顺序早于 model 重置会抛
          // "TextModel got disposed before DiffEditorWidget model got reset"
          //（切文件/退出审查时控制台报错）。model 由 monaco 全局管理，保留无泄漏影响。
          keepCurrentOriginalModel
          keepCurrentModifiedModel
          options={{
            automaticLayout: true,
            readOnly: true,
            originalEditable: false,
            fontSize: 13,
            minimap: { enabled: false },
            occurrencesHighlight: 'off',
            renderLineHighlight: 'line',
            renderOverviewRuler: false,
            renderSideBySide: split,
            useInlineViewWhenSpaceIsLimited: false,
            scrollBeyondLastLine: false,
            wordWrap: 'on'
          }}
        />
      </Suspense>
    </div>
  )
}
