import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { useAuthStore } from '@/store/auth-store'
import { useChatStore } from '@/store/chat-store'
import { useUIStore } from '@/store/ui-store'

import { setupFetchMock } from '../support/test-fetch-mocks'
import { setupConnected } from '../support/test-websocket'

// Mock crypto.randomUUID
vi.stubGlobal('crypto', {
  randomUUID: () => 'test-uuid-123',
})

function emitFrame(ws: { onmessage: ((event: { data: string }) => void) | null }, result: object) {
  ws.onmessage?.({ data: JSON.stringify({ id: 1, jsonrpc: '2.0', result }) })
}

describe('chat-store send-in-flight state', () => {
  setupFetchMock()

  beforeEach(() => {
    vi.clearAllMocks()
    vi.useFakeTimers()
    useAuthStore
      .getState()
      .login(
        { email: 'test@test.com', id: 'user-1', name: 'Test User' },
        'test-access-token',
        'test-refresh-token',
        3600,
      )
    useAuthStore.getState().setCurrentTeamId('team-1')
    useUIStore.getState().setSelectedModel('provider-1', 'model-1')
    useChatStore.getState().clearChats()
  })

  afterEach(() => {
    vi.useRealTimers()
    useAuthStore.getState().logout()
  })

  it('sendMessage marks the chat as sending', () => {
    setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')

    expect(useChatStore.getState().sendingChatIds.has('session-1')).toBe(true)
  })

  it('markSending marks the chat as sending for a new chat', () => {
    useChatStore.getState().markSending('new-chat-1')

    expect(useChatStore.getState().sendingChatIds.has('new-chat-1')).toBe(true)
  })

  it('complete result clears a markSending state', async () => {
    const ws = setupConnected()

    useChatStore.getState().markSending('new-chat-1')
    emitFrame(ws, {
      chatId: 'new-chat-1',
      messageCount: 1,
      messageId: 'assistant-1',
      type: 'complete',
    })

    await vi.advanceTimersByTimeAsync(100)

    expect(useChatStore.getState().sendingChatIds.has('new-chat-1')).toBe(false)
  })

  it('complete result clears the sending state and leaves the assistant response in place', async () => {
    const ws = setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')
    emitFrame(ws, {
      chatId: 'session-1',
      content: 'Here is a response',
      messageId: 'assistant-1',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message',
    })
    emitFrame(ws, {
      chatId: 'session-1',
      messageCount: 1,
      messageId: 'assistant-1',
      type: 'complete',
    })

    await vi.advanceTimersByTimeAsync(100)

    expect(useChatStore.getState().sendingChatIds.has('session-1')).toBe(false)
    const messages = useChatStore.getState().messages['session-1'] ?? []
    const lastMessage = messages.at(-1)
    expect(lastMessage?.role).toBe('assistant')
  })

  it('complete result without messageId (history replay marker) does not clear other sends', () => {
    const ws = setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')
    emitFrame(ws, { chatId: 'session-2', messageCount: 1, type: 'complete' })

    expect(useChatStore.getState().sendingChatIds.has('session-1')).toBe(true)
  })

  it('chat_error result clears the sending state', async () => {
    const ws = setupConnected()
    useChatStore.getState().subscribeChat('session-1')

    useChatStore.getState().sendMessage('session-1', 'Hello')
    emitFrame(ws, {
      chatId: 'session-1',
      code: 500,
      message: 'Agent loop failed',
      messageId: 'assistant-1',
      type: 'chat_error',
    })
    await vi.advanceTimersByTimeAsync(50)

    expect(useChatStore.getState().sendingChatIds.has('session-1')).toBe(false)
  })

  it('handleDisconnect clears all sending state', () => {
    setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')
    useChatStore.getState().sendMessage('session-2', 'Hello')
    expect(useChatStore.getState().sendingChatIds.size).toBe(2)

    useChatStore.getState().handleDisconnect()
    expect(useChatStore.getState().sendingChatIds.size).toBe(0)
  })

  it('clearChats clears the sending state', () => {
    setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')
    useChatStore.getState().clearChats()
    expect(useChatStore.getState().sendingChatIds.size).toBe(0)
  })

  it('completing a background chat without chatId resolves its owner by messageId and leaves the active chat intact', async () => {
    const ws = setupConnected()
    const { subscribeChat } = useChatStore.getState()

    subscribeChat('chat-a')
    useChatStore.getState().sendMessage('chat-a', 'Hello A')
    emitFrame(ws, {
      attempt: 1,
      chatId: 'chat-a',
      content: 'Tail from A',
      messageId: 'msg-a',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    await vi.advanceTimersByTimeAsync(1)

    subscribeChat('chat-b')
    useChatStore.getState().sendMessage('chat-b', 'Hello B')
    emitFrame(ws, {
      attempt: 1,
      chatId: 'chat-b',
      content: 'Chunk from B',
      messageId: 'msg-b',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    await vi.advanceTimersByTimeAsync(1)

    // Complete A without chatId while B is the visible tab
    emitFrame(ws, {
      messageCount: 0,
      messageId: 'msg-a',
      type: 'complete',
    })
    await vi.advanceTimersByTimeAsync(100)

    expect(useChatStore.getState().sendingChatIds.has('chat-a')).toBe(false)
    expect(useChatStore.getState().sendingChatIds.has('chat-b')).toBe(true)
    const msgA = useChatStore.getState().messages['chat-a'].find((m) => m.id === 'msg-a')
    const msgB = useChatStore.getState().messages['chat-b'].find((m) => m.id === 'msg-b')
    expect(msgA && 'content' in msgA ? msgA.content : undefined).toBe('Tail from A')
    expect(msgB && 'content' in msgB ? msgB.content : undefined).toBe('Chunk from B')
  })

  it('replay complete marker for a background chat does not hijack currentChatId', async () => {
    const ws = setupConnected()
    const { subscribeChat } = useChatStore.getState()

    subscribeChat('chat-a')
    subscribeChat('chat-b')
    expect(useChatStore.getState().currentChatId).toBe('chat-b')

    emitFrame(ws, {
      chatId: 'chat-a',
      messageCount: 0,
      type: 'complete',
    })
    await vi.advanceTimersByTimeAsync(50)

    expect(useChatStore.getState().currentChatId).toBe('chat-b')
  })

  it('routes an RPC error to the failing background chat without clearing other streaming chats', async () => {
    const ws = setupConnected()
    const { subscribeChat } = useChatStore.getState()

    subscribeChat('chat-a')
    useChatStore.getState().sendMessage('chat-a', 'Hello A')
    subscribeChat('chat-b')
    useChatStore.getState().sendMessage('chat-b', 'Hello B')
    emitFrame(ws, {
      attempt: 1,
      chatId: 'chat-b',
      content: 'Streaming B',
      messageId: 'msg-b',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    await vi.advanceTimersByTimeAsync(1)

    ws.onmessage?.({
      data: JSON.stringify({
        error: { code: -32000, data: { chatId: 'chat-a' }, message: 'Turn A failed' },
        id: 99,
        jsonrpc: '2.0',
      }),
    })
    await vi.advanceTimersByTimeAsync(100)

    expect(useChatStore.getState().sendingChatIds.has('chat-a')).toBe(false)
    expect(useChatStore.getState().sendingChatIds.has('chat-b')).toBe(true)
    expect(
      useChatStore.getState().messages['chat-a'].some((m) => m.role === 'assistant' && m.isError),
    ).toBe(true)
    const msgB = useChatStore.getState().messages['chat-b'].find((m) => m.id === 'msg-b')
    expect(msgB && 'content' in msgB ? msgB.content : undefined).toBe('Streaming B')
  })
})
