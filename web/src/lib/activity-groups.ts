import type {
  Activity,
  AttachmentActivity,
  PreviewActivity,
} from '@/types/execution-activity-types'

import { isSafeHttpUrl } from '@/lib/utils'

export type ActivityRenderItem =
  | {
      /** The last member owns the group's collapsed state and the DOM anchor. */
      anchor: AttachmentActivity
      attachmentKind: AttachmentKind
      items: AttachmentActivity[]
      kind: 'attachment-group'
    }
  | { activity: Activity; kind: 'single' }

export type AttachmentKind = 'image' | 'markdown'

export function attachmentKindOf(activity: AttachmentActivity): AttachmentKind | undefined {
  const attachment = activity.attachment ?? activity.detail?.attachment
  if (attachment?.kind === 'image' || attachment?.kind === 'markdown') {
    return attachment.kind
  }
  return undefined
}

/**
 * Consecutive attachments of the same kind render as one card. The last member
 * anchors the group so `appendActivity`'s collapse of the previous activity and
 * `toggleCollapsed(anchor.id)` fold the whole group with no extra store state.
 */
export function deriveAttachmentGroups(activities: Activity[]): ActivityRenderItem[] {
  const renderItems: ActivityRenderItem[] = []
  let run: AttachmentActivity[] = []
  let runKind: AttachmentKind | undefined

  const flush = () => {
    if (run.length === 0 || runKind === undefined) {
      run = []
      runKind = undefined
      return
    }
    if (run.length === 1) {
      renderItems.push({ activity: run[0], kind: 'single' })
    } else {
      renderItems.push({
        anchor: run[run.length - 1],
        attachmentKind: runKind,
        items: run,
        kind: 'attachment-group',
      })
    }
    run = []
    runKind = undefined
  }

  for (const activity of activities) {
    // Transient transitions drive the status bar, not the audit list.
    if (activity.type === 'sleep' || activity.type === 'resume') {
      continue
    }
    if (activity.type !== 'attachment') {
      flush()
      renderItems.push({ activity, kind: 'single' })
      continue
    }
    const kind = attachmentKindOf(activity)
    if (kind === undefined || attachmentViewUrl(activity) === undefined) {
      flush()
      renderItems.push({ activity, kind: 'single' })
      continue
    }
    if (runKind !== undefined && kind !== runKind) {
      flush()
    }
    runKind = kind
    run.push(activity)
  }
  flush()

  return renderItems
}

/** Relative preview paths are legitimate; the stricter `isSafeHttpUrl` guard stays on PR links. */
export function isSafeActivityUrl(url: null | string | undefined): boolean {
  return isSafeHttpUrl(url) || (typeof url === 'string' && url.startsWith('/'))
}

export function previewTitle(activity: PreviewActivity): string {
  return `Preview: ${activity.previewLabel ?? hostLabel(activity.previewUrl) ?? 'Sandbox preview'}`
}

function attachmentViewUrl(activity: AttachmentActivity): string | undefined {
  const attachment = activity.attachment ?? activity.detail?.attachment
  const viewUrl = attachment?.viewUrl
  return typeof viewUrl === 'string' && viewUrl.trim() !== '' ? viewUrl : undefined
}

function hostLabel(url: null | string | undefined): string | undefined {
  if (!url) return undefined
  const segments = url.split('?')[0].split('#')[0].split('/').filter(Boolean)
  const port = segments.findLast((segment) => /^\d+$/.test(segment))
  return port === undefined ? undefined : `port ${port}`
}
