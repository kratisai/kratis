export interface TextDiffLine {
  kind: 'add' | 'context' | 'del'
  text: string
}

const DEFAULT_CONTEXT_SIZE = 3

// An LCS table over N x M middle lines costs N*M cells; past this size a
// whole-block replace keeps the rendered diff valid and the cost linear.
const MAX_LCS_LINES = 3000

const LINE_MARKERS: Record<TextDiffLine['kind'], string> = {
  add: '+',
  context: ' ',
  del: '-',
}

export function buildUnifiedPatch(
  oldText: string,
  newText: string,
  contextSize = DEFAULT_CONTEXT_SIZE,
): string {
  const lines = diffLines(oldText, newText)

  const ranges: Array<{ from: number; to: number }> = []
  lines.forEach((line, index) => {
    if (line.kind === 'context') return
    const from = Math.max(0, index - contextSize)
    const to = Math.min(lines.length - 1, index + contextSize)
    const last = ranges.at(-1)
    if (last && from <= last.to + 1) {
      last.to = Math.max(last.to, to)
    } else {
      ranges.push({ from, to })
    }
  })
  if (ranges.length === 0) return ''

  const oldBefore: number[] = []
  const newBefore: number[] = []
  let oldSeen = 0
  let newSeen = 0
  for (const line of lines) {
    oldBefore.push(oldSeen)
    newBefore.push(newSeen)
    if (line.kind !== 'add') oldSeen++
    if (line.kind !== 'del') newSeen++
  }
  oldBefore.push(oldSeen)
  newBefore.push(newSeen)

  return ranges
    .map(({ from, to }) => {
      const oldCount = oldBefore[to + 1] - oldBefore[from]
      const newCount = newBefore[to + 1] - newBefore[from]
      const oldStart = oldCount === 0 ? oldBefore[from] : oldBefore[from] + 1
      const newStart = newCount === 0 ? newBefore[from] : newBefore[from] + 1
      const body = lines
        .slice(from, to + 1)
        .map((line) => `${LINE_MARKERS[line.kind]}${line.text}`)
        .join('\n')
      return `@@ -${oldStart},${oldCount} +${newStart},${newCount} @@\n${body}\n`
    })
    .join('')
}

export function diffLines(oldText: string, newText: string): TextDiffLine[] {
  const oldLines = splitLines(oldText)
  const newLines = splitLines(newText)

  let prefix = 0
  while (
    prefix < oldLines.length &&
    prefix < newLines.length &&
    oldLines[prefix] === newLines[prefix]
  ) {
    prefix++
  }

  let suffix = 0
  while (
    suffix < oldLines.length - prefix &&
    suffix < newLines.length - prefix &&
    oldLines[oldLines.length - 1 - suffix] === newLines[newLines.length - 1 - suffix]
  ) {
    suffix++
  }

  const oldMiddle = oldLines.slice(prefix, oldLines.length - suffix)
  const newMiddle = newLines.slice(prefix, newLines.length - suffix)

  const lines: TextDiffLine[] = []
  for (let index = 0; index < prefix; index++) {
    lines.push({ kind: 'context', text: oldLines[index] })
  }
  lines.push(...diffMiddle(oldMiddle, newMiddle))
  for (let index = oldLines.length - suffix; index < oldLines.length; index++) {
    lines.push({ kind: 'context', text: oldLines[index] })
  }
  return lines
}

export function summarizeDiff(
  oldText: string,
  newText: string,
): { additions: number; deletions: number } {
  let additions = 0
  let deletions = 0
  for (const line of diffLines(oldText, newText)) {
    if (line.kind === 'add') additions++
    else if (line.kind === 'del') deletions++
  }
  return { additions, deletions }
}

function diffMiddle(oldLines: string[], newLines: string[]): TextDiffLine[] {
  if (oldLines.length === 0 && newLines.length === 0) return []
  if (oldLines.length === 0) return newLines.map((text) => ({ kind: 'add', text }) as const)
  if (newLines.length === 0) return oldLines.map((text) => ({ kind: 'del', text }) as const)
  if (oldLines.length > MAX_LCS_LINES || newLines.length > MAX_LCS_LINES) {
    return [
      ...oldLines.map((text) => ({ kind: 'del', text }) as const),
      ...newLines.map((text) => ({ kind: 'add', text }) as const),
    ]
  }
  return groupChangeBlocks(longestCommonSubsequenceDiff(oldLines, newLines))
}

function groupChangeBlocks(ops: TextDiffLine[]): TextDiffLine[] {
  const grouped: TextDiffLine[] = []
  let deletions: TextDiffLine[] = []
  let additions: TextDiffLine[] = []
  const flush = () => {
    grouped.push(...deletions, ...additions)
    deletions = []
    additions = []
  }
  for (const op of ops) {
    if (op.kind === 'del') {
      deletions.push(op)
    } else if (op.kind === 'add') {
      additions.push(op)
    } else {
      flush()
      grouped.push(op)
    }
  }
  flush()
  return grouped
}

function longestCommonSubsequenceDiff(oldLines: string[], newLines: string[]): TextDiffLine[] {
  const width = newLines.length + 1
  const table = new Uint16Array((oldLines.length + 1) * width)
  for (let oldIndex = oldLines.length - 1; oldIndex >= 0; oldIndex--) {
    for (let newIndex = newLines.length - 1; newIndex >= 0; newIndex--) {
      table[oldIndex * width + newIndex] =
        oldLines[oldIndex] === newLines[newIndex]
          ? table[(oldIndex + 1) * width + newIndex + 1] + 1
          : Math.max(
              table[(oldIndex + 1) * width + newIndex],
              table[oldIndex * width + newIndex + 1],
            )
    }
  }

  const ops: TextDiffLine[] = []
  let oldIndex = 0
  let newIndex = 0
  while (oldIndex < oldLines.length && newIndex < newLines.length) {
    if (oldLines[oldIndex] === newLines[newIndex]) {
      ops.push({ kind: 'context', text: oldLines[oldIndex] })
      oldIndex++
      newIndex++
    } else if (table[(oldIndex + 1) * width + newIndex] >= table[oldIndex * width + newIndex + 1]) {
      ops.push({ kind: 'del', text: oldLines[oldIndex] })
      oldIndex++
    } else {
      ops.push({ kind: 'add', text: newLines[newIndex] })
      newIndex++
    }
  }
  while (oldIndex < oldLines.length) {
    ops.push({ kind: 'del', text: oldLines[oldIndex] })
    oldIndex++
  }
  while (newIndex < newLines.length) {
    ops.push({ kind: 'add', text: newLines[newIndex] })
    newIndex++
  }
  return ops
}

function splitLines(text: string): string[] {
  if (text === '') return []
  const lines = text.split('\n')
  if (lines.length > 1 && lines[lines.length - 1] === '') {
    lines.pop()
  }
  return lines
}
