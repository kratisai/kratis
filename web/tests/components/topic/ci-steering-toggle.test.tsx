import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { CiSteeringToggle } from '@/components/topic/ci-steering-toggle'
import { useAuthStore } from '@/store/auth-store'

import { createMockChat } from '../../support/test-factories'

let chatList: Array<ReturnType<typeof createMockChat>> = []
let patchBody: null | Record<string, unknown> = null

beforeEach(() => {
  useAuthStore.setState({ currentTeamId: 'team-1', isAuthenticated: true })
  chatList = []
  patchBody = null
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: Request | string | URL, init?: RequestInit) => {
      const url =
        typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
      const options = init ?? {}
      if (/\/api\/v1\/chats\/[^/?]+\?teamId=/.test(url) && (!options.method || options.method === 'GET')) {
        const chatId = url.match(/\/api\/v1\/chats\/([^/?]+)/)?.[1]
        const chat = chatList.find((item) => item.id === chatId)
        return chat
          ? new Response(JSON.stringify(chat), {
              headers: { 'Content-Type': 'application/json' },
              status: 200,
            })
          : new Response(null, { status: 404 })
      }
      if (url.startsWith('/api/v1/chats?') && (!options.method || options.method === 'GET')) {
        return new Response(JSON.stringify(chatList), {
          headers: { 'Content-Type': 'application/json' },
          status: 200,
        })
      }
      if (/\/api\/v1\/chats\/[^/]+\/ci-steering$/.test(url) && options.method === 'PATCH') {
        patchBody = JSON.parse(String(options.body))
        return new Response(null, { status: 204 })
      }
      return new Response(null, { status: 404 })
    }),
  )
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function renderToggle(chatId = 'chat-1') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(
    <QueryClientProvider client={queryClient}>
      <CiSteeringToggle chatId={chatId} />
    </QueryClientProvider>,
  )
}

describe('CiSteeringToggle', () => {
  it('describes auto publish, rebase, and steering until the checks pass', async () => {
    chatList = [createMockChat({ autoSteerCiFailures: false, id: 'chat-1' })]

    renderToggle()

    const button = await screen.findByRole('button', {
      name: /publish the pull request when a turn settles, rebase when needed, and steer the agent until the checks pass/i,
    })
    expect(button).toHaveAttribute(
      'title',
      'Auto CI: publish the pull request when a turn settles, rebase when needed, and steer the agent until the checks pass',
    )
  })

  it('reflects an enabled topic', async () => {
    chatList = [createMockChat({ autoSteerCiFailures: true, id: 'chat-1' })]

    renderToggle()

    const button = await screen.findByRole('button', { name: /auto ci/i })
    await waitFor(() => expect(button).toHaveAttribute('aria-pressed', 'true'))
  })

  it('defaults to disabled when the topic has auto CI off', async () => {
    chatList = [createMockChat({ autoSteerCiFailures: false, id: 'chat-1' })]

    renderToggle()

    const button = await screen.findByRole('button', { name: /auto ci/i })
    await waitFor(() => expect(button).toHaveAttribute('aria-pressed', 'false'))
  })

  it('sends a PATCH to enable auto CI when toggled on', async () => {
    const user = userEvent.setup()
    chatList = [createMockChat({ autoSteerCiFailures: false, id: 'chat-1' })]

    renderToggle()
    const button = await screen.findByRole('button', { name: /auto ci/i })
    await user.click(button)

    await waitFor(() => expect(patchBody).toEqual({ autoSteerCiFailures: true }))
  })
})
