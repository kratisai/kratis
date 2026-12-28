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

  it('sendMessage queues a pending bubble instead of a transcript row', () => {
    setupConnected()

    useChatStore.getState().sendMessage('session-1', 'Hello')

    const pending = useChatStore.getState().pendingMessages['session-1'] ?? []
    expect(pending).toHaveLength(1)
    expect(pending[0]).toMatchObject({ content: 'Hello' })
    expect(pending[0]?.localId).toBeTruthy()
    expect(useChatStore.getState().messages['session-1'] ?? []).toHaveLength(0)
  })

  it('settles the oldest matching pending message before an open streaming assistant block', async () => {
    const ws = setupConnected()
    const chatId = 'session-1'

    useChatStore.getState().sendMessage(chatId, 'Steer')
    useChatStore.getState().sendMessage(chatId, 'Steer')
    useChatStore.getState().handleMessageChunkResult({
      attempt: 1,
      chatId,
      content: 'Streaming answer',
      messageId: 'assistant-stream-1',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    await vi.advanceTimersByTimeAsync(20)

    emitFrame(ws, {
      chatId,
      content: 'Steer',
      messageId: 'user-row-1',
      role: 'user',
      timestamp: new Date().toISOString(),
      type: 'message',
    })
    await vi.advanceTimersByTimeAsync(20)

    const messages = useChatStore.getState().messages[chatId] ?? []
    expect(messages.map((m) => m.role)).toEqual(['user', 'assistant'])
    expect(messages[0]).toMatchObject({ content: 'Steer', id: 'user-row-1', role: 'user' })
    expect(messages[1]).toMatchObject({ id: 'assistant-stream-1', role: 'assistant' })
    expect(useChatStore.getState().pendingMessages[chatId]).toHaveLength(1)
  })

  it('cancelTurn clears pending bubbles, keeps sending until complete, and sends chat.cancel', () => {
    const ws = setupConnected()
    useChatStore.getState().markSending('session-1')
    useChatStore.getState().queuePending('session-1', 'Stop this')

    useChatStore.getState().cancelTurn('session-1')

    expect(useChatStore.getState().pendingMessages['session-1']).toEqual([])
    expect(useChatStore.getState().sendingChatIds.has('session-1')).toBe(true)
    const cancelCall = ws.send.mock.calls
      .map(([payload]) => JSON.parse(payload as string) as { method: string; params: Record<string, unknown> })
      .find((request) => request.method === 'chat.cancel')
    expect(cancelCall?.params).toEqual({ chatId: 'session-1', teamId: 'team-1' })
  })

  it('complete, chat_error, and disconnect clear pending messages', () => {
    setupConnected()
    useChatStore.getState().queuePending('session-1', 'One')
    useChatStore.getState().handleCompleteResult({
      chatId: 'session-1',
      messageCount: 0,
      turnActive: false,
      type: 'complete',
    })
    expect(useChatStore.getState().pendingMessages['session-1']).toEqual([])

    useChatStore.getState().queuePending('session-1', 'Two')
    useChatStore.getState().handleChatErrorResult({
      chatId: 'session-1',
      code: 500,
      message: 'Failed',
      messageId: 'error-1',
      type: 'chat_error',
    })
    expect(useChatStore.getState().pendingMessages['session-1']).toEqual([])

    useChatStore.getState().queuePending('session-1', 'Three')
    useChatStore.getState().handleDisconnect()
    expect(useChatStore.getState().pendingMessages).toEqual({})
  })

  it('handover complete with turnActive=true keeps pending messages until the successor settles them', () => {
    setupConnected()
    const chatId = 'session-1'
    useChatStore.getState().queuePending(chatId, 'Queued steer')
    useChatStore.getState().markSending(chatId)

    useChatStore.getState().handleCompleteResult({
      chatId,
      messageCount: 1,
      messageId: 'assistant-1',
      turnActive: true,
      type: 'complete',
    })

    expect(useChatStore.getState().pendingMessages[chatId]).toHaveLength(1)
    expect(useChatStore.getState().sendingChatIds.has(chatId)).toBe(true)

    useChatStore.getState().handleMessageResult({
      chatId,
      content: 'Queued steer',
      messageId: 'user-2',
      role: 'user',
      timestamp: new Date().toISOString(),
      type: 'message',
    })

    expect(useChatStore.getState().pendingMessages[chatId]).toEqual([])
    expect(useChatStore.getState().sendingChatIds.has(chatId)).toBe(true)
  })

  it('superseded complete finalizes the old message without clearing active state', async () => {
    setupConnected()
    const chatId = 'session-1'
    useChatStore.getState().queuePending(chatId, 'Queued steer')
    useChatStore.getState().markSending(chatId)
    useChatStore.getState().handleTelemetryEvent(chatId, {
      attempt: 1,
      chatId,
      event: { text: 'Old work' },
      type: 'telemetry',
    })
    useChatStore.getState().handleMessageChunkResult({
      attempt: 1,
      chatId,
      content: 'Old ',
      messageId: 'old-msg',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    useChatStore.getState().handleMessageChunkResult({
      attempt: 1,
      chatId,
      content: 'partial',
      messageId: 'old-msg',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    const beforeComplete = useChatStore.getState().messages[chatId] ?? []
    expect(beforeComplete.find((m) => m.id === 'old-msg')).toMatchObject({ content: 'Old ' })

    useChatStore.getState().handleCompleteResult({
      chatId,
      messageCount: 1,
      messageId: 'old-msg',
      turnActive: true,
      type: 'complete',
    })

    expect(useChatStore.getState().sendingChatIds.has(chatId)).toBe(true)
    expect(useChatStore.getState().pendingMessages[chatId]).toHaveLength(1)
    const messages = useChatStore.getState().messages[chatId] ?? []
    expect(messages.find((m) => m.id === 'old-msg')).toMatchObject({ content: 'Old partial' })
    const working = messages.find((m) => m.role === 'working')
    expect(working && 'isStreaming' in working ? working.isStreaming : true).toBe(false)
  })

  it('superseded chat_error finalizes old message but preserves active turn state', async () => {
    setupConnected()
    const chatId = 'session-1'
    useChatStore.getState().queuePending(chatId, 'Queued steer')
    useChatStore.getState().markSending(chatId)
    useChatStore.getState().handleMessageChunkResult({
      attempt: 1,
      chatId,
      content: 'Old partial',
      messageId: 'old-msg',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    useChatStore.getState().handleTelemetryEvent(chatId, {
      attempt: 1,
      chatId,
      event: { text: 'Old work' },
      type: 'telemetry',
    })

    useChatStore.getState().handleChatErrorResult({
      chatId,
      code: 500,
      message: 'Old failure',
      messageId: 'old-msg',
      turnActive: true,
      type: 'chat_error',
    })

    expect(useChatStore.getState().sendingChatIds.has(chatId)).toBe(true)
    expect(useChatStore.getState().pendingMessages[chatId]).toHaveLength(1)
    const messages = useChatStore.getState().messages[chatId] ?? []
    expect(messages.find((m) => m.id === 'old-msg')).toMatchObject({ content: 'Old partial' })
    expect(messages.find((m) => m.id === 'error-old-msg')).toMatchObject({
      content: 'Old failure',
      isError: true,
    })
    const working = messages.find((m) => m.role === 'working')
    expect(working && 'isStreaming' in working ? working.isStreaming : true).toBe(false)

    useChatStore.getState().handleMessageChunkResult({
      attempt: 1,
      chatId,
      content: 'Late chunk',
      messageId: 'old-msg',
      role: 'assistant',
      timestamp: new Date().toISOString(),
      type: 'message_chunk',
    })
    await vi.advanceTimersByTimeAsync(100)
    const finalMessages = useChatStore.getState().messages[chatId] ?? []
    expect(finalMessages.find((m) => m.id === 'old-msg')).toMatchObject({ content: 'Old partial' })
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
