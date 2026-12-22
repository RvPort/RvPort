import { readFileSync } from 'node:fs'
import { compileString } from 'sass'
import { expect, it } from 'vitest'

it('disables position transitions for overlays in reduced motion mode', () => {
  const css = compileString(readFileSync('src/styles/animation.scss', 'utf8')).css
  expect(css).toMatch(
    /@media \(prefers-reduced-motion: reduce\)\s*{\s*\*,[^{}]*{\s*[^{}]*transition-duration: 0s !important;/
  )
})
