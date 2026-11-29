import { formatDistanceStrict } from 'date-fns'
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ChevronsDownUp,
  ChevronsUpDown,
  ExternalLink,
  GitPullRequest,
  HelpCircle,
  Image as ImageIcon,
  ListTodo,
  Loader2,
  Maximize2,
  ShieldCheck,
  Terminal,
  XCircle,
} from 'lucide-react'
import {
  createContext,
  type KeyboardEvent,
  memo,
  type ReactNode,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react'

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
  PublishActivity,
  ThinkingActivity,
  ToolExecutionActivity,
  WarningActivity,
} from '@/types/execution-activity-types'

import { MarkdownMessage } from '@/components/chat/markdown-message'
import { ActivityApproval } from '@/components/session/activities/activity-approval'
import { ActivityElicitation } from '@/components/session/activities/activity-elicitation'
import { PlanEntriesList, planSummaryLabel } from '@/components/session/plan-entries'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from '@/components/ui/dialog'
import { markdownToText } from '@/lib/markdown-to-text'
import { cn, isSafeHttpUrl } from '@/lib/utils'
import { activityCommand, activityTitle, useActivityStore } from '@/store/activity-store'

const EMPTY_ACTIVITIES: Activity[] = []

const NEAR_BOTTOM_THRESHOLD_PX = 120

const THINKING_LABEL = 'Thinking ...'

interface ActivityItemProps {
  activity: Activity
  executionId: string
}

interface ActivityItemShellProps {
  activity: Activity
  content?: ReactNode
  executionId: string
  icon: ReactNode
  title: string
  trailing?: ReactNode
}

interface ExecutionActivityLogProps {
  executionId: string
}

const RELATIVE_TIME_REFRESH_MS = 30_000
const RelativeNowContext = createContext<null | number>(null)

export function ExecutionActivityLog({ executionId }: ExecutionActivityLogProps) {
  const activities = useActivityStore(
    (state) => state.activitiesByExecution[executionId] ?? EMPTY_ACTIVITIES,
  )
  const relativeNow = useRelativeNow()
  const collapseAll = useActivityStore((state) => state.collapseAll)
  const expandAll = useActivityStore((state) => state.expandAll)
  const logRef = useRef<HTMLDivElement>(null)
  const logEndRef = useRef<HTMLDivElement>(null)
  const isNearBottomRef = useRef(true)
  const hasActivities = activities.length > 0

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
    const scroller =
      getScrollParent(logRef.current) ?? document.scrollingElement ?? document.documentElement

    const updateNearBottom = () => {
      const distanceFromBottom = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight
      isNearBottomRef.current = distanceFromBottom < NEAR_BOTTOM_THRESHOLD_PX
    }
    updateNearBottom()
    scroller.addEventListener('scroll', updateNearBottom, { passive: true })
    return () => scroller.removeEventListener('scroll', updateNearBottom)
  }, [hasActivities])

  useEffect(() => {
    // Instant (not smooth) scrolling: smooth animations restart on every stream event and jump
    // against a moving target. Suppressed while a HITL prompt is open so it stays in view.
    if (!isNearBottomRef.current || hitlActivityId !== undefined) return
    logEndRef.current?.scrollIntoView({ behavior: 'auto', block: 'end' })
  }, [activities, hitlActivityId])

  useEffect(() => {
    // Approval requests often merge into an already-rendered activity, so no length change
    // would scroll the prompt into view.
    if (hitlActivityId === undefined || !logRef.current) return
    const prompt = logRef.current.querySelector(`[data-activity-id="${hitlActivityId}"]`)
    prompt?.scrollIntoView({ behavior: 'auto', block: 'center' })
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
        ref={logRef}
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
        {activities.map((activity) => (
          <div data-activity-id={activity.id} key={activity.id}>
            <ActivityItem activity={activity} executionId={executionId} />
          </div>
        ))}
        <div ref={logEndRef} />
      </div>
    </RelativeNowContext.Provider>
  )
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

function isTextSelected(): boolean {
  if (typeof window === 'undefined') return false
  const selection = window.getSelection()
  return Boolean(selection && selection.toString().trim().length > 0)
}

function useRelativeNow(): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), RELATIVE_TIME_REFRESH_MS)
    return () => clearInterval(timer)
  }, [])
  return now
}

const ActivityItem = memo(function ActivityItem({ activity, executionId }: ActivityItemProps) {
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
      return <ErrorActivityItem activity={activity} executionId={executionId} />
    case 'message':
      return <MessageActivityItem activity={activity} executionId={executionId} />
    case 'plan':
      return <PlanActivityItem activity={activity} executionId={executionId} />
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

function ActivityItemShell({
  activity,
  content,
  executionId,
  icon,
  title,
  trailing,
}: ActivityItemShellProps) {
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
        className="hover:bg-muted/50 flex w-full min-w-0 cursor-pointer items-center gap-2 rounded px-2 py-1 text-left text-sm select-text"
        onClick={toggle}
        onKeyDown={onKeyDown}
        role="button"
        tabIndex={0}
        title={title}
      >
        {chevron}
        {icon}
        <span className="min-w-0 flex-1 truncate">{title}</span>
        {trailing}
      </div>
    )
  }

  return (
    <div className="border-border/50 min-w-0 rounded border p-2">
      <div
        aria-expanded
        className="flex w-full min-w-0 cursor-pointer items-center gap-2 text-left text-sm select-text"
        onClick={toggle}
        onKeyDown={onKeyDown}
        role="button"
        tabIndex={0}
      >
        {chevron}
        {icon}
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
 * A published attachment (image or markdown) from the sandbox.
 *
 * Images render as an inline thumbnail that expands to the full image in a dialog. Markdown
 * renders as a file row that expands to the rendered markdown. The view URL is served by the
 * control plane (capability URL), so a plain anchor works without an auth header.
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
      activity={activity}
      content={
        <div className="mt-1 space-y-1.5 pl-5 text-xs">
          <p className="text-muted-foreground">{activity.description}</p>
          {attachment ? <AttachmentBody attachment={attachment} /> : null}
        </div>
      }
      executionId={executionId}
      icon={<ImageIcon className="h-3 w-3 shrink-0 text-blue-500" />}
      title={activityTitle(activity)}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
  )
}

function AttachmentBody({ attachment }: { attachment: ActivityAttachment }) {
  const [open, setOpen] = useState(false)
  const [markdownBody, setMarkdownBody] = useState<null | string>(null)
  const [isMaximized, setIsMaximized] = useState(false)
  const isImage = attachment.kind === 'image'
  const viewUrl = attachment.viewUrl

  useEffect(() => {
    if (!open || isImage || !viewUrl) return
    let cancelled = false
    fetch(viewUrl)
      .then((response) => (response.ok ? response.text() : null))
      .then((text) => {
        if (!cancelled) setMarkdownBody(text)
      })
      .catch(() => {
        if (!cancelled) setMarkdownBody(null)
      })
    return () => {
      cancelled = true
    }
  }, [open, isImage, viewUrl])

  useEffect(() => {
    if (!open) setIsMaximized(false)
  }, [open])

  return (
    <Dialog onOpenChange={setOpen} open={open}>
      {isImage && viewUrl ? (
        <DialogTrigger asChild>
          <button
            aria-label={`Open image: ${attachment.title}`}
            className="border-border hover:border-primary/50 group relative block cursor-pointer overflow-hidden rounded border text-left"
            type="button"
          >
            <img
              alt={attachment.title}
              className="max-h-40 w-full object-cover"
              loading="lazy"
              src={viewUrl}
            />
            <span className="bg-background/80 text-muted-foreground absolute top-1 right-1 rounded p-1 opacity-0 shadow-sm transition-opacity group-hover:opacity-100">
              <Maximize2 className="h-3 w-3" />
            </span>
          </button>
        </DialogTrigger>
      ) : (
        <DialogTrigger asChild>
          <Button size="sm" type="button" variant="outline">
            {attachment.title}
          </Button>
        </DialogTrigger>
      )}
      {isImage && viewUrl ? (
        <DialogContent className="flex h-[95dvh] max-h-[95dvh] w-[95vw] max-w-[95vw] flex-col gap-2 overflow-hidden p-4 sm:max-w-[95vw]">
          <DialogHeader>
            <DialogTitle className="truncate pr-8 text-left">{attachment.title}</DialogTitle>
          </DialogHeader>
          <div className="flex min-h-0 flex-1 overflow-auto rounded bg-black/40">
            <button
              aria-label={isMaximized ? 'Fit image to screen' : 'Maximize image'}
              className={cn(
                'm-auto block rounded focus-visible:ring-2 focus-visible:outline-none',
                isMaximized ? 'cursor-zoom-out' : 'cursor-zoom-in',
              )}
              onClick={() => setIsMaximized((value) => !value)}
              type="button"
            >
              <img
                alt={attachment.title}
                className={cn(
                  'rounded object-contain',
                  isMaximized
                    ? 'h-[calc(95dvh-10rem)] w-[calc(95vw-3rem)]'
                    : 'max-h-[calc(95dvh-10rem)] max-w-[calc(95vw-3rem)]',
                )}
                data-maximized={isMaximized}
                src={viewUrl}
              />
            </button>
          </div>
          <p className="text-muted-foreground text-center text-xs">
            {isMaximized
              ? 'Click the image to fit it to the screen'
              : 'Click the image to maximize it'}
          </p>
        </DialogContent>
      ) : (
        <DialogContent className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{attachment.title}</DialogTitle>
          </DialogHeader>
          {markdownBody ? (
            <div className="text-foreground max-h-[70vh] overflow-y-auto text-sm">
              <MarkdownMessage content={markdownBody} />
            </div>
          ) : (
            <p className="text-muted-foreground">Could not load attachment content.</p>
          )}
        </DialogContent>
      )}
    </Dialog>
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

  return (
    <ActivityItemShell
      activity={activity}
      executionId={executionId}
      icon={
        <>
          {statusIcon(activity)}
          <HelpCircle className="text-muted-foreground h-3 w-3 shrink-0" />
        </>
      }
      title={elicitationTitle(activity)}
    />
  )
}

function elicitationTitle(activity: ElicitationActivity): string {
  const label =
    activity.response === 'answered'
      ? 'Question answered'
      : activity.response === 'declined'
        ? 'Question declined'
        : activity.response === 'cancelled'
          ? 'Question cancelled'
          : 'Question'
  return `${label}: ${activity.message}`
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
  executionId,
}: {
  activity: ErrorActivity
  executionId: string
}) {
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
        </div>
      }
      executionId={executionId}
      icon={<AlertTriangle className="h-3 w-3 shrink-0 text-red-500" />}
      title={activityTitle(activity)}
    />
  )
}

function hasApprovalResolution(
  activity: CommandExecutionActivity | ToolExecutionActivity,
): boolean {
  return approvalResolution(activity) !== undefined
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

  return (
    <ActivityItemShell
      activity={activity}
      content={
        <div className="text-muted-foreground mt-1 pl-5 text-xs">
          <MarkdownMessage content={activity.text} variant="activity" />
        </div>
      }
      executionId={executionId}
      icon={<span className="text-muted-foreground shrink-0 text-xs font-medium uppercase">•</span>}
      title={activityTitle(activity)}
    />
  )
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
      activity={activity}
      content={
        <div className="mt-1 pl-5">
          <PlanEntriesList entries={activity.plan} />
        </div>
      }
      executionId={executionId}
      icon={<ListTodo className="text-muted-foreground h-3 w-3 shrink-0" />}
      title={activityTitle(activity)}
      trailing={
        activity.plan.length > 0 && (
          <span className="text-muted-foreground shrink-0 text-xs">
            {planSummaryLabel(activity.plan)}
          </span>
        )
      }
    />
  )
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
      icon={<GitPullRequest className="h-3 w-3 shrink-0 text-green-500" />}
      title={activityTitle(activity)}
      trailing={<ActivityTimestamp timestamp={activity.startedAt} />}
    />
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
            {activity.detail?.diff && (
              <div className="overflow-x-auto rounded bg-zinc-950 p-2 font-mono text-xs text-zinc-100">
                {activity.detail.diff.path && (
                  <div className="text-zinc-400">{activity.detail.diff.path}</div>
                )}
                {activity.detail.diff.oldText && (
                  <div className="whitespace-pre text-red-400 line-through">
                    {activity.detail.diff.oldText}
                  </div>
                )}
                {activity.detail.diff.newText && (
                  <div className="whitespace-pre text-green-400">
                    {activity.detail.diff.newText}
                  </div>
                )}
              </div>
            )}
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
