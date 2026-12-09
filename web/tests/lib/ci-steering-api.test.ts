import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { updateChatCiSteeringApi } from '@/lib/chat-api'
import { investigateCiFailure } from '@/lib/execution-api'
import { useAuthStore } from '@/store/auth-store'

vi.mock('@/store/auth-store', () => ({
  useAuthStore: {
    getState: vi.fn(),
  },
}))

describe('CI steering API', () => {
  const mockFetch = vi.fn()
  const originalFetch = globalThis.fetch

  beforeEach(() => {
    globalThis.fetch = mockFetch
    vi.mocked(useAuthStore.getState).mockReturnValue({
      accessToken: 'mock-token',
    } as unknown as ReturnType<typeof useAuthStore.getState>)
  })

  afterEach(() => {
    globalThis.fetch = originalFetch
    vi.resetAllMocks()
  })

  it('patches the topic CI steering flag', async () => {
    mockFetch.mockResolvedValueOnce({ ok: true })

    await updateChatCiSteeringApi('chat-1', true)

    expect(mockFetch).toHaveBeenCalledWith(
      '/api/v1/chats/chat-1/ci-steering',
      expect.objectContaining({
        body: JSON.stringify({ autoSteerCiFailures: true }),
        method: 'PATCH',
      }),
    )
  })

  it('posts a manual CI investigation request', async () => {
    mockFetch.mockResolvedValueOnce({ ok: true })

    await investigateCiFailure('chat-1', 'exec-1')

    expect(mockFetch).toHaveBeenCalledWith(
      '/api/v1/chats/chat-1/executions/exec-1/investigate-ci',
      expect.objectContaining({ method: 'POST' }),
    )
  })

  it('throws when the CI steering update is rejected', async () => {
    mockFetch.mockResolvedValueOnce({ json: async () => ({ message: 'forbidden' }), ok: false })

    await expect(updateChatCiSteeringApi('chat-1', true)).rejects.toThrow('forbidden')
  })
})
