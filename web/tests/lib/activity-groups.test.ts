import { describe, expect, it } from 'vitest'

import type {
  Activity,
  AttachmentActivity,
  PreviewActivity,
  ThinkingActivity,
} from '@/types/execution-activity-types'

import {
  attachmentKindOf,
  deriveAttachmentGroups,
  isSafeActivityUrl,
  previewTitle,
} from '@/lib/activity-groups'

const EXECUTION_ID = 'exec-groups'

function attachment(
  id: string,
  kind: 'image' | 'markdown',
  overrides: Partial<AttachmentActivity> = {},
): AttachmentActivity {
  return {
    actionId: `attachment:${id}`,
    attachment: { id, kind, title: `File ${id}`, viewUrl: `/attachments/${id}` },
    collapsed: false,
    description: `Published ${id}`,
    executionId: EXECUTION_ID,
    id,
    startedAt: '2024-06-15T10:30:00.000Z',
    state: 'completed',
    type: 'attachment',
    ...overrides,
  }
}

function preview(overrides: Partial<PreviewActivity> = {}): PreviewActivity {
  return {
    actionId: 'preview:3000',
    collapsed: false,
    description: "Published preview 'Web app' on sandbox port 3000",
    executionId: EXECUTION_ID,
    id: 'preview-1',
    startedAt: '2024-06-15T10:30:00.000Z',
    state: 'completed',
    type: 'preview',
    ...overrides,
  }
}

function thinking(id: string): ThinkingActivity {
  return {
    collapsed: false,
    executionId: EXECUTION_ID,
    id,
    startedAt: '2024-06-15T10:30:00.000Z',
    state: 'completed',
    thought: 'Thinking',
    type: 'thinking',
  }
}

describe('deriveAttachmentGroups', () => {
  it('keeps a lone attachment as a single item so nothing looks wrapped', () => {
    const items: Activity[] = [attachment('a1', 'image')]

    expect(deriveAttachmentGroups(items)).toEqual([{ activity: items[0], kind: 'single' }])
  })

  it('groups consecutive images and anchors on the last member', () => {
    const items: Activity[] = [
      attachment('a1', 'image'),
      attachment('a2', 'image'),
      attachment('a3', 'image'),
    ]

    const renderItems = deriveAttachmentGroups(items)

    expect(renderItems).toHaveLength(1)
    expect(renderItems[0]).toMatchObject({
      anchor: items[2],
      attachmentKind: 'image',
      items,
      kind: 'attachment-group',
    })
  })

  it('groups consecutive markdown files separately from images', () => {
    const renderItems = deriveAttachmentGroups([
      attachment('m1', 'markdown'),
      attachment('m2', 'markdown'),
      attachment('i1', 'image'),
      attachment('i2', 'image'),
    ])

    expect(renderItems.map((item) => (item.kind === 'single' ? 'single' : item.attachmentKind))).toEqual(
      ['markdown', 'image'],
    )
  })

  it('breaks a run on any other activity and never reorders records', () => {
    const items: Activity[] = [
      attachment('i1', 'image'),
      thinking('t1'),
      attachment('i2', 'image'),
      preview(),
    ]

    const renderItems = deriveAttachmentGroups(items)

    expect(renderItems.map((item) => (item.kind === 'single' ? item.activity.id : item.anchor.id))).toEqual(
      ['i1', 't1', 'i2', 'preview-1'],
    )
    expect(renderItems.every((item) => item.kind === 'single')).toBe(true)
  })

  it('does not group attachments without a resolvable view URL', () => {
    const withoutUrl = attachment('i1', 'image', {
      attachment: { id: 'i1', kind: 'image', title: 'No URL' },
      detail: undefined,
    })
    const withBlankUrl = attachment('i2', 'image', {
      attachment: { id: 'i2', kind: 'image', title: 'Blank', viewUrl: '   ' },
    })

    const renderItems = deriveAttachmentGroups([withoutUrl, withBlankUrl])

    expect(renderItems).toHaveLength(2)
    expect(renderItems.every((item) => item.kind === 'single')).toBe(true)
  })

  it('resolves the kind from detail.attachment when the top-level field is absent', () => {
    const fromDetail = attachment('d1', 'markdown', {
      attachment: undefined,
      detail: { attachment: { id: 'd1', kind: 'markdown', viewUrl: '/attachments/d1' } },
    })

    expect(attachmentKindOf(fromDetail)).toBe('markdown')
    expect(attachmentKindOf(attachment('d2', 'image', { attachment: undefined, detail: {} }))).toBe(
      undefined,
    )
  })

  it('replay of the same ordered rows builds identical groups', () => {
    const items: Activity[] = [
      attachment('i1', 'image'),
      attachment('i2', 'image'),
      thinking('t1'),
      attachment('m1', 'markdown'),
      attachment('m2', 'markdown'),
    ]

    expect(deriveAttachmentGroups(items)).toEqual(deriveAttachmentGroups([...items]))
  })
})

describe('previewTitle', () => {
  it('prefers the preview label', () => {
    expect(previewTitle(preview({ previewLabel: 'Web app' }))).toBe('Preview: Web app')
  })

  it('falls back to the port from the URL', () => {
    expect(previewTitle(preview({ previewUrl: '/preview/env-1/3000/' }))).toBe('Preview: port 3000')
  })

  it('falls back to a generic label without a URL', () => {
    expect(previewTitle(preview())).toBe('Preview: Sandbox preview')
  })
})

describe('isSafeActivityUrl', () => {
  it('accepts absolute http(s) and relative paths', () => {
    expect(isSafeActivityUrl('https://example.com/x')).toBe(true)
    expect(isSafeActivityUrl('/preview/env-1/3000/')).toBe(true)
  })

  it('rejects empty and non-navigable schemes', () => {
    expect(isSafeActivityUrl(undefined)).toBe(false)
    expect(isSafeActivityUrl('')).toBe(false)
    expect(isSafeActivityUrl('javascript:alert(1)')).toBe(false)
    expect(isSafeActivityUrl('preview/env-1')).toBe(false)
  })
})
