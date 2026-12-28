import { useVirtualizer, useWindowVirtualizer } from '@tanstack/react-virtual'
import { formatDistanceStrict } from 'date-fns'
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ChevronsDownUp,
  ChevronsUpDown,
  CircleSlash,
  ExternalLink,
  Files,
  FileText,
  GitPullRequest,
  HelpCircle,
  Image as ImageIcon,
  Images,
  ListTodo,
  Loader2,
  Maximize2,
  MonitorPlay,
  RotateCw,
  ShieldCheck,
  Square,
  Terminal,
  XCircle,
} from 'lucide-react'
import {
  createContext,
  type KeyboardEvent,
  memo,
  type ReactNode,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from 'react'
import { toast } from 'sonner'

import type { ExecutionStatus } from '@/lib/execution-api'
import type {
  Activity,
  ActivityAttachment,
  AttachmentActivity,
  CommandExecutionActivity,
  ElicitationActivity,
  EndTurnActivity,
  ErrorActivity,
  HitlResolverKind,
  MessageActivity,
  PlanActivity,
  PreviewActivity,
  PublishActivity,
  ThinkingActivity,
  ToolExecutionActivity,
  WarningActivity,
} from '@/types/execution-activity-types'
import type { EnvironmentStatus } from '@/types/websocket-types'

import { MarkdownMessage } from '@/components/chat/markdown-message'
import { ActivityApproval } from '@/components/session/activities/activity-approval'
import {
  AccentChip,
  AccentRule,
  ACTIVITY_ACCENTS,
  type ActivityAccent,
} from '@/components/session/activities/activity-artifact-card'
import { ActivityDiffViewer, DiffSummaryChip } from '@/components/session/activities/activity-diff'
import { ActivityElicitation } from '@/components/session/activities/activity-elicitation'
import {
  AttachmentImageStrip,
  AttachmentMarkdownList,
  attachmentTitle,
} from '@/components/session/activities/attachment-carousel'
import { AttachmentDialog } from '@/components/session/activities/attachment-dialog'
import { PlanEntriesList, planSummaryLabel } from '@/components/session/plan-entries'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { useSteerExecution } from '@/hooks/use-diff'
import { useIsMobile } from '@/hooks/use-is-mobile'
import {
  type ActivityRenderItem,
  attachmentKindOf,
  deriveAttachmentGroups,
  isSafeActivityUrl,
  previewTitle,
} from '@/lib/activity-groups'
import { markdownToText } from '@/lib/markdown-to-text'
import { cn, isSafeHttpUrl } from '@/lib/utils'
import {
  activityCommand,
  activityTitle,
  extendPreview,
  stopPreview,
  useActivityStore,
} from '@/store/activity-store'

const EMPTY_ACTIVITIES: Activity[] = []

const NEAR_BOTTOM_THRESHOLD_PX = 120

const THINKING_LABEL = 'Thinking ...'

interface ActivityItemProps {
  activity: Activity
  chatId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  executionStatus?: ExecutionStatus
}

interface ActivityItemShellProps {
  accent?: ActivityAccent
  activity: Activity
  content?: ReactNode
  executionId: string
  icon: ReactNode
  title: string
  trailing?: ReactNode
}

interface ExecutionActivityLogProps {
  chatId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  executionStatus?: ExecutionStatus
}

const RELATIVE_TIME_REFRESH_MS = 30_000
const RelativeNowContext = createContext<null | number>(null)

interface ResolvedAnswerRecord {
  answerError?: string
  kind?: string
  optionId?: string
  replyBody?: string
  replyError?: string
  replyPosted?: boolean
  replyUrl?: string
  text?: string
}

export function ExecutionActivityLog({
  chatId,
  environmentStatus,
  executionId,
  executionStatus,
}: ExecutionActivityLogProps) {
  const activities = useActivityStore(
    (state) => state.activitiesByExecution[executionId] ?? EMPTY_ACTIVITIES,
  )
  const relativeNow = useRelativeNow()
  const collapseAll = useActivityStore((state) => state.collapseAll)
  const expandAll = useActivityStore((state) => state.expandAll)
  const isMobile = useIsMobile()
  const listRef = useRef<HTMLDivElement>(null)
  const [elementScrollElement, setElementScrollElement] = useState<HTMLElement | null>(null)
  const [scrollMargin, setScrollMargin] = useState(0)
  const isNearBottomRef = useRef(true)
  const lastScrolledHitlIdRef = useRef<string | undefined>(undefined)
  const hasActivities = activities.length > 0
  const renderItems = useMemo(() => deriveAttachmentGroups(activities), [activities])
  const activityIndexById = useMemo(() => {
    const indexById = new Map<string, number>()
    renderItems.forEach((item, index) => {
      indexById.set(renderItemId(item), index)
    })
    return indexById
  }, [renderItems])

  const hitlActivityId = useMemo(
    () =>
      activities.findLast(
        (activity) =>
          activity.state === 'pending_approval' ||
          (activity.type === 'elicitation' && activity.state === 'active'),
      )?.id,
    [activities],
  )

  useEffect(() => {
    if (isMobile) return
    if (!hasActivities) {
      setElementScrollElement(null)
      return
    }
    setElementScrollElement(listRef.current ? getScrollParent(listRef.current) : null)
  }, [hasActivities, isMobile])

  useLayoutEffect(() => {
    const listEl = listRef.current
    if (!listEl) {
      setScrollMargin(0)
      return
    }
    const measure = () => {
      const listRect = listEl.getBoundingClientRect()
      if (isMobile || elementScrollElement === null) {
        setScrollMargin(Math.max(0, Math.round(listRect.top + window.scrollY)))
      } else {
        const scrollerRect = elementScrollElement.getBoundingClientRect()
        setScrollMargin(
          Math.max(0, Math.round(listRect.top - scrollerRect.top + elementScrollElement.scrollTop)),
        )
      }
    }
    measure()
    window.addEventListener('resize', measure, { passive: true })
    return () => window.removeEventListener('resize', measure)
  }, [elementScrollElement, hasActivities, isMobile])

  const estimateSize = useCallback(() => 44, [])
  const getItemKey = useCallback(
    (index: number) => renderItemKey(renderItems[index]),
    [renderItems],
  )
  const useWindowScroll = isMobile || elementScrollElement === null
  const elementVirtualizer = useVirtualizer({
    count: renderItems.length,
    enabled: !useWindowScroll,
    estimateSize,
    getItemKey,
    getScrollElement: () => elementScrollElement,
    overscan: 8,
    scrollMargin,
  })
  const windowVirtualizer = useWindowVirtualizer({
    count: renderItems.length,
    enabled: useWindowScroll,
    estimateSize,
    getItemKey,
    overscan: 8,
    scrollMargin,
  })
  const virtualizer = useWindowScroll ? windowVirtualizer : elementVirtualizer
  const virtualItems = virtualizer.getVirtualItems()
  const virtualTotalSize = virtualizer.getTotalSize()
  const scrollElement: Element | Window = useWindowScroll ? window : elementScrollElement
  const activityIndexByIdRef = useRef(activityIndexById)
  activityIndexByIdRef.current = activityIndexById
  const virtualizerRef = useRef(virtualizer)
  virtualizerRef.current = virtualizer

  useEffect(() => {
    const updateNearBottom = () => {
      isNearBottomRef.current = isScrollElementNearBottom(scrollElement)
    }
    const suppressToBottomOnWheel = (event: WheelEvent) => {
      if (event.deltaY < 0) {
        isNearBottomRef.current = false
      } else if (isScrollElementNearBottom(scrollElement)) {
        isNearBottomRef.current = true
      }
    }

    scrollElement.addEventListener('scroll', updateNearBottom, { passive: true })
    scrollElement.addEventListener('wheel', suppressToBottomOnWheel as EventListener, {
      passive: true,
    })
    updateNearBottom()
    return () => {
      scrollElement.removeEventListener('scroll', updateNearBottom)
      scrollElement.removeEventListener('wheel', suppressToBottomOnWheel as EventListener)
    }
  }, [scrollElement])

  useLayoutEffect(() => {
    // Instant (not smooth) scrolling: smooth animations restart on every stream event and jump
    // against a moving target. Suppressed while a HITL prompt is open so it stays in view.
    if (hitlActivityId !== undefined || !isNearBottomRef.current) return
    scrollElementToBottom(scrollElement)
    return undefined
  }, [hitlActivityId, scrollElement, virtualTotalSize])

  useEffect(() => {
    // Approval requests often merge into an already-rendered activity, so no length change
    // would scroll the prompt into view. Scroll once per prompt so subsequent stream updates
    // or expand/collapse toggles do not yank the user back while reading context.
    if (hitlActivityId === undefined) {
      lastScrolledHitlIdRef.current = undefined
      return
    }
    if (hitlActivityId === lastScrolledHitlIdRef.current) return
    const index = activityIndexByIdRef.current.get(hitlActivityId)
    if (index === undefined) return
    lastScrolledHitlIdRef.current = hitlActivityId
    isNearBottomRef.current = false
    virtualizerRef.current.scrollToIndex(index, { align: 'center', behavior: 'auto' })
  }, [hitlActivityId])

  if (activities.length === 0) {
    return (
      <div className="flex h-full items-center justify-center p-8">
        <p className="text-muted-foreground text-sm">No activity yet</p>
      </div>
    )
  }

  return (
    <RelativeNowContext.Provider value={relativeNow}>
      <div
        className="activity-log mx-auto w-full max-w-4xl min-w-0 space-y-1 p-2 sm:p-4"
        data-testid="execution-activity-log"
      >
        <div className="text-muted-foreground mb-2 flex items-center justify-end gap-1 text-xs">
          <Button
            aria-label="Expand all activities"
            className="text-muted-foreground hover:text-foreground h-7 gap-1 px-2 text-xs"
            onClick={() => expandAll(executionId)}
            size="sm"
            type="button"
            variant="ghost"
          >
            <ChevronsUpDown className="h-3 w-3" />
            <span>Expand all</span>
          </Button>
          <Button
            aria-label="Collapse all activities"
            className="text-muted-foreground hover:text-foreground h-7 gap-1 px-2 text-xs"
            onClick={() => collapseAll(executionId)}
            size="sm"
            type="button"
            variant="ghost"
          >
            <ChevronsDownUp className="h-3 w-3" />
            <span>Collapse all</span>
          </Button>
        </div>
        <div className="relative w-full" ref={listRef} style={{ height: virtualTotalSize }}>
          {virtualItems.map((virtualItem) => {
            const item = renderItems[virtualItem.index]
            const activityId = renderItemId(item)
            return (
              <div
                className="absolute top-0 left-0 w-full pb-1"
                data-activity-id={activityId}
                data-index={virtualItem.index}
                key={renderItemKey(item)}
                ref={virtualizer.measureElement}
                style={{
                  transform: `translateY(${virtualItem.start - virtualizer.options.scrollMargin}px)`,
                }}
              >
                {item.kind === 'attachment-group' ? (
                  <AttachmentGroupItem executionId={executionId} group={item} />
                ) : (
                  <ActivityItem
                    activity={item.activity}
                    chatId={chatId}
                    environmentStatus={environmentStatus}
                    executionId={executionId}
                    executionStatus={executionStatus}
                  />
                )}
              </div>
            )
          })}
        </div>
      </div>
    </RelativeNowContext.Provider>
  )
}

function getScrollMetrics(element: Element | Window) {
  if (element === window) {
    const scrollTop = window.scrollY || document.documentElement.scrollTop
    const scrollHeight = document.documentElement.scrollHeight
    return { clientHeight: window.innerHeight, scrollHeight, scrollTop }
  }
  return {
    clientHeight: (element as Element).clientHeight,
    scrollHeight: (element as Element).scrollHeight,
    scrollTop: (element as Element).scrollTop,
  }
}

/** Desktop scrolls the log pane; mobile scrolls the document. */
function getScrollParent(element: HTMLElement | null): HTMLElement | null {
  let node = element?.parentElement ?? null
  while (node) {
    const overflowY = window.getComputedStyle(node).overflowY
    if (overflowY === 'auto' || overflowY === 'scroll') return node
    node = node.parentElement
  }
  return null
}

function isScrollElementNearBottom(element: Element | Window): boolean {
  const { clientHeight, scrollHeight, scrollTop } = getScrollMetrics(element)
  return scrollHeight - scrollTop - clientHeight < NEAR_BOTTOM_THRESHOLD_PX
}

function isTextSelected(): boolean {
  if (typeof window === 'undefined') return false
  const selection = window.getSelection()
  return Boolean(selection && selection.toString().trim().length > 0)
}

function renderItemId(item: ActivityRenderItem): string {
  return item.kind === 'attachment-group' ? item.anchor.id : item.activity.id
}

function renderItemKey(item: ActivityRenderItem): string {
  return item.kind === 'attachment-group' ? `group-${item.anchor.id}` : item.activity.id
}

function scrollElementToBottom(element: Element | Window): void {
  const { clientHeight, scrollHeight } = getScrollMetrics(element)
  const top = Math.max(0, scrollHeight - clientHeight)
  if (element === window) {
    window.scrollTo({ behavior: 'auto', top })
    return
  }
  ;(element as Element).scrollTop = top
}

function useRelativeNow(): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), RELATIVE_TIME_REFRESH_MS)
    return () => clearInterval(timer)
  }, [])
  return now
}

const ActivityItem = memo(function ActivityItem({
  activity,
  chatId,
  environmentStatus,
  executionId,
  executionStatus,
}: ActivityItemProps) {
  switch (activity.type) {
    case 'attachment':
      return <AttachmentActivityItem activity={activity} executionId={executionId} />
    case 'command_execution':
      return <CommandExecutionActivityItem activity={activity} executionId={executionId} />
    case 'elicitation':
      return <ElicitationActivityItem activity={activity} executionId={executionId} />
    case 'end_turn':
      return <EndTurnActivityItem activity={activity} executionId={executionId} />
    case 'error':
      return (
        <ErrorActivityItem
          activity={activity}
          chatId={chatId}
          environmentStatus={environmentStatus}
          executionId={executionId}
          executionStatus={executionStatus}
        />
      )
    case 'message':
      return <MessageActivityItem activity={activity} executionId={executionId} />
    case 'plan':
      return <PlanActivityItem activity={activity} executionId={executionId} />
    case 'preview':
      return <PreviewActivityItem activity={activity} executionId={executionId} />
    case 'publish':
      return <PublishActivityItem activity={activity} executionId={executionId} />
    case 'thinking':
      return <ThinkingActivityItem activity={activity} executionId={executionId} />
    case 'tool_execution':
      return <ToolExecutionActivityItem activity={activity} executionId={executionId} />
    case 'warning':
      return <WarningActivityItem activity={activity} executionId={executionId} />
  }
})

/**
 * A resolved approval keeps the same collapsible shell as every other activity.
 * The row shows the command; how it was resolved lives in the expanded body.
 */
interface ApprovalResolution {
  detail: string
  titlePrefix?: string
}

interface QuestionResolution {
  label: string
  note?: string
}

function ActivityItemShell({
  accent,
  activity,
  content,
  executionId,
  icon,
  title,
  trailing,
}: ActivityItemShellProps) {
  const toggleCollapsed = useActivityStore((s) => s.toggleCollapsed)
  const collapsed = activity.collapsed

  const tintedIcon =
    accent === undefined ? (
      icon
    ) : (
      <span className={cn('flex shrink-0 items-center', ACTIVITY_ACCENTS[accent].icon)}>
        {icon}
      </span>
    )

  const chevron = collapsed ? (
    <ChevronRight className="text-muted-foreground h-3 w-3 shrink-0" />
  ) : (
    <ChevronDown className="text-muted-foreground h-3 w-3 shrink-0" />
  )

  const toggle = () => {
    if (isTextSelected()) return
    toggleCollapsed(executionId, activity.id)
  }

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.key !== 'Enter' && event.key !== ' ') return
    event.preventDefault()
    toggle()
  }

  if (collapsed) {
    return (
      <div
        aria-expanded={false}
        className="hover:bg-muted/50 flex w-full min-w-0 cursor-pointer items-center gap-2 rounded px-2 py-1 text-left text-sm select-text"
        data-activity-accent={accent}
        onClick={toggle}
        onKeyDown={onKeyDown}
        role="button"
        tabIndex={0}
        title={title}
      >
        {chevron}
        {tintedIcon}
        <span className="min-w-0 flex-1 truncate">{title}</span>
        {trailing}
      </div>
    )
  }

  return (
    <div
      className="border-border/50 relative min-w-0 overflow-hidden rounded border p-2"
      data-activity-accent={accent}
    >
      {accent === undefined ? null : <AccentRule accent={accent} />}
      <div
        aria-expanded
        className="flex w-full min-w-0 cursor-pointer items-center gap-2 text-left text-sm select-text"
        onClick={toggle}
        onKeyDown={onKeyDown}
        role="button"
        tabIndex={0}
      >
        {chevron}
        {tintedIcon}
        <span className="min-w-0 flex-1 truncate font-medium">{title}</span>
        {trailing}
      </div>
      {content}
    </div>
  )
}

/**
 * A text-first activity (agent message, thinking) whose own text is the header
 * and the summary: open shows the full text, collapsed shows one truncated line.
 */
function ActivityTextShell({
  activity,
  children,
  className,
  executionId,
  icon,
  summary,
}: {
  activity: Activity
  children: ReactNode
  className: string
  executionId: string
  icon?: ReactNode
  summary: string
}) {
  const toggleCollapsed = useActivityStore((s) => s.toggleCollapsed)
  const collapsed = activity.collapsed

  const chevron = collapsed ? (
    <ChevronRight className="text-muted-foreground h-3 w-3 shrink-0" />
  ) : (
    <ChevronDown className="text-muted-foreground h-3 w-3 shrink-0" />
  )

  const toggle = () => {
    if (isTextSelected()) return
    toggleCollapsed(executionId, activity.id)
  }

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.key !== 'Enter' && event.key !== ' ') return
    event.preventDefault()
    toggle()
  }

  if (collapsed) {
    return (
      <div
        aria-expanded={false}
        aria-label="Expand"
        className="hover:bg-muted/50 flex w-full min-w-0 cursor-pointer items-center gap-2 rounded px-2 py-1 text-left select-text"
        onClick={toggle}
        onKeyDown={onKeyDown}
        role="button"
        tabIndex={0}
        title={summary}
      >
        {chevron}
        {icon}
        <span className={cn('min-w-0 flex-1 truncate', className)}>{summary}</span>
      </div>
    )
  }

  return (
    <div className="border-border/50 min-w-0 rounded border p-2">
      <div className="flex w-full min-w-0 items-start gap-2">
        <div
          aria-expanded
          aria-label="Collapse"
          className="mt-0.5 flex shrink-0 cursor-pointer items-center gap-1 select-text hover:opacity-80"
          onClick={toggle}
          onKeyDown={onKeyDown}
          role="button"
          tabIndex={0}
        >
          {chevron}
          {icon}
        </div>
        <div className="min-w-0 flex-1 break-words select-text">{children}</div>
      </div>
    </div>
  )
}

function ActivityTimestamp({ timestamp }: { timestamp: string }) {
  const date = new Date(timestamp)
  const now = useContext(RelativeNowContext) ?? Date.now()
  return (
    <time
      className="text-muted-foreground shrink-0 text-xs"
      dateTime={timestamp}
      title={date.toLocaleString()}
    >
      {formatDistanceStrict(date, new Date(now), { addSuffix: true })}
    </time>
  )
}

function approvalResolution(
  activity: CommandExecutionActivity | ToolExecutionActivity,
): ApprovalResolution | undefined {
  const resolution =
    activity.hitlResponse ??
    (activity.approved === true ? 'approved' : activity.approved === false ? 'declined' : undefined)
  if (resolution === undefined) return undefined
  const resolver = activity.resolvedBy?.kind
  switch (resolution) {
    case 'answered':
      return undefined
    case 'approved':
      return {
        detail: resolver === 'policy' ? 'Auto-approved' : `Approved${byResolverSuffix(resolver)}`,
      }
    case 'cancelled':
      return resolver === 'timeout'
        ? { detail: 'No response', titlePrefix: 'Permission request timed out' }
        : {
            detail: `Cancelled${byResolverSuffix(resolver)}`,
            titlePrefix: 'Permission request cancelled',
          }
    case 'declined':
      return { detail: `Rejected${byResolverSuffix(resolver)}` }
  }
}

function ApprovalResolutionNote({
  activity,
}: {
  activity: CommandExecutionActivity | ToolExecutionActivity
}) {
  const resolution = approvalResolution(activity)
  if (resolution === undefined) return null
  return (
    <div className="text-muted-foreground mt-1 flex items-center gap-1 text-xs">
      <ShieldCheck className="h-3 w-3 shrink-0" />
      <span>{resolution.detail}</span>
    </div>
  )
}

function approvalTitle(activity: CommandExecutionActivity | ToolExecutionActivity): string {
  const resolution = approvalResolution(activity)
  return resolution?.titlePrefix
    ? `${resolution.titlePrefix}: ${activityCommand(activity)}`
    : activityTitle(activity)
}

/**
 * A published attachment (image or markdown) from the sandbox. Single and grouped
 * attachments share one card shell and one dialog; only the body differs.
 *
 * The view URL is served by the control plane (capability URL), so a plain anchor works
 * without an auth header.
 */
function AttachmentActivityItem({
  activity,
  executionId,
}: {
  activity: AttachmentActivity
  executionId: string
}) {
  const attachment = activity.attachment ?? activity.detail?.attachment
  return (
    <ActivityItemShell
      accent={attachmentKindOf(activity)}
      activity={activity}
      content={
        <div className="mt-1 space-y-1.5 pl-5 text-xs">
          <p className="text-muted-foreground">{activity.description}</p>
          {attachment ? <SingleAttachmentBody attachment={attachment} /> : null}
        </div>
      }
      executionId={executionId}
      icon={
        attachment?.kind === 'markdown' ? (
          <FileText className="h-3 w-3 shrink-0" />
        ) : (
          <ImageIcon className="h-3 w-3 shrink-0" />
        )
      }
      title={activityTitle(activity)}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
  )
}

/** Consecutive same-kind attachments: one card whose last member anchors the group. */
function AttachmentGroupItem({
  executionId,
  group,
}: {
  executionId: string
  group: Extract<ActivityRenderItem, { kind: 'attachment-group' }>
}) {
  const [index, setIndex] = useState(0)
  const [open, setOpen] = useState(false)
  const attachments = group.items.flatMap((activity) => {
    const attachment = activity.attachment ?? activity.detail?.attachment
    return attachment ? [attachment] : []
  })
  const isImage = group.attachmentKind === 'image'
  const first = attachments[0]

  const openAt = (next: number) => {
    setIndex(next)
    setOpen(true)
  }

  return (
    <ActivityItemShell
      accent={group.attachmentKind}
      activity={group.anchor}
      content={
        <div className="mt-1 space-y-1.5 pl-5 text-xs">
          {isImage ? (
            <AttachmentImageStrip items={attachments} onOpen={openAt} />
          ) : (
            <AttachmentMarkdownList items={attachments} onOpen={openAt} />
          )}
          <AttachmentDialog
            index={index}
            items={attachments}
            onIndexChange={setIndex}
            onOpenChange={setOpen}
            open={open}
          />
        </div>
      }
      executionId={executionId}
      icon={
        isImage && first.viewUrl ? (
          <img alt="" className="h-6 w-6 rounded object-cover" loading="lazy" src={first.viewUrl} />
        ) : isImage ? (
          <Images className="h-3 w-3 shrink-0" />
        ) : (
          <Files className="h-3 w-3 shrink-0" />
        )
      }
      title={isImage ? 'Published images' : 'Published markdown files'}
      trailing={
        <AccentChip accent={group.attachmentKind}>
          {`${attachments.length} ${isImage ? 'images' : 'files'}`}
        </AccentChip>
      }
    />
  )
}

function byResolverSuffix(resolver: HitlResolverKind | undefined): string {
  switch (resolver) {
    case 'policy':
      return ' by policy'
    case 'rule':
      return ' by rule'
    case 'system':
      return ' by system'
    case 'timeout':
      return ''
    case 'user':
      return ' by user'
  }
  return ''
}

function CommandExecutionActivityItem({
  activity,
  executionId,
}: {
  activity: CommandExecutionActivity
  executionId: string
}) {
  if (activity.state === 'pending_approval') {
    return <ActivityApproval activity={activity} executionId={executionId} />
  }

  return (
    <ActivityItemShell
      activity={activity}
      content={
        hasApprovalResolution(activity) || activity.detail?.output ? (
          <>
            <ApprovalResolutionNote activity={activity} />
            {activity.detail?.output && (
              <div className="mt-1 overflow-x-auto rounded bg-zinc-950 p-2 font-mono text-xs text-zinc-100">
                <div className="whitespace-pre">{activity.detail.output}</div>
              </div>
            )}
          </>
        ) : undefined
      }
      executionId={executionId}
      icon={
        <>
          {statusIcon(activity)}
          <Terminal className="h-3 w-3 shrink-0" />
        </>
      }
      title={hasApprovalResolution(activity) ? approvalTitle(activity) : activityTitle(activity)}
      trailing={
        activity.exitCode !== undefined && (
          <span className="text-muted-foreground shrink-0 text-xs">
            (exit: {activity.exitCode})
          </span>
        )
      }
    />
  )
}

function ElicitationActivityItem({
  activity,
  executionId,
}: {
  activity: ElicitationActivity
  executionId: string
}) {
  if (activity.state !== 'completed' && activity.state !== 'error') {
    return <ActivityElicitation activity={activity} executionId={executionId} />
  }

  const countLabel = questionCountLabel(activity)
  return (
    <ActivityItemShell
      accent="question"
      activity={activity}
      content={<ResolvedElicitationContent activity={activity} />}
      executionId={executionId}
      icon={
        <>
          {questionStatusIcon(activity)}
          <HelpCircle className="h-3 w-3 shrink-0" />
        </>
      }
      title={elicitationTitle(activity)}
      trailing={countLabel ? <AccentChip accent="question">{countLabel}</AccentChip> : undefined}
    />
  )
}

function elicitationTitle(activity: ElicitationActivity): string {
  const resolution = questionResolution(activity)
  return `${resolution.label}: ${activity.message}`
}

function EndTurnActivityItem({
  activity,
  executionId,
}: {
  activity: EndTurnActivity
  executionId: string
}) {
  return (
    <ActivityItemShell
      activity={activity}
      executionId={executionId}
      icon={<CheckCircle2 className="h-3 w-3 shrink-0 text-green-500" />}
      title={activity.description}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
  )
}

function ErrorActivityItem({
  activity,
  chatId,
  environmentStatus,
  executionId,
  executionStatus,
}: {
  activity: ErrorActivity
  chatId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  executionStatus?: ExecutionStatus
}) {
  // The execution is failed/stopped (IDLE) and the environment can still accept a prompt.
  // Steering wakes a sleeping sandbox server-side, so no separate wake call is needed.
  const canRetry =
    chatId != null && executionStatus === 'IDLE' && environmentStatus !== 'TERMINATED'

  return (
    <ActivityItemShell
      activity={activity}
      content={
        <div className="mt-1 space-y-1 pl-5">
          <p className="text-xs break-words whitespace-pre-wrap text-red-600 dark:text-red-400">
            {activity.message}
          </p>
          {activity.exitCode !== undefined && (
            <p className="text-muted-foreground text-xs">Exit code: {activity.exitCode}</p>
          )}
          {canRetry && <ErrorRetryButton chatId={chatId} executionId={executionId} />}
        </div>
      }
      executionId={executionId}
      icon={<AlertTriangle className="h-3 w-3 shrink-0 text-red-500" />}
      title={activityTitle(activity)}
    />
  )
}

function questionElapsed(activity: ElicitationActivity): string | undefined {
  if (!activity.endedAt) return undefined
  const startedAt = new Date(activity.startedAt).getTime()
  const endedAt = new Date(activity.endedAt).getTime()
  if (!Number.isFinite(startedAt) || !Number.isFinite(endedAt) || endedAt <= startedAt) {
    return undefined
  }
  return formatDistanceStrict(new Date(startedAt), new Date(endedAt))
}

function questionResolution(activity: ElicitationActivity): QuestionResolution {
  const resolvedBy = activity.resolvedBy
  const displayName = resolvedBy?.displayName?.trim()
  switch (activity.response) {
    case 'answered':
      return {
        label: 'Question answered',
        note: displayName ? `Answered by ${displayName}` : 'Answered',
      }
    case 'declined':
      return {
        label: 'Question declined',
        note: displayName ? `Declined by ${displayName}` : 'Declined',
      }
    case 'cancelled':
      switch (resolvedBy?.kind) {
        case 'system':
          return {
            label: 'Question cancelled by system',
            note: 'Cancelled by system',
          }
        case 'timeout': {
          const elapsed = questionElapsed(activity)
          return {
            label: 'Question timed out',
            note: elapsed ? `Timed out after ${elapsed}` : 'Timed out',
          }
        }
        default:
          return {
            label: 'Question cancelled',
            note: displayName ? `Cancelled by ${displayName}` : 'Cancelled',
          }
      }
    default:
      return { label: 'Question' }
  }
}

function questionStatusIcon(activity: ElicitationActivity): ReactNode {
  switch (activity.response) {
    case 'answered':
      return <CheckCircle2 className="h-3 w-3 shrink-0 text-green-500" />
    case 'cancelled':
      return <CircleSlash className="text-muted-foreground h-3 w-3 shrink-0" />
    case 'declined':
      return <XCircle className="h-3 w-3 shrink-0 text-red-500" />
    default:
      return statusIcon(activity)
  }
}

const RETRY_PROMPT =
  'The previous turn was interrupted. ' +
  'Continue the work from the step you were about to perform when it stopped.'

function ErrorRetryButton({ chatId, executionId }: { chatId: string; executionId: string }) {
  const retryMutation = useSteerExecution(chatId, executionId)

  const retry = () => {
    retryMutation.mutate(
      { prompt: RETRY_PROMPT },
      {
        onError: () => toast.error('Failed to dispatch retry'),
        onSuccess: () => toast.success('Retry dispatched to the agent'),
      },
    )
  }

  return (
    <Button
      className="h-6 gap-1 px-2 text-xs"
      data-testid="execution-retry-button"
      disabled={retryMutation.isPending}
      onClick={retry}
      size="sm"
      type="button"
      variant="outline"
    >
      {retryMutation.isPending ? (
        <>
          <Loader2 className="h-3 w-3 animate-spin" />
          Retrying...
        </>
      ) : (
        <>
          <RotateCw className="h-3 w-3" />
          Retry
        </>
      )}
    </Button>
  )
}

function ExpandedUserMessageBubble({
  activity,
  expanded,
  onToggleExpanded,
}: {
  activity: MessageActivity
  expanded: boolean
  onToggleExpanded: () => void
}) {
  const [overflowing, setOverflowing] = useState(false)
  const contentRef = useRef<HTMLDivElement>(null)
  const measureRef = useRef<() => void>(() => {})
  const expandedRef = useRef(false)
  const showToggle = overflowing || expanded
  expandedRef.current = expanded

  useLayoutEffect(() => {
    const node = contentRef.current
    if (!node) return
    measureRef.current = () => {
      const classes = ['line-clamp-3', 'max-h-[4.5em]', 'overflow-hidden']
      if (expandedRef.current) {
        node.classList.add(...classes)
        void node.offsetHeight
      }
      const collapsedHeight = node.clientHeight
      const contentHeight = node.scrollHeight
      if (expandedRef.current) {
        node.classList.remove(...classes)
        void node.offsetHeight
      }
      const overflows = contentHeight > collapsedHeight
      setOverflowing((current) => (current === overflows ? current : overflows))
    }
    measureRef.current()
    const observer = new ResizeObserver(() => measureRef.current())
    observer.observe(node.parentElement ?? node)
    return () => observer.disconnect()
  }, [activity.text])

  return (
    <div className="flex justify-end">
      <div className="flex max-w-[85%] min-w-0 flex-col items-end gap-1">
        <div className="border-primary/20 bg-primary/10 rounded-xl border px-3 py-2">
          <div
            aria-expanded={expanded}
            aria-label={expanded ? 'Collapse preview' : 'Show expanded preview'}
            className={cn(
              'min-w-0 text-sm break-words select-text',
              expanded
                ? 'cursor-pointer overflow-x-auto'
                : 'line-clamp-3 max-h-[4.5em] cursor-pointer overflow-hidden',
            )}
            data-testid="user-message-content"
            onClick={(event) => {
              if (expanded || isTextSelected()) return
              if (isInteractiveDescendant(event.target, event.currentTarget)) return
              onToggleExpanded()
            }}
            onKeyDown={(event) => {
              if (event.key === 'Escape' && expanded) {
                event.preventDefault()
                onToggleExpanded()
                return
              }
              if (isInteractiveDescendant(event.target, event.currentTarget)) return
              if (event.key !== 'Enter' && event.key !== ' ') return
              event.preventDefault()
              if (!expanded) onToggleExpanded()
            }}
            ref={contentRef}
            role="button"
            tabIndex={0}
            title={activityTitle(activity)}
          >
            <MarkdownMessage content={activity.text} variant="activity" />
          </div>
        </div>
        {showToggle && (
          <Button
            aria-expanded={expanded}
            className="text-muted-foreground mt-1 h-auto px-1 py-0 text-xs"
            onClick={onToggleExpanded}
            size="sm"
            variant="ghost"
          >
            {expanded ? 'Show less' : 'Show more'}
            {expanded ? <ChevronDown className="h-3 w-3" /> : <ChevronRight className="h-3 w-3" />}
          </Button>
        )}
        <ActivityTimestamp timestamp={activity.startedAt} />
      </div>
    </div>
  )
}

function extractResolvedAnswers(
  activity: ElicitationActivity,
): null | Partial<Record<string, ResolvedAnswerRecord>> {
  const rawAnswers = activity.content?.answers
  if (rawAnswers && typeof rawAnswers === 'object' && !Array.isArray(rawAnswers)) {
    return rawAnswers
  }
  return null
}

function formatRemaining(milliseconds: number): string {
  const minutes = Math.max(0, Math.ceil(milliseconds / 60_000))
  const hours = Math.floor(minutes / 60)
  const remainder = minutes % 60
  if (hours > 0 && remainder > 0) return `${hours}h ${remainder}m`
  if (hours > 0) return `${hours}h`
  return `${remainder}m`
}

function hasApprovalResolution(
  activity: CommandExecutionActivity | ToolExecutionActivity,
): boolean {
  return approvalResolution(activity) !== undefined
}

function isInteractiveDescendant(target: EventTarget | null, currentTarget: EventTarget | null) {
  return (
    target instanceof Element &&
    target !== currentTarget &&
    target.closest('a, button, input, select, textarea, [contenteditable="true"]') !== null
  )
}

function MessageActivityItem({
  activity,
  executionId,
}: {
  activity: MessageActivity
  executionId: string
}) {
  if (activity.role === 'agent') {
    return (
      <ActivityTextShell
        activity={activity}
        className="text-sm"
        executionId={executionId}
        summary={singleLine(markdownToText(activity.text))}
      >
        <div className="text-sm">
          <MarkdownMessage content={activity.text} variant="activity" />
        </div>
      </ActivityTextShell>
    )
  }

  return <UserMessageBubble activity={activity} />
}

function PlanActivityItem({
  activity,
  executionId,
}: {
  activity: PlanActivity
  executionId: string
}) {
  return (
    <ActivityItemShell
      accent="plan"
      activity={activity}
      content={
        <div className="mt-1 pl-5">
          <PlanEntriesList entries={activity.plan} />
        </div>
      }
      executionId={executionId}
      icon={<ListTodo className="h-3 w-3 shrink-0" />}
      title={activityTitle(activity)}
      trailing={
        activity.plan.length > 0 && (
          <AccentChip accent="plan">{planSummaryLabel(activity.plan)}</AccentChip>
        )
      }
    />
  )
}

function PreviewActivityItem({
  activity,
  executionId,
}: {
  activity: PreviewActivity
  executionId: string
}) {
  const url = activity.previewUrl
  const relativeNow = useContext(RelativeNowContext) ?? Date.now()
  const activeUntil = activity.detail?.previewActiveUntil ?? activity.previewActiveUntil
  const deadline = activeUntil ? Date.parse(activeUntil) : Number.NaN
  const active = Number.isFinite(deadline) && deadline > relativeNow
  const port = previewPort(activity.actionId, url)

  return (
    <ActivityItemShell
      accent="preview"
      activity={activity}
      content={
        <div className="mt-1 space-y-1.5 pl-5 text-xs">
          <p className="text-muted-foreground">{activity.description}</p>
          <div className="border-border/60 overflow-hidden rounded border">
            <div className="bg-muted/60 flex h-16 flex-col">
              <div className="flex min-w-0 items-center gap-1.5 px-2 py-1.5">
                <span className="h-1.5 w-1.5 shrink-0 rounded-full bg-violet-500/40" />
                <span className="h-1.5 w-1.5 shrink-0 rounded-full bg-violet-500/40" />
                <span className="h-1.5 w-1.5 shrink-0 rounded-full bg-violet-500/40" />
                <span className="bg-background/70 text-muted-foreground ml-1 min-w-0 flex-1 truncate rounded px-1.5 py-0.5 font-mono text-[10px]">
                  {url ?? 'No preview URL'}
                </span>
              </div>
              <div className="flex-1 bg-gradient-to-br from-violet-500/10 via-transparent to-sky-500/10" />
            </div>
          </div>
          {isSafeActivityUrl(url) && url ? (
            <div>
              <a
                className="inline-flex items-center gap-1 font-medium text-violet-600 hover:underline dark:text-violet-400"
                href={url}
                rel="noreferrer"
                target="_blank"
              >
                <span>Open preview</span>
                <ExternalLink className="h-3 w-3" />
              </a>
            </div>
          ) : null}
          {active ? (
            <div className="flex flex-wrap items-center gap-3">
              <span className="text-muted-foreground">
                (available for {formatRemaining(deadline - relativeNow)})
              </span>
              {port === undefined ? null : (
                <>
                  <Button
                    className="text-primary h-auto gap-1 p-0 text-xs"
                    onClick={(event) => {
                      event.stopPropagation()
                      void extendPreview(executionId, port)
                    }}
                    size="sm"
                    type="button"
                    variant="link"
                  >
                    <RotateCw className="h-3 w-3" />
                    Extend
                  </Button>
                  <Button
                    className="text-muted-foreground hover:text-destructive h-auto gap-1 p-0 text-xs"
                    onClick={(event) => {
                      event.stopPropagation()
                      void stopPreview(executionId, port)
                    }}
                    size="sm"
                    type="button"
                    variant="link"
                  >
                    <Square className="h-3 w-3" />
                    Stop preview
                  </Button>
                </>
              )}
            </div>
          ) : activeUntil ? (
            <span className="text-muted-foreground text-xs">(expired)</span>
          ) : null}
        </div>
      }
      executionId={executionId}
      icon={<MonitorPlay className="h-3 w-3 shrink-0" />}
      title={previewTitle(activity)}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
  )
}

function previewPort(actionId: string | undefined, url: string | undefined): number | undefined {
  const actionPort = actionId?.match(/^preview:(\d+)$/)?.[1]
  const urlPort = url?.match(/\/(\d+)(?:\/|$)/)?.[1]
  const port = Number(actionPort ?? urlPort)
  return Number.isInteger(port) && port > 0 ? port : undefined
}

function PublishActivityItem({
  activity,
  executionId,
}: {
  activity: PublishActivity
  executionId: string
}) {
  return (
    <ActivityItemShell
      accent="publish"
      activity={activity}
      content={
        <div className="mt-1 space-y-1.5 pl-5 text-xs">
          <p className="text-muted-foreground">{activity.description}</p>
          <div className="flex flex-wrap items-center gap-2">
            {activity.headBranch && (
              <span className="bg-muted text-muted-foreground rounded px-1.5 py-0.5 font-mono">
                {activity.headBranch}
              </span>
            )}
            {activity.baseBranch && (
              <span className="text-muted-foreground">
                into <span className="font-mono">{activity.baseBranch}</span>
              </span>
            )}
            {activity.commitSha && (
              <span className="bg-muted text-muted-foreground rounded px-1.5 py-0.5 font-mono">
                {activity.commitSha.substring(0, 7)}
              </span>
            )}
          </div>
          {isSafeHttpUrl(activity.prUrl) && (
            <div>
              <a
                className="text-primary inline-flex items-center gap-1 font-medium hover:underline"
                href={activity.prUrl}
                rel="noreferrer"
                target="_blank"
              >
                <span>
                  {activity.prNumber
                    ? `View Pull Request #${activity.prNumber}`
                    : 'View Pull Request'}
                </span>
                <ExternalLink className="h-3 w-3" />
              </a>
            </div>
          )}
          {activity.previewUrl && (
            <div>
              <a
                className="text-primary inline-flex items-center gap-1 font-medium hover:underline"
                href={activity.previewUrl}
                rel="noreferrer"
                target="_blank"
              >
                <span>Open preview: {activity.previewLabel ?? activity.description}</span>
                <ExternalLink className="h-3 w-3" />
              </a>
            </div>
          )}
        </div>
      }
      executionId={executionId}
      icon={<GitPullRequest className="h-3 w-3 shrink-0" />}
      title={activityTitle(activity)}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
  )
}

function questionCountLabel(activity: ElicitationActivity): string | undefined {
  const questions = activity.questions ?? []
  if (questions.length === 0) return undefined
  const answers = extractResolvedAnswers(activity)
  const answered = questions.filter(
    (question) => answers !== null && Object.prototype.hasOwnProperty.call(answers, question.id),
  ).length
  const total = questions.length
  const noun = total === 1 ? 'question' : 'questions'
  if (answered === total) return `${total} ${noun}`
  if (answered === 0) return `${total} ${noun} · none answered`
  return `${total} ${noun} · ${total - answered} unanswered`
}

function QuestionResolutionNote({ activity }: { activity: ElicitationActivity }) {
  const resolution = questionResolution(activity)
  if (!resolution.note) return null
  return (
    <div className="text-muted-foreground mt-1 flex items-center gap-1 text-xs">
      <ShieldCheck className="h-3 w-3 shrink-0" />
      <span>{resolution.note}</span>
    </div>
  )
}

function ResolvedElicitationContent({ activity }: { activity: ElicitationActivity }) {
  const answers = extractResolvedAnswers(activity)
  const feedback =
    typeof activity.content?.feedback === 'string' ? activity.content.feedback.trim() : ''
  const questions = activity.questions ?? []
  const hasContent = Boolean(activity.content && Object.keys(activity.content).length > 0)

  return (
    <div className="mt-1 space-y-2 text-xs">
      <QuestionResolutionNote activity={activity} />
      {questions.length > 0 ? (
        <>
          {questions.map((question) => {
            const entry = answers?.[question.id]
            const selectedOption =
              entry?.optionId === undefined
                ? undefined
                : question.options.find((opt) => opt.id === entry.optionId)
            const selectedLabel = selectedOption?.label || entry?.optionId || entry?.text?.trim()
            const answerText = entry?.text?.trim()
            return (
              <div
                className="border-border/60 bg-background/60 space-y-1 rounded border p-2"
                key={question.id}
              >
                <div className="text-foreground font-medium">{question.title}</div>
                {question.description && (
                  <div className="text-muted-foreground break-words">{question.description}</div>
                )}
                {entry ? (
                  <>
                    <div className="text-muted-foreground">Selected: {selectedLabel || '—'}</div>
                    {answerText && answerText !== selectedLabel && (
                      <div className="break-words">Answer: {answerText}</div>
                    )}
                    {entry.replyPosted === true &&
                      entry.replyUrl &&
                      isSafeHttpUrl(entry.replyUrl) && (
                        <a
                          className="inline-flex items-center gap-1 text-emerald-600 hover:underline dark:text-emerald-400"
                          href={entry.replyUrl}
                          rel="noopener noreferrer"
                          target="_blank"
                        >
                          Reply posted
                          <ExternalLink className="h-3 w-3" />
                        </a>
                      )}
                    {entry.replyPosted === false && entry.replyError && (
                      <div className="break-words text-red-600 dark:text-red-400">
                        {entry.replyError}
                      </div>
                    )}
                    {entry.answerError && (
                      <div className="break-words text-red-600 dark:text-red-400">
                        {entry.answerError}
                      </div>
                    )}
                  </>
                ) : (
                  <>
                    <div>Not answered — {unansweredReason(activity)}</div>
                    {question.options.length > 0 && (
                      <div className="text-muted-foreground break-words">
                        Options: {question.options.map((option) => option.label).join(' · ')}
                      </div>
                    )}
                  </>
                )}
              </div>
            )
          })}
          {feedback && <div className="text-muted-foreground">Feedback: {feedback}</div>}
        </>
      ) : (
        <>
          {hasContent && (
            <div className="border-border/60 bg-background/60 overflow-hidden rounded border">
              <div className="text-muted-foreground border-border/60 border-b px-2 py-1 font-medium">
                Form values
              </div>
              <pre className="overflow-x-auto p-2 whitespace-pre-wrap">
                {JSON.stringify(activity.content, null, 2)}
              </pre>
            </div>
          )}
          {feedback && <div className="text-muted-foreground">Feedback: {feedback}</div>}
        </>
      )}
    </div>
  )
}

function SingleAttachmentBody({ attachment }: { attachment: ActivityAttachment }) {
  const [open, setOpen] = useState(false)
  const title = attachmentTitle(attachment)

  return (
    <>
      {attachment.kind === 'image' && attachment.viewUrl ? (
        <button
          aria-label={`Open image: ${title}`}
          className="border-border hover:border-primary/50 group relative block cursor-pointer overflow-hidden rounded border text-left"
          onClick={() => setOpen(true)}
          type="button"
        >
          <img
            alt={title}
            className="max-h-40 w-full object-cover"
            loading="lazy"
            src={attachment.viewUrl}
          />
          <span className="bg-background/80 text-muted-foreground absolute top-1 right-1 rounded p-1 opacity-0 shadow-sm transition-opacity group-hover:opacity-100">
            <Maximize2 className="h-3 w-3" />
          </span>
        </button>
      ) : (
        <Button
          aria-label={`Open file: ${title}`}
          onClick={() => setOpen(true)}
          size="sm"
          type="button"
          variant="outline"
        >
          {title}
        </Button>
      )}
      <AttachmentDialog
        index={0}
        items={[attachment]}
        onIndexChange={() => {}}
        onOpenChange={setOpen}
        open={open}
      />
    </>
  )
}

function singleLine(text: string): string {
  return text.replace(/\s+/g, ' ').trim()
}

function statusIcon(activity: Activity): ReactNode {
  if (activity.state === 'active' || activity.state === 'pending_approval') {
    return <Loader2 className="h-3 w-3 shrink-0 animate-spin text-blue-500" />
  }
  if (activity.state === 'error') {
    return <XCircle className="h-3 w-3 shrink-0 text-red-500" />
  }
  return <CheckCircle2 className="h-3 w-3 shrink-0 text-green-500" />
}

function ThinkingActivityItem({
  activity,
  executionId,
}: {
  activity: ThinkingActivity
  executionId: string
}) {
  return (
    <ActivityTextShell
      activity={activity}
      className="text-muted-foreground text-xs italic"
      executionId={executionId}
      icon={statusIcon(activity)}
      summary={singleLine(`${THINKING_LABEL} ${markdownToText(activity.thought)}`)}
    >
      <div className="text-muted-foreground text-xs">
        <span className="block">{THINKING_LABEL}</span>
        <MarkdownMessage content={activity.thought.replace(/^\s+/, '')} variant="activity" />
      </div>
    </ActivityTextShell>
  )
}

function ToolExecutionActivityItem({
  activity,
  executionId,
}: {
  activity: ToolExecutionActivity
  executionId: string
}) {
  if (activity.state === 'pending_approval') {
    return <ActivityApproval activity={activity} executionId={executionId} />
  }

  return (
    <ActivityItemShell
      activity={activity}
      content={
        (hasApprovalResolution(activity) ||
          activity.thought ||
          activity.detail?.diff ||
          activity.detail?.output ||
          activity.result ||
          activity.error) && (
          <div className="mt-1 space-y-1 pl-5">
            <ApprovalResolutionNote activity={activity} />
            {activity.thought && (
              <p className="text-muted-foreground text-xs break-words">{activity.thought}</p>
            )}
            {activity.detail?.diff && <ActivityDiffViewer diff={activity.detail.diff} />}
            {activity.detail?.output && activity.detail.output.length > 0 && (
              <div className="overflow-x-auto rounded bg-zinc-950 p-2 font-mono text-xs whitespace-pre text-zinc-100">
                {activity.detail.output}
              </div>
            )}
            {activity.result && (
              <p className="text-xs break-words text-green-600 dark:text-green-400">
                {activity.result}
              </p>
            )}
            {activity.error && (
              <p className="text-xs break-words text-red-600 dark:text-red-400">{activity.error}</p>
            )}
          </div>
        )
      }
      executionId={executionId}
      icon={statusIcon(activity)}
      title={hasApprovalResolution(activity) ? approvalTitle(activity) : activityTitle(activity)}
      trailing={activity.detail?.diff && <DiffSummaryChip diff={activity.detail.diff} />}
    />
  )
}

function unansweredReason(activity: ElicitationActivity): string {
  if (activity.response === 'declined') return 'Declined'
  if (activity.response === 'cancelled') {
    switch (activity.resolvedBy?.kind) {
      case 'system':
        return 'Cancelled by system'
      case 'timeout':
        return 'Timed out'
      case 'user':
        return 'Cancelled by user'
      default:
        return 'Cancelled'
    }
  }
  return 'No answer recorded'
}

/**
 * A user steering message rendered as a right-aligned bubble. The bubble is
 * always visible, clamped to three lines until the user expands it.
 */
function UserMessageBubble({ activity }: { activity: MessageActivity }) {
  const [expanded, setExpanded] = useState(false)

  return (
    <ExpandedUserMessageBubble
      activity={activity}
      expanded={expanded}
      onToggleExpanded={() => setExpanded((value) => !value)}
    />
  )
}

function WarningActivityItem({
  activity,
  executionId,
}: {
  activity: WarningActivity
  executionId: string
}) {
  return (
    <ActivityItemShell
      activity={activity}
      content={
        <div className="mt-1 space-y-1 pl-5">
          <p className="text-xs break-words whitespace-pre-wrap text-amber-600 dark:text-amber-400">
            {activity.message}
          </p>
        </div>
      }
      executionId={executionId}
      icon={<AlertTriangle className="h-3 w-3 shrink-0 text-amber-500" />}
      title={activityTitle(activity)}
      trailing={
        <Badge
          className="shrink-0 border-amber-500/30 bg-amber-500/15 text-xs text-amber-600 dark:text-amber-400"
          variant="outline"
        >
          Warning
        </Badge>
      }
    />
  )
}
