import { loader } from '@monaco-editor/react'
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api.js'
import editorWorker from 'monaco-editor/esm/vs/editor/editor.worker?worker'
import jsonWorker from 'monaco-editor/esm/vs/language/json/json.worker?worker'

import githubLight from './themes/github-light.json'

import 'monaco-editor/esm/vs/basic-languages/cpp/cpp.contribution.js'
import 'monaco-editor/esm/vs/basic-languages/shell/shell.contribution.js'
import 'monaco-editor/esm/vs/language/json/monaco.contribution.js'

interface MonacoEnvironmentConfig {
  getWorker: (_moduleId: string, label: string) => Worker
}

const monacoGlobal = self as typeof self & { MonacoEnvironment?: MonacoEnvironmentConfig }

monacoGlobal.MonacoEnvironment = {
  getWorker(_moduleId, label) {
    if (label === 'json') return new jsonWorker()

    return new editorWorker()
  }
}

const logRules: [RegExp, string][] = [
  [/\[\s*\d{1,3}%\]/, 'logProgress'],
  [/\b(?:ERROR|FATAL|FAILED|Failed|error)\b/, 'logError'],
  [/\b(?:WARN|WARNING|warning)\b/, 'logWarning'],
  [/\b(?:PASSED|Passed|SUCCESS|SUCCEEDED)\b/, 'logSuccess'],
  [/\w+/, '']
]
const jsonRules: [RegExp, string][] = [
  [/"(?:[^"\\]|\\.)*"(?=\s*:)/, 'logKey'],
  [/"(?:[^"\\]|\\.)*"/, 'logString'],
  [/-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?(?=\s*(?:[,}\]]|$))/, 'logNumber'],
  [/\b(?:true|false|null)\b/, 'logLiteral']
]
for (const id of ['rvport-log', 'rvport-log-json']) {
  monaco.languages.register({ id })
  monaco.languages.setMonarchTokensProvider(id, {
    defaultToken: '',
    tokenizer: { root: id === 'rvport-log' ? logRules : [...jsonRules, ...logRules] }
  })
}

monaco.editor.defineTheme('rvport-light', {
  base: 'vs',
  inherit: true,
  rules: [
    { token: 'logKey', foreground: '0550AE' },
    { token: 'logString', foreground: '0A6437' },
    { token: 'logNumber', foreground: '8250DF' },
    { token: 'logLiteral', foreground: '9A4600' },
    { token: 'logProgress', foreground: '167147' },
    { token: 'logSuccess', foreground: '167147' },
    { token: 'logWarning', foreground: '925400' },
    { token: 'logError', foreground: 'B42318' }
  ],
  colors: {
    'scrollbarSlider.activeBackground': '#1c1f3547',
    'scrollbarSlider.background': '#1c1f3529',
    'scrollbarSlider.hoverBackground': '#1c1f3547'
  }
})

monaco.editor.defineTheme('github-light', githubLight as monaco.editor.IStandaloneThemeData)

loader.config({ monaco })
