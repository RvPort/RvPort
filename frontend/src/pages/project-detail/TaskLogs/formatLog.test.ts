import { expect, it } from 'vitest'

import { displayLine, formatLog } from './formatLog'

it('formats nested records without losing duplicate keys, numeric precision, empty values or order', () => {
  const line = '[STDOUT] {"z":[{},[],false,null,-1.1e-3],"a":9007199254740993,"a":2}'
  const result = formatLog(line, 31)
  expect(result.rows).toEqual([
    '[STDOUT] {',
    '  "z": [',
    '    {},',
    '    [],',
    '    false,',
    '    null,',
    '    -1.1e-3',
    '  ],',
    '  "a": 9007199254740993,',
    '  "a": 2',
    '}'
  ])
  expect(result.numbers).toEqual(Array(11).fill(31))
})
it('decodes string escapes once and maps search hits and later raw lines', () => {
  const line = '[STDERR] {"message":"行一\\r\\n行二 \\"quoted\\"\\tC:\\\\new"}'
  const view = formatLog([line, 'plain', line].join('\n'), 201)
  expect(view.text).toContain('  "message": "行一\n    行二 "quoted"\tC:\\new"')
  expect(view.numbers).toEqual([201, 201, 201, 201, 202, 203, 203, 203, 203])
  expect(displayLine(view, 201, 'QUOTED')).toBe(3)
  expect(displayLine(view, 202, '')).toBe(5)
  expect(displayLine(view, 203, '\\r')).toBe(6)
  expect(displayLine(view, 204, '')).toBeUndefined()
})
it('keeps plain text, incomplete streams, extreme depth and blank lines intact', () => {
  const raw = [
    '',
    '[100%] Build',
    'plain \\n',
    '[STDOUT] {"msg":',
    '{bad}',
    '[INFO] {"a":1}',
    '['.repeat(66) + ']'.repeat(66),
    ''
  ].join('\n')
  expect(formatLog(raw, 1).text).toBe(raw)
  expect(formatLog('[1,2]', 1).text).toBe('[\n  1,\n  2\n]')
})
