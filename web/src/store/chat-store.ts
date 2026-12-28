import { toast } from 'sonner'
import { create } from 'zustand'

import type { WorkingItem } from '@/types/telemetry-types'
import type {
  ChatContinueParams,
  ChatErrorResult,
  CompleteResult,
  JsonRpcError,
  MessageChunkResult,
  MessageResult,
  MessageRetractResult,
  PlanningStatusResult,
  TelemetryEvent,
  TelemetryResult,
} from '@/types/websocket-types'

import { uuid } from '@/lib/id'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'
import {
  isThoughtEvent,
  isToolCompleteEvent,
  isToolErrorEvent,
  isToolStartEvent,
} from '@/store/telemetry-store'
import { useUIStore } from '@/store/ui-store'
import { useWebSocketStore } from '@/store/websocket-store'
const STREAM_FLUSH_INTERVAL_MS = 50

// A single ordered sequence of chat turns and working blocks, in the order they
// actually occurred - no separate keyed collection to keep in sync by ID.
export type ChatMessage = TextChatMessage | WorkingChatMessage

export interface PendingMessage {
  content: string
  localId: string
  sentAt: number
}

// A single "Agent working..." block, tracking the agent's telemetry (thoughts and
// tool calls) for one ReACT loop turn. Created lazily on the first telemetry event
// received after a user message (see handleTelemetryEvent) - never pre-created when
// the user message is sent, so it only ever appears once there is something to show.
export interface WorkingChatMessage {
  endTime: null | number
  id: string
  isPaused?: boolean
  isStreaming: boolean
  items: WorkingItem[]
  pauseReason?: string
  role: 'working'
  startTime: null | number
  timestamp: Date
}

interface ChatState {
  addMessage: (chatId: string, message: ChatMessage) => void
  cancelTurn: (chatId: string) => void
  clearChats: () => void
  clearMessages: (chatId: string) => void
  continuePlanning: (chatId: string) => void

  currentChatId: null | string
  finishWorking: (chatId: string) => void
  flushStreamingUpdates: () => void
  handleChatErrorResult: (chatErrorResult: ChatErrorResult) => void
  handleCompleteResult: (completeResult: CompleteResult) => void

  handleDisconnect: () => void
  handleErrorResponse: (error: JsonRpcError, chatId?: string) => void
  handleMessageChunkResult: (messageChunkResult: MessageChunkResult) => void
  handleMessageResult: (messageResult: MessageResult) => void
  handleMessageRetractResult: (messageRetractResult: MessageRetractResult) => void
  handlePlanningStatusResult: (result: PlanningStatusResult) => void
  handleTelemetryEvent: (chatId: string, telemetryResult: TelemetryResult) => void
  markSending: (chatId: string) => void
  messages: Record<string, ChatMessage[]>
  pendingMessages: Record<string, PendingMessage[]>
  queuePending: (chatId: string, content: string) => void
  // Chats with a chat.send round-trip in flight (until a complete/chat_error result).
  sendingChatIds: Set<string>
  sendMessage: (chatId: string, message: string) => void
  subscribeChat: (chatId: string) => void
  subscribedChatIds: Set<string>
  unsubscribeChat: (chatId: string) => void
}

// A regular user/assistant/system chat bubble.
interface TextChatMessage {
  content: string
  id: string
  isError?: boolean
  role: 'assistant' | 'system' | 'user'
  timestamp: Date
}

// Module-level accumulators for streaming and throttling. Content is segmented by
// LLM attempt so a retracted attempt can be removed without disturbing valid turns.
const streamingSegments = new Map<string, Map<number, string>>()
const pendingFlushTimers = new Map<string, ReturnType<typeof setTimeout>>()
const pendingMessageIds = new Set<string>()
const finalizedMessageIds = new Set<string>()
const messageChatIds = new Map<string, string>()

function findChatIdForMessage(
  messages: Record<string, ChatMessage[]>,
  messageId: string,
): string | undefined {
  const mapped = messageChatIds.get(messageId)
  if (mapped) return mapped
  for (const [chatId, chatMessages] of Object.entries(messages)) {
    if (chatMessages.some((m) => m.id === messageId)) {
      return chatId
    }
  }
  return undefined
}

// Returns a new Set with chatId removed (same reference when it is absent).
function withoutChatId(chatIds: Set<string>, chatId: string): Set<string> {
  if (!chatIds.has(chatId)) return chatIds
  const next = new Set(chatIds)
  next.delete(chatId)
  return next
}

let thoughtCounter = 0

function appendStreamingSegment(messageId: string, attempt: number, content: string): void {
  const segments = streamingSegments.get(messageId) ?? new Map<number, string>()
  segments.set(attempt, (segments.get(attempt) ?? '') + content)
  streamingSegments.set(messageId, segments)
}

// Applies a single telemetry event to a working message's items array, returning a
// new array (or the same array reference if the event didn't match anything, e.g. a
// ToolComplete/ToolError for a taskId we never saw a ToolStart for).
function applyTelemetryEvent(
  items: WorkingItem[],
  event: TelemetryEvent,
  attempt: number,
): WorkingItem[] {
  if (isToolStartEvent(event)) {
    const existingIndex = items.findIndex(
      (item) => item.type === 'tool' && item.taskId === event.taskId && item.attempt === attempt,
    )
    if (existingIndex !== -1) return items

    const newTool: WorkingItem = {
      attempt,
      status: 'running',
      taskId: event.taskId,
      thought: event.thought,
      toolName: event.toolName,
      type: 'tool',
    }
    return [...items, newTool]
  }

  if (isToolErrorEvent(event)) {
    const itemIndex = items.findIndex(
      (item) => item.type === 'tool' && item.taskId === event.taskId && item.attempt === attempt,
    )
    if (itemIndex === -1) return items
    const updatedItems = [...items]
    const existingTool = updatedItems[itemIndex]
    if (existingTool.type === 'tool') {
      updatedItems[itemIndex] = {
        ...existingTool,
        errorMessage: event.error,
        status: 'error',
      }
    }
    return updatedItems
  }

  if (isToolCompleteEvent(event)) {
    const itemIndex = items.findIndex(
      (item) => item.type === 'tool' && item.taskId === event.taskId && item.attempt === attempt,
    )
    if (itemIndex === -1) return items
    const updatedItems = [...items]
    const existingTool = updatedItems[itemIndex]
    if (existingTool.type === 'tool') {
      updatedItems[itemIndex] = {
        ...existingTool,
        status: 'complete',
      }
    }
    return updatedItems
  }

  if (isThoughtEvent(event)) {
    const last = items.at(-1)
    if (last && last.type === 'thought' && last.attempt === attempt) {
      const updatedItems = [...items]
      updatedItems[updatedItems.length - 1] = {
        ...last,
        text: last.text + event.text,
      }
      return updatedItems
    }
    thoughtCounter++
    const newThought: WorkingItem = {
      attempt,
      id: `thought-${thoughtCounter}-${Date.now()}`,
      text: event.text,
      type: 'thought',
    }
    return [...items, newThought]
  }

  return items
}

function streamingContentFor(messageId: string): string {
  const segments = streamingSegments.get(messageId)
  return segments ? [...segments.values()].join('') : ''
}

// Replaces the content of the text message with the given id, leaving working
// messages (which have no content field) untouched. Returns the same array when no
// message changes so unrelated chat subscribers do not re-render on every flush.
function updateMessageContent(
  messages: ChatMessage[],
  messageId: string,
  content: string,
): ChatMessage[] {
  const changes = messages.some(
    (msg) => msg.id === messageId && msg.role !== 'working' && msg.content !== content,
  )
  if (!changes) return messages
  return messages.map((msg) =>
    msg.id === messageId && msg.role !== 'working' ? { ...msg, content } : msg,
  )
}

export const useChatStore = create<ChatState>((set, get) => ({
  addMessage: (chatId: string, message: ChatMessage) => {
    set((state) => {
      const existing = state.messages[chatId] ?? []
      if (existing.some((m) => m.id === message.id)) {
        return state
      }
      return {
        messages: {
          ...state.messages,
          [chatId]: [...existing, message],
        },
      }
    })
  },
  cancelTurn: (chatId: string) => {
    set((state) => ({
      pendingMessages: {
        ...state.pendingMessages,
        [chatId]: [],
      },
    }))
    const teamId = useAuthStore.getState().currentTeamId
    useWebSocketStore.getState().send('chat.cancel', { chatId, teamId: teamId || undefined })
  },
  clearChats: () => {
    set({
      currentChatId: null,
      messages: {},
      pendingMessages: {},
      sendingChatIds: new Set<string>(),
      subscribedChatIds: new Set<string>(),
    })

    streamingSegments.clear()
    pendingMessageIds.clear()
    finalizedMessageIds.clear()
    messageChatIds.clear()
    thoughtCounter = 0

    for (const timer of pendingFlushTimers.values()) {
      clearTimeout(timer)
    }
    pendingFlushTimers.clear()

    useCanvasStore.getState().clearCanvases()
  },

  clearMessages: (chatId: string) => {
    set((state) => {
      const newMessages = { ...state.messages }
      delete newMessages[chatId]
      const newPendingMessages = { ...state.pendingMessages }
      delete newPendingMessages[chatId]
      return { messages: newMessages, pendingMessages: newPendingMessages }
    })
  },

  continuePlanning: (chatId: string) => {
    const { selectedModelName, selectedProviderId } = useUIStore.getState()
    const teamId = useAuthStore.getState().currentTeamId

    set((state) => {
      const chatMessages = state.messages[chatId] ?? []
      const updatedMessages = chatMessages.map((m) =>
        m.role === 'working' && m.isPaused ? { ...m, isPaused: false, isStreaming: true } : m,
      )
      return {
        messages: {
          ...state.messages,
          [chatId]: updatedMessages,
        },
        sendingChatIds: state.sendingChatIds.has(chatId)
          ? state.sendingChatIds
          : new Set(state.sendingChatIds).add(chatId),
      }
    })

    const params: ChatContinueParams = {
      chatId,
      modelName: selectedModelName || undefined,
      providerId: selectedProviderId || undefined,
      teamId: teamId || undefined,
    }
    useWebSocketStore.getState().send('chat.continue', params)
  },

  currentChatId: null,

  finishWorking: (chatId: string) => {
    set((state) => {
      const chatMessages = state.messages[chatId] ?? []
      const openIndex = chatMessages.findIndex((m) => m.role === 'working' && m.isStreaming)
      if (openIndex === -1) return state

      const existing = chatMessages[openIndex]
      if (existing.role !== 'working') return state

      const updatedMessages = [...chatMessages]
      updatedMessages[openIndex] = { ...existing, endTime: Date.now(), isStreaming: false }
      return {
        messages: {
          ...state.messages,
          [chatId]: updatedMessages,
        },
      }
    })
  },

  flushStreamingUpdates: () => {
    for (const [messageId, timer] of pendingFlushTimers.entries()) {
      clearTimeout(timer)
      pendingFlushTimers.delete(messageId)

      const accumulatedContent = streamingContentFor(messageId)
      set((state) => {
        const updatedMessages: Record<string, ChatMessage[]> = {}
        for (const [chatId, chatMessages] of Object.entries(state.messages)) {
          updatedMessages[chatId] = updateMessageContent(
            chatMessages,
            messageId,
            accumulatedContent,
          )
        }
        return { messages: updatedMessages }
      })
    }
  },

  handleChatErrorResult: (chatErrorResult: ChatErrorResult) => {
    const { chatId, message, messageId, turnActive } = chatErrorResult
    const activeChatId = chatId || get().currentChatId
    if (!activeChatId) return
    const superseded = turnActive === true

    const pendingTimer = pendingFlushTimers.get(messageId)
    if (pendingTimer) {
      clearTimeout(pendingTimer)
      pendingFlushTimers.delete(messageId)
    }
    const accumulatedContent = streamingContentFor(messageId)
    if (accumulatedContent) {
      set((state) => {
        const chatMessages = state.messages[activeChatId] ?? []
        return {
          messages: {
            ...state.messages,
            [activeChatId]: updateMessageContent(chatMessages, messageId, accumulatedContent),
          },
        }
      })
    }
    streamingSegments.delete(messageId)
    pendingMessageIds.delete(messageId)
    messageChatIds.delete(messageId)
    finalizedMessageIds.add(messageId)

    get().addMessage(activeChatId, {
      content: message,
      id: `error-${messageId}`,
      isError: true,
      role: 'assistant',
      timestamp: new Date(),
    })

    set((state) => ({
      pendingMessages: superseded
        ? state.pendingMessages
        : {
            ...state.pendingMessages,
            [activeChatId]: [],
          },
      sendingChatIds: superseded
        ? state.sendingChatIds.has(activeChatId)
          ? state.sendingChatIds
          : new Set(state.sendingChatIds).add(activeChatId)
        : withoutChatId(state.sendingChatIds, activeChatId),
    }))
    get().finishWorking(activeChatId)
  },

  handleCompleteResult: (completeResult: CompleteResult) => {
    const { chatId, messageId, turnActive } = completeResult

    if (messageId) {
      const targetChatId = chatId || findChatIdForMessage(get().messages, messageId)
      if (targetChatId) {
        get().finishWorking(targetChatId)
        set((state) => {
          const sendingChatIds =
            turnActive === true
              ? state.sendingChatIds.has(targetChatId)
                ? state.sendingChatIds
                : new Set(state.sendingChatIds).add(targetChatId)
              : withoutChatId(state.sendingChatIds, targetChatId)
          return {
            pendingMessages:
              turnActive === true
                ? state.pendingMessages
                : {
                    ...state.pendingMessages,
                    [targetChatId]: [],
                  },
            sendingChatIds,
          }
        })
      }

      const pendingTimer = pendingFlushTimers.get(messageId)
      if (pendingTimer) {
        clearTimeout(pendingTimer)
        pendingFlushTimers.delete(messageId)
      }

      if (streamingSegments.has(messageId)) {
        const completeContent = streamingContentFor(messageId)

        if (targetChatId) {
          set((state) => {
            const chatMessages = state.messages[targetChatId] ?? []
            return {
              messages: {
                ...state.messages,
                [targetChatId]: updateMessageContent(chatMessages, messageId, completeContent),
              },
            }
          })
        }
        streamingSegments.delete(messageId)
      }
      pendingMessageIds.delete(messageId)
      messageChatIds.delete(messageId)
    }

    if (chatId && !messageId) {
      // Chat load complete marker (history replay from chat.subscribe). The working
      // block kept in memory across a disconnect is stale: reconcile it against the
      // authoritative turnActive marker. Missing marker falls back to last-role
      // inference so older servers still work.
      set((state) => {
        const chatMessages = state.messages[chatId] ?? []
        const openIndex = chatMessages.findIndex((m) => m.role === 'working' && m.isStreaming)
        const lastMessage = [...chatMessages].reverse().find((m) => m.role !== 'working')
        const lastEntry = chatMessages.at(-1)
        const trailingClosedWorking = lastEntry?.role === 'working' && !lastEntry.isStreaming

        let updatedMessages = chatMessages
        let sendingChatIds = state.sendingChatIds

        if (turnActive === true) {
          // The turn is still running on the server. Drop the partial block so the
          // replayed telemetry from ChatFluxRegistry builds a clean, authoritative one.
          updatedMessages = chatMessages.filter((m) => !(m.role === 'working' && m.isStreaming))
          if (!sendingChatIds.has(chatId)) {
            sendingChatIds = new Set(sendingChatIds).add(chatId)
          }
        } else if (turnActive === false) {
          // Close any open block and clear sending state; the server says no turn is active.
          if (openIndex !== -1) {
            const existing = updatedMessages[openIndex]
            if (existing.role === 'working') {
              updatedMessages = [...updatedMessages]
              updatedMessages[openIndex] = {
                ...existing,
                endTime: existing.endTime ?? Date.now(),
                isStreaming: false,
              }
            }
          }
          sendingChatIds = withoutChatId(sendingChatIds, chatId)
        } else if (!trailingClosedWorking && lastMessage?.role === 'user') {
          updatedMessages = chatMessages.filter((m) => !(m.role === 'working' && m.isStreaming))
          if (!sendingChatIds.has(chatId)) {
            sendingChatIds = new Set(sendingChatIds).add(chatId)
          }
        } else if (trailingClosedWorking || (openIndex !== -1 && lastMessage)) {
          if (openIndex !== -1) {
            const existing = updatedMessages[openIndex]
            if (existing.role === 'working') {
              updatedMessages = [...updatedMessages]
              updatedMessages[openIndex] = {
                ...existing,
                endTime: existing.endTime ?? Date.now(),
                isStreaming: false,
              }
            }
          }
          sendingChatIds = withoutChatId(sendingChatIds, chatId)
        }

        return {
          messages: {
            ...state.messages,
            [chatId]: updatedMessages,
          },
          pendingMessages: {
            ...state.pendingMessages,
            [chatId]: [],
          },
          sendingChatIds,
        }
      })
    } else if (chatId) {
      set((state) => ({
        messages: {
          ...state.messages,
          [chatId]: state.messages[chatId] ?? [],
        },
        pendingMessages:
          turnActive === true
            ? state.pendingMessages
            : {
                ...state.pendingMessages,
                [chatId]: [],
              },
      }))
    }
  },

  handleDisconnect: () => {
    // Clear all active operations and streaming state
    set({ pendingMessages: {}, sendingChatIds: new Set<string>() })
    thoughtCounter = 0

    // Flush any pending streaming content
    for (const [messageId, timer] of pendingFlushTimers.entries()) {
      clearTimeout(timer)
      pendingFlushTimers.delete(messageId)

      const accumulatedContent = streamingContentFor(messageId)
      set((state) => {
        const updatedMessages: Record<string, ChatMessage[]> = {}
        for (const [chatId, chatMessages] of Object.entries(state.messages)) {
          updatedMessages[chatId] = updateMessageContent(
            chatMessages,
            messageId,
            accumulatedContent,
          )
        }
        return { messages: updatedMessages }
      })
    }

    // Clear streaming accumulators
    streamingSegments.clear()
    pendingMessageIds.clear()
    finalizedMessageIds.clear()
    messageChatIds.clear()

    // Clear canvas
    useCanvasStore.getState().clearCanvases()
  },

  handleErrorResponse: (error: JsonRpcError, chatId?: string) => {
    const targetChatId = chatId || get().currentChatId
    if (!targetChatId) return

    for (const [messageId, ownerChatId] of messageChatIds.entries()) {
      if (ownerChatId !== targetChatId) continue
      // Only tear down in-flight turns: finalized messages keep no mapping, so this
      // must not unfinalize completed messages of other turns in the same chat.
      if (
        !pendingFlushTimers.has(messageId) &&
        !streamingSegments.has(messageId) &&
        !pendingMessageIds.has(messageId)
      ) {
        continue
      }
      const timer = pendingFlushTimers.get(messageId)
      if (timer) {
        clearTimeout(timer)
        pendingFlushTimers.delete(messageId)
        const accumulatedContent = streamingContentFor(messageId)
        if (accumulatedContent) {
          set((state) => {
            const chatMessages = state.messages[targetChatId] ?? []
            return {
              messages: {
                ...state.messages,
                [targetChatId]: updateMessageContent(chatMessages, messageId, accumulatedContent),
              },
            }
          })
        }
      }
      streamingSegments.delete(messageId)
      pendingMessageIds.delete(messageId)
      messageChatIds.delete(messageId)
    }

    // Add error message to chat
    const errorMessage: ChatMessage = {
      content: error.message,
      id: `error-${Date.now()}`,
      isError: true,
      role: 'assistant' as const,
      timestamp: new Date(),
    }
    get().addMessage(targetChatId, errorMessage)

    // Clear active operation only for this chat and close out its working block
    set((state) => ({
      pendingMessages: {
        ...state.pendingMessages,
        [targetChatId]: [],
      },
      sendingChatIds: withoutChatId(state.sendingChatIds, targetChatId),
    }))
    get().finishWorking(targetChatId)
  },

  handleMessageChunkResult: (messageChunkResult: MessageChunkResult) => {
    const { attempt, chatId, content, messageId, timestamp } = messageChunkResult
    const activeChatId = chatId || get().currentChatId
    if (!activeChatId) return
    if (finalizedMessageIds.has(messageId)) return

    appendStreamingSegment(messageId, attempt, content)
    messageChatIds.set(messageId, activeChatId)
    const newContent = streamingContentFor(messageId)

    if (!pendingMessageIds.has(messageId)) {
      pendingMessageIds.add(messageId)
      const streamingMessage: ChatMessage = {
        content: newContent,
        id: messageId,
        role: 'assistant',
        timestamp: timestamp ? new Date(timestamp) : new Date(),
      }
      set((state) => {
        const chatMsgs = state.messages[activeChatId] ?? []
        if (chatMsgs.some((m) => m.id === messageId)) {
          return state
        }
        const unpausedMsgs = chatMsgs.map((m) =>
          m.role === 'working' && m.isPaused ? { ...m, isPaused: false } : m,
        )
        return {
          messages: {
            ...state.messages,
            [activeChatId]: [...unpausedMsgs, streamingMessage],
          },
        }
      })
    }

    const existingTimer = pendingFlushTimers.get(messageId)
    if (existingTimer) {
      clearTimeout(existingTimer)
    }

    const timer = setTimeout(() => {
      pendingFlushTimers.delete(messageId)
      const accumulatedContent = streamingContentFor(messageId)

      set((state) => {
        const chatMessages = state.messages[activeChatId] ?? []
        return {
          messages: {
            ...state.messages,
            [activeChatId]: updateMessageContent(chatMessages, messageId, accumulatedContent),
          },
        }
      })
    }, STREAM_FLUSH_INTERVAL_MS)
    pendingFlushTimers.set(messageId, timer)
  },

  handleMessageResult: (messageResult: MessageResult) => {
    const { chatId, content, messageId, role, timestamp } = messageResult
    if (!chatId) return

    const pendingTimer = pendingFlushTimers.get(messageId)
    if (pendingTimer) {
      clearTimeout(pendingTimer)
      pendingFlushTimers.delete(messageId)
    }
    streamingSegments.delete(messageId)
    pendingMessageIds.delete(messageId)
    // Remove the owner mapping: the message is final and must never be torn down again
    // (and a duplicate chunk with this id is already rejected via finalizedMessageIds).
    messageChatIds.delete(messageId)
    finalizedMessageIds.add(messageId)

    const msg: ChatMessage = {
      content,
      id: messageId,
      role: role,
      timestamp: timestamp ? new Date(timestamp) : new Date(),
    }

    set((state) => {
      const existingMessages = state.messages[chatId] ?? []
      const unpausedMessages = existingMessages.map((m) =>
        m.role === 'working' && m.isPaused ? { ...m, isPaused: false } : m,
      )
      const index = unpausedMessages.findIndex((m) => m.id === messageId)
      let updatedMessages: ChatMessage[]
      if (index >= 0) {
        updatedMessages = [...unpausedMessages]
        updatedMessages[index] = msg
      } else if (role === 'user') {
        const workingIndex = unpausedMessages.findIndex(
          (m) => m.role === 'working' && m.isStreaming,
        )
        const streamingAssistantIndex = unpausedMessages.findIndex(
          (m) => m.role === 'assistant' && pendingMessageIds.has(m.id),
        )
        const insertIndex = workingIndex >= 0 ? workingIndex : streamingAssistantIndex
        if (insertIndex >= 0) {
          updatedMessages = [...unpausedMessages]
          updatedMessages.splice(insertIndex, 0, msg)
        } else {
          updatedMessages = [...unpausedMessages, msg]
        }
      } else {
        updatedMessages = [...unpausedMessages, msg]
      }

      let pendingMessages = state.pendingMessages
      if (role === 'user') {
        const chatPending = state.pendingMessages[chatId] ?? []
        const pendingIndex = chatPending.findIndex((pending) => pending.content === content)
        if (pendingIndex >= 0) {
          pendingMessages = {
            ...state.pendingMessages,
            [chatId]: [
              ...chatPending.slice(0, pendingIndex),
              ...chatPending.slice(pendingIndex + 1),
            ],
          }
        }
      }

      return {
        messages: {
          ...state.messages,
          [chatId]: updatedMessages,
        },
        pendingMessages,
      }
    })
  },

  handleMessageRetractResult: (messageRetractResult: MessageRetractResult) => {
    const { attempt, chatId, messageId } = messageRetractResult
    const activeChatId = chatId || get().currentChatId
    if (!activeChatId) return

    const segments = streamingSegments.get(messageId)
    segments?.delete(attempt)
    const hasContent = segments !== undefined && segments.size > 0
    if (!hasContent) {
      streamingSegments.delete(messageId)
    }

    const pendingTimer = pendingFlushTimers.get(messageId)
    if (pendingTimer) {
      clearTimeout(pendingTimer)
      pendingFlushTimers.delete(messageId)
    }

    set((state) => {
      const chatMessages = state.messages[activeChatId] ?? []
      const remainingContent = streamingContentFor(messageId)
      const updatedMessages = chatMessages.flatMap((message): ChatMessage[] => {
        if (message.role === 'working') {
          if (!message.isStreaming) return [message]
          const items = message.items.filter((item) => item.attempt !== attempt)
          if (items.length === message.items.length) return [message]
          if (items.length === 0) return []
          return [{ ...message, items }]
        }
        if (message.id === messageId) {
          return hasContent ? [{ ...message, content: remainingContent }] : []
        }
        return [message]
      })
      return {
        messages: {
          ...state.messages,
          [activeChatId]: updatedMessages,
        },
      }
    })

    if (!hasContent) {
      pendingMessageIds.delete(messageId)
    }
  },

  handlePlanningStatusResult: (result: PlanningStatusResult) => {
    const { chatId, reason, status, turnActive } = result
    const activeChatId = chatId || get().currentChatId
    if (!activeChatId) return
    if (turnActive === true) {
      get().finishWorking(activeChatId)
      return
    }

    set((state) => {
      const chatMessages = state.messages[activeChatId] ?? []
      if (status === 'paused') {
        const lastIndex = chatMessages.findLastIndex((m) => m.role === 'working')
        let updatedMessages: ChatMessage[]
        if (lastIndex !== -1) {
          const existing = chatMessages[lastIndex] as WorkingChatMessage
          const updated: WorkingChatMessage = {
            ...existing,
            endTime: existing.endTime ?? Date.now(),
            isPaused: true,
            isStreaming: false,
            pauseReason: reason ?? existing.pauseReason,
          }
          updatedMessages = [...chatMessages]
          updatedMessages[lastIndex] = updated
        } else {
          const newWorking: WorkingChatMessage = {
            endTime: Date.now(),
            id: `working-${Date.now()}`,
            isPaused: true,
            isStreaming: false,
            items: [],
            pauseReason: reason ?? 'max_iterations',
            role: 'working',
            startTime: null,
            timestamp: new Date(),
          }
          updatedMessages = [...chatMessages, newWorking]
        }
        return {
          messages: {
            ...state.messages,
            [activeChatId]: updatedMessages,
          },
          sendingChatIds: withoutChatId(state.sendingChatIds, activeChatId),
        }
      }

      const updatedMessages = chatMessages.map((m) =>
        m.role === 'working' ? { ...m, isPaused: false } : m,
      )
      return {
        messages: {
          ...state.messages,
          [activeChatId]: updatedMessages,
        },
      }
    })
  },

  handleTelemetryEvent: (chatId: string, telemetryResult: TelemetryResult) => {
    const event = telemetryResult.event

    set((state) => {
      const chatMessages = state.messages[chatId] ?? []
      // Find the currently open working block for this chat, if any (isStreaming still
      // true - i.e. not yet finished by handleCompleteResult/handleErrorResponse).
      const openIndex = chatMessages.findIndex((m) => m.role === 'working' && m.isStreaming)

      if (openIndex !== -1) {
        const existing = chatMessages[openIndex]
        if (existing.role !== 'working') return state

        const items = applyTelemetryEvent(existing.items, event, telemetryResult.attempt)
        if (items === existing.items) return state

        const updatedMessages = [...chatMessages]
        updatedMessages[openIndex] = { ...existing, items }
        return {
          messages: {
            ...state.messages,
            [chatId]: updatedMessages,
          },
        }
      }

      // No open working block - this is the first telemetry event for a new turn, so
      // lazily create the working message now (never pre-created on user message send).
      const newWorking: WorkingChatMessage = {
        endTime: null,
        id: `working-${Date.now()}`,
        isStreaming: true,
        items: applyTelemetryEvent([], event, telemetryResult.attempt),
        role: 'working',
        startTime: Date.now(),
        timestamp: new Date(),
      }
      return {
        messages: {
          ...state.messages,
          [chatId]: [...chatMessages, newWorking],
        },
      }
    })
  },

  markSending: (chatId: string) => {
    set((state) => ({
      sendingChatIds: state.sendingChatIds.has(chatId)
        ? state.sendingChatIds
        : new Set(state.sendingChatIds).add(chatId),
    }))
  },

  messages: {},

  pendingMessages: {},

  queuePending: (chatId: string, content: string) => {
    const pending: PendingMessage = {
      content,
      localId: uuid(),
      sentAt: Date.now(),
    }
    set((state) => ({
      pendingMessages: {
        ...state.pendingMessages,
        [chatId]: [...(state.pendingMessages[chatId] ?? []), pending],
      },
    }))
  },

  sendingChatIds: new Set<string>(),

  sendMessage: (chatId: string, message: string) => {
    const { selectedModelName, selectedProviderId } = useUIStore.getState()
    const teamId = useAuthStore.getState().currentTeamId
    if (!teamId) {
      toast.error('No team selected')
      return
    }
    if (!selectedProviderId) {
      toast.error('No model provider selected')
      return
    }
    if (!selectedModelName) {
      toast.error('No model selected')
      return
    }
    if (!chatId) {
      toast.error('No chat selected')
      return
    }

    const params = {
      chatId,
      message,
      modelName: selectedModelName,
      providerId: selectedProviderId,
      teamId,
    }

    get().queuePending(chatId, message)
    set((state) => ({
      sendingChatIds: state.sendingChatIds.has(chatId)
        ? state.sendingChatIds
        : new Set(state.sendingChatIds).add(chatId),
    }))
    useWebSocketStore.getState().send('chat.send', params)
  },

  subscribeChat: (chatId: string) => {
    const subscribed = get().subscribedChatIds
    if (subscribed.has(chatId)) {
      set({ currentChatId: chatId })
      return
    }

    const nextSubscribed = new Set(subscribed)
    nextSubscribed.add(chatId)

    set({ currentChatId: chatId, subscribedChatIds: nextSubscribed })

    const teamId = useAuthStore.getState().currentTeamId
    useWebSocketStore.getState().send('chat.subscribe', { chatId, teamId: teamId || undefined })
  },

  subscribedChatIds: new Set<string>(),

  unsubscribeChat: (chatId: string) => {
    const subscribed = get().subscribedChatIds
    if (!subscribed.has(chatId)) return

    const nextSubscribed = new Set(subscribed)
    nextSubscribed.delete(chatId)

    set((state) => ({
      currentChatId: state.currentChatId === chatId ? null : state.currentChatId,
      subscribedChatIds: nextSubscribed,
    }))

    useWebSocketStore.getState().send('chat.unsubscribe', { chatId })
  },
}))
