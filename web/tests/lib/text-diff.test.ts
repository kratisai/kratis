import { describe, expect, it } from 'vitest'

import { buildUnifiedPatch, diffLines, summarizeDiff } from '@/lib/text-diff'

describe('diffLines', () => {
  it('returns a shared context for unchanged lines', () => {
    expect(diffLines('a\nb\nc', 'a\nb\nc')).toEqual([
      { kind: 'context', text: 'a' },
      { kind: 'context', text: 'b' },
      { kind: 'context', text: 'c' },
    ])
  })

  it('marks a single edited line as a delete plus an add', () => {
    expect(diffLines('a\nb\nc', 'a\nB\nc')).toEqual([
      { kind: 'context', text: 'a' },
      { kind: 'del', text: 'b' },
      { kind: 'add', text: 'B' },
      { kind: 'context', text: 'c' },
    ])
  })

  it('trims shared prefix and suffix around a change', () => {
    expect(diffLines('start\nsame1\nsame2\nend', 'start\nchanged1\nchanged2\nend')).toEqual([
      { kind: 'context', text: 'start' },
      { kind: 'del', text: 'same1' },
      { kind: 'del', text: 'same2' },
      { kind: 'add', text: 'changed1' },
      { kind: 'add', text: 'changed2' },
      { kind: 'context', text: 'end' },
    ])
  })

  it('keeps add and del order deterministic when mixed', () => {
    expect(diffLines('a\nb', 'a\nc\nd')).toEqual([
      { kind: 'context', text: 'a' },
      { kind: 'del', text: 'b' },
      { kind: 'add', text: 'c' },
      { kind: 'add', text: 'd' },
    ])
  })

  it('handles pure addition from empty input', () => {
    expect(diffLines('', 'a\nb')).toEqual([
      { kind: 'add', text: 'a' },
      { kind: 'add', text: 'b' },
    ])
  })

  it('handles pure deletion to empty output', () => {
    expect(diffLines('a\nb', '')).toEqual([
      { kind: 'del', text: 'a' },
      { kind: 'del', text: 'b' },
    ])
  })

  it('treats empty string as zero lines', () => {
    expect(diffLines('', '')).toEqual([])
  })

  it('trims trailing newlines so a trailing newline does not count as a line', () => {
    expect(diffLines('a\n', 'a\n')).toEqual([{ kind: 'context', text: 'a' }])
  })

  it('handles whitespace-only input', () => {
    expect(diffLines('   ', '   ')).toEqual([{ kind: 'context', text: '   ' }])
  })

  it('drains remaining old lines when the new side runs out first', () => {
    expect(diffLines('x\ny', 'a\nx')).toEqual([
      { kind: 'add', text: 'a' },
      { kind: 'context', text: 'x' },
      { kind: 'del', text: 'y' },
    ])
  })

  it('finds minimal edit script across interleaved changes', () => {
    expect(diffLines('one\ntwo\nthree\nfour', 'one\nTWO\nthree\nFOUR')).toEqual([
      { kind: 'context', text: 'one' },
      { kind: 'del', text: 'two' },
      { kind: 'add', text: 'TWO' },
      { kind: 'context', text: 'three' },
      { kind: 'del', text: 'four' },
      { kind: 'add', text: 'FOUR' },
    ])
  })

  it('falls back to full replacement when the middle exceeds the LCS cap', () => {
    const oldLines = Array.from({ length: 3100 }, (_, i) => `old-${i}`)
    const newLines = Array.from({ length: 3100 }, (_, i) => `new-${i}`)
    const result = diffLines(oldLines.join('\n'), newLines.join('\n'))
    expect(result.filter((line) => line.kind === 'del')).toHaveLength(3100)
    expect(result.filter((line) => line.kind === 'add')).toHaveLength(3100)
    expect(result.filter((line) => line.kind === 'context')).toHaveLength(0)
  })

  it('still diffs a lopsided middle whose cell count stays under the cap', () => {
    const oldLines = Array.from({ length: 5000 }, (_, i) => `old-${i}`)
    const newLines = ['old-10', 'inserted', 'old-20']

    const result = diffLines(oldLines.join('\n'), newLines.join('\n'))

    expect(result.filter((line) => line.kind === 'context').map((line) => line.text)).toEqual([
      'old-10',
      'old-20',
    ])
    expect(result.filter((line) => line.kind === 'add')).toHaveLength(1)
    expect(result.filter((line) => line.kind === 'del')).toHaveLength(4998)
  })
})

describe('summarizeDiff', () => {
  it('counts additions and deletions', () => {
    expect(summarizeDiff('const b = 2', 'const b = 3\nconst c = 4')).toEqual({
      additions: 2,
      deletions: 1,
    })
  })

  it('does not over-count when context is shared', () => {
    expect(summarizeDiff('a\nx\nb', 'a\ny\nb')).toEqual({ additions: 1, deletions: 1 })
  })

  it('counts zero for identical inputs', () => {
    expect(summarizeDiff('same', 'same')).toEqual({ additions: 0, deletions: 0 })
  })

  it('counts a deletion-only edit from oldText', () => {
    expect(summarizeDiff('a\nb\nc', '')).toEqual({ additions: 0, deletions: 3 })
  })

  it('counts an addition-only edit from newText', () => {
    expect(summarizeDiff('', 'a\nb')).toEqual({ additions: 2, deletions: 0 })
  })

  it('handles empty strings', () => {
    expect(summarizeDiff('', '')).toEqual({ additions: 0, deletions: 0 })
  })
})

describe('buildUnifiedPatch', () => {
  it('returns an empty string when there is nothing to render', () => {
    expect(buildUnifiedPatch('same\nlines', 'same\nlines')).toBe('')
  })

  it('emits a hunk with context and line markers', () => {
    const patch = buildUnifiedPatch('a\nb\nc\nd\ne', 'a\nx\nc\nd\ne')
    expect(patch).toBe(['@@ -1,5 +1,5 @@', ' a', '-b', '+x', ' c', ' d', ' e', ''].join('\n'))
  })

  it('emits hunks without file headers', () => {
    const patch = buildUnifiedPatch('a', 'b')
    expect(patch).not.toContain('---')
    expect(patch).not.toContain('+++')
    expect(patch.startsWith('@@')).toBe(true)
  })

  it('splits hunks when the gap between changes exceeds twice the context size', () => {
    const base = Array.from({ length: 40 }, (_, i) => `line${i}`)
    const other = [...base]
    other[2] = 'changed-2'
    other[37] = 'changed-37'
    const patch = buildUnifiedPatch(base.join('\n'), other.join('\n'), 3)
    const hunks = patch.match(/^@@ /gm)
    expect(hunks).toHaveLength(2)
  })

  it('keeps a single hunk when changes are close together', () => {
    const base = Array.from({ length: 10 }, (_, i) => `line${i}`)
    const other = [...base]
    other[2] = 'changed-2'
    other[5] = 'changed-5'
    const patch = buildUnifiedPatch(base.join('\n'), other.join('\n'), 3)
    const hunks = patch.match(/^@@ /gm)
    expect(hunks).toHaveLength(1)
  })

  it('respects an explicit contextSize of zero', () => {
    const patch = buildUnifiedPatch('a\nb\nc\nd', 'a\nx\nc\nd', 0)
    expect(patch).toBe(['@@ -2,1 +2,1 @@', '-b', '+x', ''].join('\n'))
  })

  it('handles addition at the start of a file', () => {
    expect(buildUnifiedPatch('b\nc', 'a\nb\nc')).toBe(
      ['@@ -1,2 +1,3 @@', '+a', ' b', ' c', ''].join('\n'),
    )
  })

  it('handles addition at the end of a file', () => {
    expect(buildUnifiedPatch('a\nb', 'a\nb\nc')).toBe(
      ['@@ -1,2 +1,3 @@', ' a', ' b', '+c', ''].join('\n'),
    )
  })

  it('handles deletion of the whole file', () => {
    expect(buildUnifiedPatch('a\nb', '')).toEqual(['@@ -1,2 +0,0 @@', '-a', '-b', ''].join('\n'))
  })

  it('handles creation of a brand-new file', () => {
    expect(buildUnifiedPatch('', 'a\nb')).toEqual(['@@ -0,0 +1,2 @@', '+a', '+b', ''].join('\n'))
  })
})
