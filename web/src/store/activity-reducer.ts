import type {
  Activity,
  ActivityDetail,
  ActivityState,
  AttachmentActivity,
  CommandExecutionActivity,
  ElicitationActivity,
  EndTurnActivity,
  ErrorActivity,
  MessageActivity,
  PlanActivity,
  PreviewActivity,
  PublishActivity,
  ResumeActivity,
  SleepActivity,
  ThinkingActivity,
  ToolExecutionActivity,
  WarningActivity,
} from '@/types/execution-activity-types'
import type { ExecutionActivityResult, WireActivityStatus } from '@/types/websocket-types'

let activityIdCounter = 0

type ActivityBucket =
  | 'attachment'
  | 'elicitation'
  | 'end_turn'
  | 'error'
  | 'message'
  | 'plan'
  | 'preview'
  | 'publish'
  | 'sleep'
  | 'thinking'
  | 'tool'
  | 'warning'

interface ActivityIndex {
  byKey: Map<string, number>
  firstError: number
}

type ToolRecord = CommandExecutionActivity | ToolExecutionActivity

/**
 * Transiency is derived from the activity type (SLEEP, RESUME, END_TURN map onto the internal
 * `sleep`, `resume` and `end_turn` activities); there is no separate persisted flag.
 */
export function isTransientActivity(activity: Activity): boolean {
  return activity.type === 'sleep' || activity.type === 'resume' || activity.type === 'end_turn'
}

export function reduceExecutionActivityEvents(
  existing: Activity[],
  events: ExecutionActivityResult[],
): { changed: boolean; items: Activity[] } {
  if (events.length === 0) {
    return { changed: false, items: existing }
  }
  const items = existing.slice()
  const index = createActivityIndex(items)
  let changed = false
  for (const event of events) {
    changed = applyActivityEvent(items, index, event) || changed
  }
  return { changed, items }
}

function actionKey(bucket: ActivityBucket, actionId: string): string {
  return `${bucket}|a|${actionId}`
}

function activityStateFrom(
  status: undefined | WireActivityStatus,
  detail?: ActivityDetail,
): ActivityState {
  // Only the control plane's awaiting_human state means a person must act.
  const hitl = detail?.hitl
  if (hitl?.kind === 'approval' && hitl.state === 'awaiting_human') return 'pending_approval'
  if (status === 'completed') {
    return 'completed'
  }
  if (status === 'failed') {
    return 'error'
  }
  return 'active'
}

function addToIndex(index: ActivityIndex, item: Activity, position: number): void {
  for (const key of keysFor(item)) {
    index.byKey.set(key, position)
  }
  if (item.type === 'error' && index.firstError === -1) {
    index.firstError = position
  }
}

function appendIndexed(items: Activity[], index: ActivityIndex, activity: Activity): void {
  const last = items.at(-1)
  // A superseded terminal activity collapses once the next one arrives. Plan,
  // preview, publish, and attachment rows stay open as reference material. A
  // transient state transition (SLEEP, RESUME, END_TURN) is not new work, so it
  // must never fold away the activity the reader is currently looking at.
  if (
    !isTransientActivity(activity) &&
    last &&
    isTerminalState(last.state) &&
    !last.collapsed &&
    !staysExpanded(last)
  ) {
    items[items.length - 1] = { ...last, collapsed: true }
  }
  items.push(activity)
  addToIndex(index, activity, items.length - 1)
}

function applyActivityEvent(
  items: Activity[],
  index: ActivityIndex,
  result: ExecutionActivityResult,
): boolean {
  const executionId = result.executionId
  const { actionId, activityType, description, detail, status } = result

  if (activityType === 'PLAN') {
    const plan = detail?.plan ?? []
    const planActionId = actionId ?? `plan-${nextActivityId()}`
    const idx = findByAction(index, 'plan', planActionId)
    if (idx >= 0) {
      const current = items[idx] as PlanActivity
      setIndexed(items, index, idx, {
        ...current,
        detail,
        plan,
        state: activityStateFrom(status, detail),
      })
      return true
    }
    const activity: PlanActivity = {
      actionId: planActionId,
      collapsed: false,
      detail,
      executionId,
      id: nextActivityId(),
      plan,
      startedAt: result.createdAt,
      state: activityStateFrom(status, detail),
      type: 'plan',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'MESSAGE') {
    const messageId = actionId ?? detail?.messageId
    const idx = findTextOrActionIndex(
      items,
      index,
      'message',
      messageId,
      `message|t|${result.createdAt}|${description}`,
    )
    if (idx >= 0) {
      const current = items[idx] as MessageActivity
      const nextState = activityStateFrom(status, detail)
      setIndexed(items, index, idx, {
        ...current,
        actionId: current.actionId ?? messageId,
        endedAt:
          nextState === 'completed' ? (current.endedAt ?? new Date().toISOString()) : undefined,
        state: nextState,
        text: description,
      })
      return true
    }
    const activity: MessageActivity = {
      actionId: messageId,
      collapsed: false,
      detail,
      executionId,
      id: nextActivityId(),
      role: detail?.role === 'user' ? 'user' : 'agent',
      startedAt: result.createdAt,
      state: activityStateFrom(status, detail),
      text: description,
      type: 'message',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'THINKING') {
    const messageId = actionId ?? detail?.messageId
    const idx = findTextOrActionIndex(
      items,
      index,
      'thinking',
      messageId,
      `thinking|t|${result.createdAt}|${description}`,
    )
    if (idx >= 0) {
      const current = items[idx] as ThinkingActivity
      const nextState = activityStateFrom(status, detail)
      setIndexed(items, index, idx, {
        ...current,
        actionId: current.actionId ?? messageId,
        collapsed: collapsedOnTransition(current, nextState),
        detail,
        endedAt:
          nextState === 'completed' ? (current.endedAt ?? new Date().toISOString()) : undefined,
        state: nextState,
        thought: description,
      })
      return true
    }
    const activity: ThinkingActivity = {
      actionId: messageId,
      collapsed: false,
      detail,
      executionId,
      id: nextActivityId(),
      startedAt: result.createdAt,
      state: activityStateFrom(status, detail),
      thought: description,
      type: 'thinking',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'RESEARCH' || activityType === 'EDITED') {
    const idx = findToolIndex(index, actionId)
    const current = idx >= 0 ? (items[idx] as ToolRecord) : undefined
    if (current) {
      const nextState = nextActivityState(current, status, detail)
      setIndexed(items, index, idx, {
        ...toolRecordFrom(current),
        ...approvalFields(detail?.hitl),
        collapsed: collapsedOnTransition(current, nextState),
        detail,
        state: nextState,
        toolName: detail?.title ?? description,
      })
      return true
    }
    const activity: ToolExecutionActivity = {
      actionId,
      ...approvalFields(detail?.hitl),
      collapsed: false,
      detail,
      executionId,
      id: nextActivityId(),
      startedAt: result.createdAt,
      state: activityStateFrom(status, detail),
      taskId: '',
      thought: '',
      toolName: detail?.title ?? description,
      type: 'tool_execution',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'COMMAND') {
    const command = description
    const idx = findToolIndex(index, actionId)
    const current = idx >= 0 ? (items[idx] as ToolRecord) : undefined
    if (current) {
      const nextState = nextActivityState(current, status, detail)
      setIndexed(items, index, idx, {
        ...commandRecordFrom(current, command),
        ...approvalFields(detail?.hitl),
        collapsed: collapsedOnTransition(current, nextState),
        command,
        detail,
        exitCode: detail?.exitCode ?? current.detail?.exitCode,
        state: nextState,
      })
      return true
    }
    const activity: CommandExecutionActivity = {
      actionId,
      approvalRequired: false,
      ...approvalFields(detail?.hitl),
      collapsed: false,
      command,
      detail,
      executionId,
      exitCode: detail?.exitCode,
      id: nextActivityId(),
      startedAt: result.createdAt,
      state: activityStateFrom(status, detail),
      type: 'command_execution',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'ERROR') {
    const idx = index.firstError
    const activity: ErrorActivity = {
      actionId,
      collapsed: false,
      detail,
      endedAt: idx >= 0 ? (items[idx].endedAt ?? result.createdAt) : result.createdAt,
      executionId,
      exitCode: detail?.exitCode,
      id: idx >= 0 ? items[idx].id : nextActivityId(),
      message: description,
      startedAt: idx >= 0 ? items[idx].startedAt : result.createdAt,
      state: 'error',
      type: 'error',
    }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  if (activityType === 'WARNING') {
    const idx = findByAction(index, 'warning', actionId)
    const activity: WarningActivity = {
      actionId,
      collapsed: idx >= 0 ? items[idx].collapsed : false,
      detail,
      endedAt: idx >= 0 ? (items[idx].endedAt ?? result.createdAt) : result.createdAt,
      executionId,
      id: idx >= 0 ? items[idx].id : nextActivityId(),
      message: description,
      startedAt: idx >= 0 ? items[idx].startedAt : result.createdAt,
      state: 'completed',
      type: 'warning',
    }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  if (activityType === 'END_TURN') {
    const action = actionId ?? `turn-${result.createdAt}`
    if (findByAction(index, 'end_turn', action) >= 0) {
      return false
    }
    const activity: EndTurnActivity = {
      actionId: action,
      collapsed: true,
      description,
      endedAt: result.createdAt,
      executionId,
      id: nextActivityId(),
      startedAt: result.createdAt,
      state: 'completed',
      type: 'end_turn',
    }
    appendIndexed(items, index, activity)
    return true
  }

  if (activityType === 'SLEEP' || activityType === 'RESUME') {
    const type = activityType === 'SLEEP' ? 'sleep' : 'resume'
    const action = actionId ?? `${type}-${result.createdAt}`
    const idx = findByAction(index, 'sleep', action)
    const common = {
      actionId: action,
      collapsed: true,
      description,
      endedAt: result.createdAt,
      executionId,
      id: idx >= 0 ? items[idx].id : nextActivityId(),
      startedAt: result.createdAt,
      state: 'completed' as const,
    }
    const activity: ResumeActivity | SleepActivity =
      type === 'sleep' ? { ...common, type: 'sleep' } : { ...common, type: 'resume' }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  if (activityType === 'PUBLISH') {
    const publishActionId = actionId ?? `pub-${nextActivityId()}`
    const idx = findByAction(index, 'publish', publishActionId)
    const existing = idx >= 0 ? (items[idx] as PublishActivity) : undefined
    const activity: PublishActivity = {
      actionId: publishActionId,
      baseBranch: detail?.baseBranch,
      collapsed: existing?.collapsed ?? false,
      commitSha: detail?.commitSha,
      description,
      detail,
      endedAt: existing?.endedAt ?? result.createdAt,
      executionId,
      headBranch: detail?.headBranch,
      id: existing?.id ?? nextActivityId(),
      isUpdate: detail?.isUpdate,
      previewLabel: detail?.previewLabel,
      previewUrl: detail?.previewUrl,
      prNumber: detail?.prNumber,
      providerType: detail?.providerType,
      prUrl: detail?.prUrl,
      startedAt: existing?.startedAt ?? result.createdAt,
      state: 'completed',
      type: 'publish',
    }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  if (activityType === 'PREVIEW') {
    const previewActionId = actionId ?? `preview-${nextActivityId()}`
    const idx = findByAction(index, 'preview', previewActionId)
    const existing = idx >= 0 ? (items[idx] as PreviewActivity) : undefined
    const activity: PreviewActivity = {
      actionId: previewActionId,
      collapsed: existing?.collapsed ?? false,
      description,
      detail,
      endedAt: existing?.endedAt ?? result.createdAt,
      executionId,
      id: existing?.id ?? nextActivityId(),
      previewActiveUntil: detail?.previewActiveUntil,
      previewLabel: detail?.previewLabel,
      previewUrl: detail?.previewUrl,
      startedAt: existing?.startedAt ?? result.createdAt,
      state: 'completed',
      type: 'preview',
    }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  if (activityType === 'ATTACHMENT') {
    const attachmentActionId = actionId ?? `att-${nextActivityId()}`
    const idx = findByAction(index, 'attachment', attachmentActionId)
    const existing = idx >= 0 ? (items[idx] as AttachmentActivity) : undefined
    const activity: AttachmentActivity = {
      actionId: attachmentActionId,
      attachment: detail?.attachment,
      collapsed: existing?.collapsed ?? false,
      description,
      detail,
      endedAt: existing?.endedAt ?? result.createdAt,
      executionId,
      id: existing?.id ?? nextActivityId(),
      startedAt: existing?.startedAt ?? result.createdAt,
      state: 'completed',
      type: 'attachment',
    }
    if (idx >= 0) {
      setIndexed(items, index, idx, activity)
    } else {
      appendIndexed(items, index, activity)
    }
    return true
  }

  const hitl = detail?.hitl
  const messageText = hitl?.message ?? description
  const idx = findTextOrActionIndex(
    items,
    index,
    'elicitation',
    actionId,
    `elicitation|t|${result.createdAt}|${messageText}`,
  )
  if (idx >= 0) {
    const current = items[idx] as ElicitationActivity
    const nextState = activityStateFrom(status, detail)
    setIndexed(items, index, idx, {
      ...current,
      actionId: current.actionId ?? actionId,
      collapsed: collapsedOnTransition(current, nextState),
      content: hitl?.content ?? current.content,
      detail,
      endedAt: isTerminalState(nextState)
        ? (current.endedAt ?? new Date().toISOString())
        : current.endedAt,
      form: hitl?.form ?? current.form,
      questions: hitl?.questions ?? current.questions,
      resolvedBy: hitl?.resolvedBy ?? current.resolvedBy,
      response: hitl?.response ?? current.response,
      state: nextState,
    })
    return true
  }
  const nextState = activityStateFrom(status, detail)
  const activity: ElicitationActivity = {
    actionId,
    collapsed: false,
    content: hitl?.content,
    detail,
    executionId,
    form: hitl?.form,
    id: nextActivityId(),
    message: messageText,
    questions: hitl?.questions,
    resolvedBy: hitl?.resolvedBy,
    response: hitl?.response,
    startedAt: result.createdAt,
    state: nextState,
    type: 'elicitation',
  }
  appendIndexed(items, index, activity)
  return true
}

function approvalFields(hitl: ActivityDetail['hitl']) {
  if (!hitl || hitl.kind !== 'approval') {
    return {}
  }
  const fields = {
    approvalRequired: hitl.state !== undefined,
    approved: hitl.response === undefined ? undefined : hitl.response === 'approved',
    hitlResponse: hitl.response,
    permissionDiff: hitl.diff,
    permissionKind: hitl.toolKind,
    permissionOptions: hitl.options,
    permissionParseWarning: hitl.parseWarning,
    permissionSegments: hitl.commandSegments,
    permissionTitle: hitl.title,
    resolvedBy: hitl.resolvedBy,
  }
  return Object.fromEntries(Object.entries(fields).filter(([, value]) => value !== undefined))
}

function bucketFor(activityType: Activity['type']): ActivityBucket {
  switch (activityType) {
    case 'command_execution':
    case 'tool_execution':
      return 'tool'
    case 'error':
      return 'error'
    case 'resume':
    case 'sleep':
      return 'sleep'
    default:
      return activityType
  }
}

function collapsedOnTransition(
  current: Pick<Activity, 'collapsed' | 'state' | 'type'>,
  next: ActivityState,
): boolean {
  if (!isTerminalState(current.state) && isTerminalState(next)) {
    return !staysExpandedType(current.type)
  }
  return current.collapsed
}

function commandRecordFrom(current: ToolRecord, command: string): CommandExecutionActivity {
  if (current.type === 'command_execution') return current
  return {
    actionId: current.actionId,
    approvalRequired: current.approvalRequired ?? false,
    approved: current.approved,
    collapsed: current.collapsed,
    command,
    detail: current.detail,
    endedAt: current.endedAt,
    executionId: current.executionId,
    exitCode: current.detail?.exitCode,
    hitlResponse: current.hitlResponse,
    id: current.id,
    permissionDiff: current.permissionDiff,
    permissionKind: current.permissionKind,
    permissionOptions: current.permissionOptions,
    permissionParseWarning: current.permissionParseWarning,
    permissionSegments: current.permissionSegments,
    permissionTitle: current.permissionTitle,
    resolvedBy: current.resolvedBy,
    startedAt: current.startedAt,
    state: current.state,
    type: 'command_execution',
  }
}

function createActivityIndex(items: Activity[]): ActivityIndex {
  const index: ActivityIndex = { byKey: new Map(), firstError: -1 }
  for (let i = 0; i < items.length; i += 1) {
    addToIndex(index, items[i], i)
  }
  return index
}

function findByAction(
  index: ActivityIndex,
  bucket: ActivityBucket,
  actionId: string | undefined,
): number {
  if (!actionId) return -1
  return index.byKey.get(actionKey(bucket, actionId)) ?? -1
}

function findTextOrActionIndex(
  items: Activity[],
  index: ActivityIndex,
  bucket: ActivityBucket,
  id: string | undefined,
  textKey: string,
): number {
  if (id) {
    const byAction = findByAction(index, bucket, id)
    if (byAction >= 0) return byAction
    const byText = index.byKey.get(textKey) ?? -1
    if (byText >= 0 && !items[byText].actionId?.trim()) {
      return byText
    }
    return -1
  }
  return index.byKey.get(textKey) ?? -1
}

function findToolIndex(index: ActivityIndex, actionId: string | undefined): number {
  if (!actionId) return -1
  return index.byKey.get(actionKey('tool', actionId)) ?? -1
}

function isTerminalState(state: ActivityState): boolean {
  return state === 'completed' || state === 'error'
}

function keysFor(activity: Activity): string[] {
  if (activity.type === 'error') {
    return []
  }
  const keys: string[] = []
  const actionId = activity.actionId?.trim()
  if (actionId) {
    keys.push(actionKey(bucketFor(activity.type), actionId))
  }
  switch (activity.type) {
    case 'elicitation':
      keys.push(`elicitation|t|${activity.startedAt}|${activity.message}`)
      break
    case 'message':
      keys.push(`message|t|${activity.startedAt}|${activity.text}`)
      break
    case 'thinking':
      keys.push(`thinking|t|${activity.startedAt}|${activity.thought}`)
      break
    default:
      break
  }
  return keys
}

function nextActivityId(): string {
  activityIdCounter += 1
  return `activity-${activityIdCounter}`
}

function nextActivityState(
  current: { state: ActivityState },
  status: undefined | WireActivityStatus,
  detail?: ActivityDetail,
): ActivityState {
  const next = activityStateFrom(status, detail)
  // Sidecar lifecycle frames carry no approval state, so they must not clear a pending prompt.
  if (current.state === 'pending_approval' && next === 'active' && detail?.hitl === undefined) {
    return 'pending_approval'
  }
  return next
}

function setIndexed(
  items: Activity[],
  index: ActivityIndex,
  position: number,
  next: Activity,
): void {
  const previous = items[position]
  const nextKeys = keysFor(next)
  const nextKeySet = new Set(nextKeys)
  for (const previousKey of keysFor(previous)) {
    if (!nextKeySet.has(previousKey) && index.byKey.get(previousKey) === position) {
      index.byKey.delete(previousKey)
    }
  }
  for (const nextKey of nextKeys) {
    index.byKey.set(nextKey, position)
  }
  items[position] = next
  if (next.type === 'error' && index.firstError === -1) {
    index.firstError = position
  }
}

function staysExpanded(activity: Activity): boolean {
  return staysExpandedType(activity.type)
}

function staysExpandedType(type: Activity['type']): boolean {
  return (
    type === 'attachment' ||
    type === 'elicitation' ||
    type === 'plan' ||
    type === 'preview' ||
    type === 'publish'
  )
}

function toolRecordFrom(current: ToolRecord): ToolExecutionActivity {
  if (current.type === 'tool_execution') return current
  return {
    actionId: current.actionId,
    approvalRequired: current.approvalRequired,
    approved: current.approved,
    collapsed: current.collapsed,
    detail: current.detail,
    endedAt: current.endedAt,
    executionId: current.executionId,
    hitlResponse: current.hitlResponse,
    id: current.id,
    permissionDiff: current.permissionDiff,
    permissionKind: current.permissionKind,
    permissionOptions: current.permissionOptions,
    permissionParseWarning: current.permissionParseWarning,
    permissionSegments: current.permissionSegments,
    permissionTitle: current.permissionTitle,
    resolvedBy: current.resolvedBy,
    startedAt: current.startedAt,
    state: current.state,
    taskId: '',
    thought: '',
    toolName: current.command,
    type: 'tool_execution',
  }
}
