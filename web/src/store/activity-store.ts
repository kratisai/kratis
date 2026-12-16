import { toast } from 'sonner'
import { create } from 'zustand'

import type { Activity, ActivityDetail } from '@/types/execution-activity-types'
import type { CreateHitlRuleRequest } from '@/types/hitl-rule-types'
import type { ExecutionActivityResult, HitlResponse } from '@/types/websocket-types'

import { previewTitle } from '@/lib/activity-groups'
import { isTransientActivity, reduceExecutionActivityEvents } from '@/store/activity-reducer'
import { useAuthStore } from '@/store/auth-store'

const API_BASE_URL = import.meta.env.VITE_API_URL || ''

interface ExecutionActivityState {
  activitiesByExecution: Record<string, Activity[]>
  cancelHitl: (executionId: string, actionId: string) => Promise<void>
  clearActivities: (executionId: string) => void
  collapseAll: (executionId: string) => void
  expandAll: (executionId: string) => void
  handleActivityEvent: (result: ExecutionActivityResult) => void
  handleActivityEvents: (results: ExecutionActivityResult[]) => void
  /**
   * The most recent transient state transition per execution (SLEEP, RESUME, END_TURN). It drives the
   * transient status bar and is cleared as soon as regular work arrives.
   */
  latestTransientActivity: Record<string, Activity | null>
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

export function activityCommand(activity: Activity): string {
  if (activity.type === 'command_execution') {
    return activity.command
  }
  if (activity.type === 'end_turn') {
    return activity.description
  }
  if (activity.type === 'sleep' || activity.type === 'resume') {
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
    case 'resume':
      return 'Resumed'
    case 'sleep':
      return 'Sleeping'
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

/**
 * The transient status is the newest transient row as long as no regular activity arrived after it.
 * Reconnecting clients rebuild it from the replayed items, so the bar survives a dropped socket.
 */
function latestTransientOf(activities: Activity[]): Activity | null {
  for (let index = activities.length - 1; index >= 0; index -= 1) {
    const activity = activities[index]
    if (!isTransientActivity(activity)) return null
    return activity
  }
  return null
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

export const useActivityStore = create<ExecutionActivityState>((set, get) => ({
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
      const activitiesByExecution = { ...state.activitiesByExecution }
      delete activitiesByExecution[executionId]
      const latestTransientActivity = { ...state.latestTransientActivity }
      delete latestTransientActivity[executionId]
      return { activitiesByExecution, latestTransientActivity }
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
    get().handleActivityEvents([result])
  },

  handleActivityEvents: (results: ExecutionActivityResult[]) => {
    if (results.length === 0) return
    set((state) => {
      const resultsByExecution = new Map<string, ExecutionActivityResult[]>()
      for (const result of results) {
        const executionResults = resultsByExecution.get(result.executionId)
        if (executionResults) {
          executionResults.push(result)
        } else {
          resultsByExecution.set(result.executionId, [result])
        }
      }

      let activitiesByExecution = state.activitiesByExecution
      let latestTransientActivity = state.latestTransientActivity
      let changed = false
      for (const [executionId, events] of resultsByExecution) {
        const existing = activitiesByExecution[executionId] ?? []
        const { changed: executionChanged, items } = reduceExecutionActivityEvents(existing, events)
        const transient = latestTransientOf(items)
        const previousTransient = latestTransientActivity[executionId] ?? null
        if (!executionChanged && transient === previousTransient) continue
        if (!changed) {
          activitiesByExecution = { ...activitiesByExecution }
          latestTransientActivity = { ...latestTransientActivity }
          changed = true
        }
        if (executionChanged) {
          activitiesByExecution[executionId] = items
        }
        latestTransientActivity[executionId] = transient
      }

      return changed ? { activitiesByExecution, latestTransientActivity } : state
    })
  },

  latestTransientActivity: {},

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
