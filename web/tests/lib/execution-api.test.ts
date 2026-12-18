import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import type { SandboxExecutionDto } from '@/lib/execution-api'

import { executionDisplayStatus, haltExecution, isExecutionWaitingForCi } from '@/lib/execution-api'
import { useAuthStore } from '@/store/auth-store'

type HasEnvironmentFields = 'environmentId' extends keyof SandboxExecutionDto
  ? 'environmentStatus' extends keyof SandboxExecutionDto
    ? true
    : never
  : never
const hasEnvironmentFields: HasEnvironmentFields = true
void hasEnvironmentFields

describe('haltExecution', () => {
  beforeEach(() => {
    useAuthStore.setState({ accessToken: 'test-token' })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 202 })))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    useAuthStore.setState({ accessToken: null })
  })

  it('POSTs to the chat execution halt endpoint', async () => {
    await haltExecution('chat-1', 'exec-1')

    expect(fetch).toHaveBeenCalledWith(
      '/api/v1/chats/chat-1/executions/exec-1/halt',
      expect.objectContaining({ method: 'POST' }),
    )
  })

  it('sends the access token', async () => {
    await haltExecution('chat-1', 'exec-1')

    expect(fetch).toHaveBeenCalledWith(
      expect.any(String),
      expect.objectContaining({
        headers: expect.objectContaining({ Authorization: 'Bearer test-token' }),
      }),
    )
  })

  it('rejects with an ApiError when the request fails', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(new Response(JSON.stringify({ message: 'nope' }), { status: 409 })),
    )

    await expect(haltExecution('chat-1', 'exec-1')).rejects.toMatchObject({
      message: 'nope',
    })
  })
})

describe('isExecutionWaitingForCi', () => {
  function execution(overrides: Partial<SandboxExecutionDto>): SandboxExecutionDto {
    return {
      chatId: 'chat-1',
      environmentStatus: 'CONNECTED',
      id: 'exec-1',
      startedAt: '2026-01-01T00:00:00.000Z',
      status: 'IDLE',
      ...overrides,
    }
  }

  const pendingOpenPr = {
    prChecksState: 'PENDING',
    prNumber: 7,
    prStatus: 'OPEN',
  } as const

  it('returns true only when auto CI sees pending checks on an open PR outside a turn', () => {
    expect(isExecutionWaitingForCi(execution({ latestPullRequest: pendingOpenPr }), true)).toBe(true)
  })

  it('returns false when auto CI is off', () => {
    expect(isExecutionWaitingForCi(execution({ latestPullRequest: pendingOpenPr }), false)).toBe(false)
  })

  it('returns false when the sandbox is not connected for auto-steering', () => {
    for (const environmentStatus of [
      undefined,
      'PENDING_CONNECT',
      'SLEEPING',
      'TERMINATED',
    ] as const) {
      expect(
        isExecutionWaitingForCi(
          execution({ environmentStatus, latestPullRequest: pendingOpenPr }),
          true,
        ),
      ).toBe(false)
    }
  })

  it('returns false without pending checks, without an open PR, or while a turn is running', () => {
    expect(
      isExecutionWaitingForCi(
        execution({ latestPullRequest: { ...pendingOpenPr, prChecksState: 'PASSED' } }),
        true,
      ),
    ).toBe(false)
    expect(
      isExecutionWaitingForCi(
        execution({ latestPullRequest: { ...pendingOpenPr, prStatus: 'MERGED' } }),
        true,
      ),
    ).toBe(false)
    expect(
      isExecutionWaitingForCi(
        execution({ latestPullRequest: { ...pendingOpenPr, prStatus: 'CLOSED' } }),
        true,
      ),
    ).toBe(false)
    expect(
      isExecutionWaitingForCi(execution({ latestPullRequest: pendingOpenPr, status: 'RUNNING' }), true),
    ).toBe(false)
    expect(
      isExecutionWaitingForCi(
        execution({ latestPullRequest: pendingOpenPr, status: 'COMPLETED' }),
        true,
      ),
    ).toBe(false)
  })
})

describe('executionDisplayStatus', () => {
  function execution(overrides: Partial<SandboxExecutionDto>): SandboxExecutionDto {
    return {
      chatId: 'chat-1',
      id: 'exec-1',
      startedAt: '2026-01-01T00:00:00.000Z',
      status: 'RUNNING',
      ...overrides,
    }
  }

  it('reports SLEEPING for a non-completed run whose environment is asleep', () => {
    expect(
      executionDisplayStatus(execution({ environmentStatus: 'SLEEPING', status: 'IDLE' })),
    ).toBe('SLEEPING')
  })

  it('keeps COMPLETED even when the environment is asleep', () => {
    expect(
      executionDisplayStatus(execution({ environmentStatus: 'SLEEPING', status: 'COMPLETED' })),
    ).toBe('COMPLETED')
  })

  it('returns the execution status when the environment is awake', () => {
    expect(
      executionDisplayStatus(execution({ environmentStatus: 'CONNECTED', status: 'RUNNING' })),
    ).toBe('RUNNING')
    expect(executionDisplayStatus(execution({ status: 'IDLE' }))).toBe('IDLE')
  })
})
