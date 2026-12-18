import type { EnvironmentStatus } from '@/types/websocket-types'

import { useAuthStore } from '@/store/auth-store'

import { ApiError } from './auth-api'

const API_BASE_URL = import.meta.env.VITE_API_URL || ''

export type AgentHarness = string

export interface AgentHarnessOption {
  name: string
  value: string
}

export interface CreateSandboxExecutionRequest {
  canvasId: string
  environmentId?: string
  harness: AgentHarness
  modelName: string
  modelProviderId: string
  providerId?: string
}

export type ExecutionDisplayStatus = 'SLEEPING' | ExecutionStatus

export type ExecutionStatus = 'COMPLETED' | 'IDLE' | 'RUNNING'

export interface SandboxExecutionDto {
  // Start of the open RUNNING segment, or null when the execution is not running.
  activeSince?: null | string
  chatId: string
  completedAt?: null | string
  completionTokens?: null | number
  environmentId?: null | string
  environmentStatus?: EnvironmentStatus
  exitCode?: null | number
  harness?: string
  id: string
  latestPullRequest?: LatestPullRequestStatus
  // Active seconds from closed RUNNING segments. While RUNNING the live total is
  // previousActiveSeconds + (now - activeSince).
  previousActiveSeconds?: null | number
  promptTokens?: null | number
  startedAt: string
  status: ExecutionStatus
  taskPrompt?: string
  totalSpend?: null | number
  totalTokens?: null | number
  usageLastUpdatedAt?: null | string
}

interface LatestPullRequestStatus {
  baseBranch?: string
  headBranch?: string
  prChecksState?: 'FAILED' | 'NONE' | 'PASSED' | 'PENDING'
  prNumber?: number
  prStatus?: 'CLOSED' | 'MERGED' | 'OPEN'
  prUrl?: string
}

export function canPublishChanges(
  executionStatus?: ExecutionStatus,
  environmentStatus?: EnvironmentStatus,
): boolean {
  const isEnvironmentAliveOrSleeping =
    !environmentStatus ||
    environmentStatus === 'CONNECTED' ||
    environmentStatus === 'SLEEPING' ||
    environmentStatus === 'PENDING_CONNECT'
  const isSettled = executionStatus === 'IDLE' || executionStatus === 'COMPLETED'
  return isEnvironmentAliveOrSleeping && isSettled
}

export async function createSandboxExecution(
  chatId: string,
  data: CreateSandboxExecutionRequest,
): Promise<SandboxExecutionDto> {
  const response = await fetchWithAuth(`/api/v1/chats/${chatId}/executions`, {
    body: JSON.stringify(data),
    method: 'POST',
  })
  return response.json()
}

export function executionDisplayStatus(execution: SandboxExecutionDto): ExecutionDisplayStatus {
  if (execution.environmentStatus === 'SLEEPING' && execution.status !== 'COMPLETED') {
    return 'SLEEPING'
  }
  return execution.status
}

export async function fetchHarnesses(teamId: string): Promise<AgentHarnessOption[]> {
  const response = await fetchWithAuth(`/api/v1/teams/${teamId}/harnesses`)
  return response.json()
}

export async function haltExecution(chatId: string, executionId: string): Promise<void> {
  await fetchWithAuth(`/api/v1/chats/${chatId}/executions/${executionId}/halt`, {
    method: 'POST',
  })
}

export async function investigateCiFailure(chatId: string, executionId: string): Promise<void> {
  const response = await fetchWithAuth(
    `/api/v1/chats/${encodeURIComponent(chatId)}/executions/${encodeURIComponent(executionId)}/investigate-ci`,
    { method: 'POST' },
  )
  if (!response.ok) {
    const errorText = await response.text()
    throw new Error(errorText || 'Failed to investigate CI failure')
  }
}

export function isExecutionWaitingForCi(
  execution: SandboxExecutionDto | undefined,
  autoSteerCiFailures: boolean,
): boolean {
  const pr = execution?.latestPullRequest
  if (
    !execution ||
    !autoSteerCiFailures ||
    execution.environmentStatus !== 'CONNECTED' ||
    pr?.prChecksState !== 'PENDING' ||
    pr.prStatus === 'MERGED' ||
    pr.prStatus === 'CLOSED'
  ) {
    return false
  }

  return execution.status === 'IDLE'
}

export async function listChatExecutions(chatId: string): Promise<SandboxExecutionDto[]> {
  const response = await fetchWithAuth(`/api/v1/chats/${chatId}/executions`)
  return response.json()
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

  const response = await window.fetch(`${API_BASE_URL}${url}`, {
    ...options,
    headers,
  })

  if (!response.ok) {
    const errorData = await response.json().catch(() => null)
    throw new ApiError(errorData?.message || `HTTP ${response.status}`, response.status, errorData)
  }

  return response
}
