import { toast } from 'sonner'
import { create } from 'zustand'

import type {
  Activity,
  ActivityDetail,
  ActivityHitl,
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
  ThinkingActivity,
  ToolExecutionActivity,
  WarningActivity,
} from '@/types/execution-activity-types'
import type { CreateHitlRuleRequest } from '@/types/hitl-rule-types'
import type {
  ExecutionActivityResult,
  HitlResponse,
  WireActivityStatus,
} from '@/types/websocket-types'

import { previewTitle } from '@/lib/activity-groups'
import { useAuthStore } from '@/store/auth-store'

let activityIdCounter = 0

const API_BASE_URL = import.meta.env.VITE_API_URL || ''

interface ExecutionActivityState {
  activitiesByExecution: Record<string, Activity[]>
  cancelHitl: (executionId: string, actionId: string) => Promise<void>
  clearActivities: (executionId: string) => void
  collapseAll: (executionId: string) => void
  expandAll: (executionId: string) => void
  handleActivityEvent: (result: ExecutionActivityResult) => void
  resolveHitl: (
    executionId: string,
    actionId: string,
    response: HitlResponse,
    optionId?: string,
    content?: Record<string, unknown>,
    rules?: CreateHitlRuleRequest[],
    feedback?: string,
  ) => Promise<void>
  toggleCollapsed: (executionId: string, activityId: string) => void
}

type ToolRecord = CommandExecutionActivity | ToolExecutionActivity

export function activityCommand(activity: Activity): string {
  if (activity.type === 'command_execution') {
    return activity.command
  }
  if (activity.type === 'end_turn') {
    return activity.description
  }
  const detail = activity.detail
  if (typeof detail?.title === 'string' && detail.title !== '') {
    return detail.title
  }
  if (activity.type === 'tool_execution') {
    return activity.toolName
  }
  return ''
}

export function activityTitle(activity: Activity): string {
  switch (activity.type) {
    case 'attachment':
      return activity.attachment?.title ?? activity.description
    case 'command_execution':
      return activity.command
    case 'elicitation':
      return activity.message
    case 'end_turn':
      return activity.description
    case 'error':
      return 'Execution failed'
    case 'message':
      return activity.role === 'user' ? 'User' : 'Agent'
    case 'plan':
      return 'Plan'
    case 'preview':
      return previewTitle(activity)
    case 'publish':
      return activity.detail?.title ?? 'Published changes'
    case 'thinking':
      return activity.thought.split('\n')[0].trim() || 'Thinking'
    case 'tool_execution': {
      const detail = activity.detail
      const kind = detail?.kind
      const target = toolTarget(detail)
      if (kind && target) {
        return `${kind} ${target}`
      }
      return detail?.title ?? activity.toolName
    }
    case 'warning':
      return 'Warning'
  }
}

export async function extendPreview(executionId: string, port: number): Promise<void> {
  await updatePreviewLifecycle(executionId, port, 'extend')
}

export async function stopPreview(executionId: string, port: number): Promise<void> {
  await updatePreviewLifecycle(executionId, port, 'stop')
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

function appendActivity(existing: Activity[], activity: Activity): Activity[] {
  const next = [...existing]
  const last = next.at(-1)
  // A superseded terminal activity collapses once the next one arrives. Plan,
  // preview, publish, and attachment rows stay open as reference material.
  if (last && isTerminalState(last.state) && !last.collapsed && !staysExpanded(last)) {
    next[next.length - 1] = { ...last, collapsed: true }
  }
  next.push(activity)
  return next
}

/** Approval fields projected from the control plane's `detail.hitl`; absent values keep the record's own. */
function approvalFields(hitl: ActivityHitl | undefined) {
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

function collapsedOnTransition(
  current: { collapsed: boolean; state: ActivityState },
  next: ActivityState,
): boolean {
  if (!isTerminalState(current.state) && isTerminalState(next)) {
    return true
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

async function fetchWithAuth(url: string, options: RequestInit = {}): Promise<Response> {
  const { accessToken } = useAuthStore.getState()

  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(options.headers as Record<string, string>),
  }

  if (accessToken) {
    headers['Authorization'] = `Bearer ${accessToken}`
  }

  return window.fetch(`${API_BASE_URL}${url}`, { ...options, headers })
}

// Lifecycle events without an actionId or messageId have no stable identifier, so a replayed
// frame is matched on its natural key (type + createdAt + text) instead of appended again.
function findTextActivityIndex(
  activities: Activity[],
  type: 'message' | 'thinking',
  createdAt: string,
  description: string,
): number {
  return activities.findIndex((activity) => {
    if (activity.type !== type || activity.startedAt !== createdAt) return false
    return type === 'message'
      ? (activity as MessageActivity).text === description
      : (activity as ThinkingActivity).thought === description
  })
}

// One actionId is one record; a late tool kind moves the record between the
// command and tool buckets without duplicating it or changing its position.
function findToolRecordIndex(activities: Activity[], actionId: string | undefined): number {
  if (!actionId) return -1
  return activities.findIndex(
    (a) =>
      (a.type === 'command_execution' || a.type === 'tool_execution') && a.actionId === actionId,
  )
}

function isTerminalState(state: ActivityState): boolean {
  return state === 'completed' || state === 'error'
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

function staysExpanded(activity: Activity): boolean {
  return (
    activity.type === 'attachment' ||
    activity.type === 'plan' ||
    activity.type === 'preview' ||
    activity.type === 'publish'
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

function toolTarget(detail: ActivityDetail | undefined): string | undefined {
  if (!detail) return undefined
  const locationPath = detail.locations?.[0]?.path
  if (typeof locationPath === 'string' && locationPath !== '') {
    return locationPath
  }
  return undefined
}

async function updatePreviewLifecycle(
  executionId: string,
  port: number,
  action: 'extend' | 'stop',
): Promise<void> {
  try {
    const response = await fetchWithAuth(
      `/api/v1/executions/${executionId}/previews/${port}/${action}`,
      { method: 'POST' },
    )
    if (!response.ok) throw new Error(`Request failed: ${response.status}`)
  } catch (error) {
    toast.error(action === 'extend' ? 'Failed to extend preview' : 'Failed to stop preview')
    throw error
  }
}

export const useActivityStore = create<ExecutionActivityState>((set) => ({
  activitiesByExecution: {},
  cancelHitl: async (executionId: string, actionId: string) => {
    const response = await fetchWithAuth('/api/v1/hitl/resolve', {
      body: JSON.stringify({
        actionId,
        content: null,
        executionId,
        optionId: null,
        response: 'cancelled',
      }),
      method: 'POST',
    })
    if (!response.ok) {
      throw new Error(`Failed to cancel HITL: ${response.status}`)
    }
  },
  clearActivities: (executionId: string) => {
    set((state) => {
      // eslint-disable-next-line @typescript-eslint/no-unused-vars
      const { [executionId]: _removed, ...rest } = state.activitiesByExecution
      return { activitiesByExecution: rest }
    })
  },

  collapseAll: (executionId: string) => {
    set((state) => {
      const existing = state.activitiesByExecution[executionId] ?? []
      if (existing.length === 0) return state
      if (!existing.some((activity) => !activity.collapsed)) return state
      const updated = existing.map((activity) =>
        !activity.collapsed ? { ...activity, collapsed: true } : activity,
      )
      return {
        activitiesByExecution: {
          ...state.activitiesByExecution,
          [executionId]: updated,
        },
      }
    })
  },

  expandAll: (executionId: string) => {
    set((state) => {
      const existing = state.activitiesByExecution[executionId] ?? []
      if (existing.length === 0) return state
      if (!existing.some((activity) => activity.collapsed)) return state
      const updated = existing.map((activity) =>
        activity.collapsed ? { ...activity, collapsed: false } : activity,
      )
      return {
        activitiesByExecution: {
          ...state.activitiesByExecution,
          [executionId]: updated,
        },
      }
    })
  },

  handleActivityEvent: (result: ExecutionActivityResult) => {
    const executionId = result.executionId
    const { actionId, activityType, description, detail, status } = result

    if (activityType === 'PLAN') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const plan = detail?.plan ?? []
        const planActionId = actionId ?? `plan-${nextActivityId()}`
        const idx = existing.findIndex((a) => a.type === 'plan' && a.actionId === planActionId)
        if (idx >= 0) {
          const updated = [...existing]
          const current = updated[idx] as PlanActivity
          updated[idx] = {
            ...current,
            detail,
            plan,
            state: activityStateFrom(status, detail),
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
      return
    }

    if (activityType === 'MESSAGE') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const messageId = actionId ?? detail?.messageId
        const idx = messageId
          ? existing.findIndex((a) => a.type === 'message' && a.actionId === messageId)
          : findTextActivityIndex(existing, 'message', result.createdAt, description)
        if (idx >= 0) {
          const updated = [...existing]
          const current = updated[idx] as MessageActivity
          const nextState = activityStateFrom(status, detail)
          updated[idx] = {
            ...current,
            endedAt:
              nextState === 'completed' ? (current.endedAt ?? new Date().toISOString()) : undefined,
            state: nextState,
            text: description,
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    } else if (activityType === 'THINKING') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const messageId = actionId ?? detail?.messageId
        const idx = messageId
          ? existing.findIndex((a) => a.type === 'thinking' && a.actionId === messageId)
          : findTextActivityIndex(existing, 'thinking', result.createdAt, description)
        if (idx >= 0) {
          const updated = [...existing]
          const current = updated[idx] as ThinkingActivity
          const nextState = activityStateFrom(status, detail)
          updated[idx] = {
            ...current,
            collapsed: collapsedOnTransition(current, nextState),
            detail,
            endedAt:
              nextState === 'completed' ? (current.endedAt ?? new Date().toISOString()) : undefined,
            state: nextState,
            thought: description,
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    } else if (activityType === 'RESEARCH' || activityType === 'EDITED') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const idx = findToolRecordIndex(existing, actionId)
        const current = idx >= 0 ? existing[idx] : undefined
        if (
          current &&
          (current.type === 'tool_execution' || current.type === 'command_execution')
        ) {
          const nextState = nextActivityState(current, status, detail)
          const updated = [...existing]
          updated[idx] = {
            ...toolRecordFrom(current),
            ...approvalFields(detail?.hitl),
            collapsed: collapsedOnTransition(current, nextState),
            detail,
            state: nextState,
            toolName: detail?.title ?? description,
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    } else if (activityType === 'COMMAND') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const command = description
        const idx = findToolRecordIndex(existing, actionId)
        const current = idx >= 0 ? existing[idx] : undefined
        if (
          current &&
          (current.type === 'tool_execution' || current.type === 'command_execution')
        ) {
          const nextState = nextActivityState(current, status, detail)
          const updated = [...existing]
          updated[idx] = {
            ...commandRecordFrom(current, command),
            ...approvalFields(detail?.hitl),
            collapsed: collapsedOnTransition(current, nextState),
            command,
            detail,
            exitCode: detail?.exitCode ?? current.detail?.exitCode,
            state: nextState,
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    } else if (activityType === 'ERROR') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const idx = existing.findIndex((a) => a.type === 'error')
        const activity: ErrorActivity = {
          actionId,
          collapsed: false,
          detail,
          endedAt: idx >= 0 ? (existing[idx].endedAt ?? result.createdAt) : result.createdAt,
          executionId,
          exitCode: detail?.exitCode,
          id: idx >= 0 ? existing[idx].id : nextActivityId(),
          message: description,
          startedAt: idx >= 0 ? existing[idx].startedAt : result.createdAt,
          state: 'error',
          type: 'error',
        }
        const updated =
          idx >= 0
            ? existing.map((a, i) => (i === idx ? activity : a))
            : appendActivity(existing, activity)
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: updated,
          },
        }
      })
    } else if (activityType === 'WARNING') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const idx = actionId
          ? existing.findIndex((a) => a.type === 'warning' && a.actionId === actionId)
          : -1
        const activity: WarningActivity = {
          actionId,
          collapsed: false,
          detail,
          endedAt: idx >= 0 ? (existing[idx].endedAt ?? result.createdAt) : result.createdAt,
          executionId,
          id: idx >= 0 ? existing[idx].id : nextActivityId(),
          message: description,
          startedAt: idx >= 0 ? existing[idx].startedAt : result.createdAt,
          state: 'completed',
          type: 'warning',
        }
        const updated =
          idx >= 0
            ? existing.map((a, i) => (i === idx ? activity : a))
            : appendActivity(existing, activity)
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: updated,
          },
        }
      })
    } else if (activityType === 'END_TURN') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const action = actionId ?? `turn-${result.createdAt}`
        if (
          existing.some((activity) => activity.actionId === action && activity.type === 'end_turn')
        ) {
          return state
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
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    } else if (activityType === 'PUBLISH') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const publishActionId = actionId ?? `pub-${nextActivityId()}`
        const idx = existing.findIndex(
          (a) => a.type === 'publish' && a.actionId === publishActionId,
        )
        const activity: PublishActivity = {
          actionId: publishActionId,
          baseBranch: detail?.baseBranch,
          collapsed: idx >= 0 ? existing[idx].collapsed : false,
          commitSha: detail?.commitSha,
          description,
          detail,
          endedAt: idx >= 0 ? (existing[idx].endedAt ?? result.createdAt) : result.createdAt,
          executionId,
          headBranch: detail?.headBranch,
          id: idx >= 0 ? existing[idx].id : nextActivityId(),
          isUpdate: detail?.isUpdate,
          previewLabel: detail?.previewLabel,
          previewUrl: detail?.previewUrl,
          prNumber: detail?.prNumber,
          providerType: detail?.providerType,
          prUrl: detail?.prUrl,
          startedAt: idx >= 0 ? existing[idx].startedAt : result.createdAt,
          state: 'completed',
          type: 'publish',
        }
        const updated =
          idx >= 0
            ? existing.map((a, i) => (i === idx ? activity : a))
            : appendActivity(existing, activity)
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: updated,
          },
        }
      })
    } else if (activityType === 'PREVIEW') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const previewActionId = actionId ?? `preview-${nextActivityId()}`
        const idx = existing.findIndex(
          (a) => a.type === 'preview' && a.actionId === previewActionId,
        )
        const activity: PreviewActivity = {
          actionId: previewActionId,
          collapsed: idx >= 0 ? existing[idx].collapsed : false,
          description,
          detail,
          endedAt: idx >= 0 ? (existing[idx].endedAt ?? result.createdAt) : result.createdAt,
          executionId,
          id: idx >= 0 ? existing[idx].id : nextActivityId(),
          previewActiveUntil: detail?.previewActiveUntil,
          previewLabel: detail?.previewLabel,
          previewUrl: detail?.previewUrl,
          startedAt: idx >= 0 ? existing[idx].startedAt : result.createdAt,
          state: 'completed',
          type: 'preview',
        }
        const updated =
          idx >= 0
            ? existing.map((a, i) => (i === idx ? activity : a))
            : appendActivity(existing, activity)
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: updated,
          },
        }
      })
    } else if (activityType === 'ATTACHMENT') {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const attachmentActionId = actionId ?? `att-${nextActivityId()}`
        const idx = existing.findIndex(
          (a) => a.type === 'attachment' && a.actionId === attachmentActionId,
        )
        const activity: AttachmentActivity = {
          actionId: attachmentActionId,
          attachment: detail?.attachment,
          collapsed: idx >= 0 ? existing[idx].collapsed : false,
          description,
          detail,
          endedAt: idx >= 0 ? (existing[idx].endedAt ?? result.createdAt) : result.createdAt,
          executionId,
          id: idx >= 0 ? existing[idx].id : nextActivityId(),
          startedAt: idx >= 0 ? existing[idx].startedAt : result.createdAt,
          state: 'completed',
          type: 'attachment',
        }
        const updated =
          idx >= 0
            ? existing.map((a, i) => (i === idx ? activity : a))
            : appendActivity(existing, activity)
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: updated,
          },
        }
      })
    } else {
      set((state) => {
        const existing = state.activitiesByExecution[executionId] ?? []
        const hitl = detail?.hitl
        const messageText = hitl?.message ?? description
        const idx = actionId
          ? existing.findIndex((a) => a.type === 'elicitation' && a.actionId === actionId)
          : existing.findIndex(
              (a) =>
                a.type === 'elicitation' &&
                a.startedAt === result.createdAt &&
                a.message === messageText,
            )
        if (idx >= 0) {
          const updated = [...existing]
          const current = updated[idx] as ElicitationActivity
          updated[idx] = {
            ...current,
            collapsed: collapsedOnTransition(current, activityStateFrom(status, detail)),
            content: hitl?.content ?? current.content,
            detail,
            form: hitl?.form ?? current.form,
            response: hitl?.response ?? current.response,
            state: activityStateFrom(status, detail),
          }
          return {
            activitiesByExecution: {
              ...state.activitiesByExecution,
              [executionId]: updated,
            },
          }
        }
        const activity: ElicitationActivity = {
          actionId,
          collapsed: false,
          content: hitl?.content,
          detail,
          executionId,
          form: hitl?.form,
          id: nextActivityId(),
          message: hitl?.message ?? description,
          response: hitl?.response,
          startedAt: result.createdAt,
          state: activityStateFrom(status, detail),
          type: 'elicitation',
        }
        return {
          activitiesByExecution: {
            ...state.activitiesByExecution,
            [executionId]: appendActivity(existing, activity),
          },
        }
      })
    }
  },

  resolveHitl: async (
    executionId: string,
    actionId: string,
    response: HitlResponse,
    optionId?: string,
    content?: Record<string, unknown>,
    rules?: CreateHitlRuleRequest[],
    feedback?: string,
  ) => {
    const body: Record<string, unknown> = { actionId, executionId, response }
    if (optionId !== undefined) body.optionId = optionId
    if (content !== undefined) body.content = content
    if (rules !== undefined && rules.length > 0) body.rules = rules
    if (feedback !== undefined && feedback.trim() !== '') body.feedback = feedback.trim()
    const httpResponse = await fetchWithAuth('/api/v1/hitl/resolve', {
      body: JSON.stringify(body),
      method: 'POST',
    })
    if (!httpResponse.ok) {
      throw new Error(`Failed to resolve HITL: ${httpResponse.status}`)
    }
  },

  toggleCollapsed: (executionId: string, activityId: string) => {
    set((state) => {
      const existing = state.activitiesByExecution[executionId] ?? []
      if (existing.length === 0) return state
      const updated = existing.map((activity) =>
        activity.id === activityId ? { ...activity, collapsed: !activity.collapsed } : activity,
      )
      return {
        activitiesByExecution: {
          ...state.activitiesByExecution,
          [executionId]: updated,
        },
      }
    })
  },
}))
