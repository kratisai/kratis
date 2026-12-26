import { toast } from 'sonner'
import { create } from 'zustand'

import type {
  CanvasResult,
  ChatErrorResult,
  ChatUsageChangedResult,
  ClientRpcMethods,
  CompleteResult,
  ExecutionActivityResult,
  ExecutionDiffChangedResult,
  ExecutionLogsResult,
  ExecutionOutputResult,
  ExecutionStatusChangedResult,
  IngestionResult,
  JsonRpcResponse,
  MessageChunkResult,
  MessageResult,
  MessageRetractResult,
  PlanningStatusResult,
  TeamEntityChangedResult,
  TelemetryResult,
  UserEntityChangedResult,
} from '@/types/websocket-types'

import { DIFF_QUERY_KEYS } from '@/hooks/use-diff'
import { TEAM_SKILLS_QUERY_KEY } from '@/hooks/use-team-skills'
import { isRefreshTokenRejected, refreshAccessToken } from '@/lib/auth-api'
import { queryClient } from '@/lib/query-client'
import { useActivityStore } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'
import { useChatStore } from '@/store/chat-store'
import { useExecutionStore } from '@/store/execution-store'
import { INVALID_TOKEN_CODE, NOT_AUTHENTICATED_CODE } from '@/types/websocket-types'

const WS_URL = import.meta.env.VITE_WS_URL || '/ws/client'
const HEARTBEAT_INTERVAL_MS = 5 * 60_000
const PONG_TIMEOUT_MS = 30_000
const MAX_RECONNECT_DELAY_MS = 30_000
const MAX_SUBSCRIPTION_RETRIES = 3
const ACTIVITY_BATCH_FLUSH_MS = 70

// Subscriptions are declarative: their wire frames are (re)issued from store state by
// resubscribe() once the server confirms the session. They must never be queued in send().
const SUBSCRIPTION_METHODS = new Set<string>([
  'chat.subscribe',
  'chat.unsubscribe',
  'execution.subscribe',
  'execution.unsubscribe',
  'subscribe',
  'unsubscribe',
])

const REPOSITORIES_QUERY_KEY = 'repositories'
const CHAT_EXECUTIONS_QUERY_KEY = 'chat-executions'

interface WebSocketState {
  connect: () => void
  disconnect: () => void
  error: null | string
  isConnected: boolean
  isConnecting: boolean
  resetAuthAndStop: (errorMessage?: string) => void
  send: <M extends keyof ClientRpcMethods>(method: M, params: ClientRpcMethods[M]) => void
  subscribe: (teamId: string) => void
  subscribedTeamId: null | string
  unsubscribe: (teamId: string) => void
}

export function teamEntityQueryKey(entity: string, teamId: string): null | string[] {
  switch (entity) {
    case 'CHATS':
      return ['chats', teamId]
    case 'CREDENTIALS':
      return ['credentials', teamId]
    case 'ENVIRONMENTS':
      return ['environments', teamId]
    case 'MODEL_PROVIDERS':
      return ['model-providers', teamId]
    case 'PERMISSIONS':
      return ['permissions', teamId]
    case 'REPOSITORIES':
      return [REPOSITORIES_QUERY_KEY, teamId]
    case 'SKILLS':
      return [TEAM_SKILLS_QUERY_KEY, teamId]
    case 'TEAM_WIKI':
      return ['team-wiki', teamId]
    case 'USAGE':
      return ['team-usage-summary', teamId]
    default:
      return null
  }
}

let messageIdCounter = 0

export function resyncActiveExecution(): void {
  const currentChatId = useChatStore.getState().currentChatId
  if (currentChatId) {
    void queryClient.invalidateQueries({ queryKey: [CHAT_EXECUTIONS_QUERY_KEY, currentChatId] })
  }
}

export const useWebSocketStore = create<WebSocketState>((set, _get) => {
  let ws: null | WebSocket = null
  let reconnectTimer: null | ReturnType<typeof setTimeout> = null
  let reconnectAttempts = 0
  let subscribedTeamId: null | string = null
  let heartbeatTimer: null | ReturnType<typeof setInterval> = null
  let pongTimeoutTimer: null | ReturnType<typeof setTimeout> = null
  let pongDeadline: null | number = null
  let lastPingSentAt = 0
  let lastInboundAt = 0
  let lastAuthToken: null | string = null
  let hasConnectedOnce = false
  let authenticated = false
  const messageQueue: { method: string; params: Record<string, unknown> }[] = []
  const inboundBuffer: JsonRpcResponse[] = []
  let flushTimer: null | number = null
  const pendingActivityResults: ExecutionActivityResult[] = []
  let activityFlushTimer: null | ReturnType<typeof setTimeout> = null
  let reauthenticatingInPlace = false
  const pendingSubscriptions = new Map<
    number,
    { method: string; params: Record<string, unknown> }
  >()
  const retrySubscriptionQueue: { method: string; params: Record<string, unknown> }[] = []
  let subscriptionRetries = 0
  let subscriptionRetryTimer: null | ReturnType<typeof setTimeout> = null
  let isRefreshing = false

  function resetAuthAndStop(errorMessage?: string) {
    disconnect()
    useAuthStore.getState().logout()
    const message = errorMessage || 'Session expired. Please sign in again.'
    set({
      error: message,
      isConnected: false,
      isConnecting: false,
    })
    toast.error(message)
  }

  async function handleAuthError(errorMessage?: string) {
    const { refreshToken } = useAuthStore.getState()
    if (!refreshToken) {
      resetAuthAndStop(errorMessage || 'Session expired. Please sign in again.')
      return
    }

    if (isRefreshing) {
      return
    }

    isRefreshing = true
    try {
      const data = await refreshAccessToken({ refreshToken })
      useAuthStore.getState().updateTokens(data.accessToken, data.refreshToken, data.expiresIn)
      if (ws && ws.readyState === WebSocket.OPEN) {
        if (lastAuthToken !== data.accessToken) {
          lastAuthToken = data.accessToken
          reauthenticate(data.accessToken)
        }
      } else {
        connect()
      }
    } catch (err) {
      if (isRefreshTokenRejected(err)) {
        resetAuthAndStop(
          err instanceof Error ? err.message : 'Session expired. Please sign in again.',
        )
      } else {
        set({ error: 'Connection lost. Reconnecting…', isConnected: false, isConnecting: false })
        if (ws) {
          cleanup()
        }
        scheduleReconnect()
      }
    } finally {
      isRefreshing = false
    }
  }

  function clearActivityFlushTimer() {
    if (activityFlushTimer !== null) {
      clearTimeout(activityFlushTimer)
      activityFlushTimer = null
    }
  }

  function flushActivityResults() {
    if (pendingActivityResults.length === 0) {
      clearActivityFlushTimer()
      return
    }
    const batch = pendingActivityResults.splice(0, pendingActivityResults.length)
    clearActivityFlushTimer()
    useActivityStore.getState().handleActivityEvents(batch)
  }

  function enqueueActivityResult(result: ExecutionActivityResult) {
    pendingActivityResults.push(result)
    // Human-in-the-loop frames must appear without waiting for the batch window, including
    // resolution frames so a stale prompt never lingers after it was answered elsewhere.
    if (result.detail?.hitl) {
      flushActivityResults()
      return
    }
    if (activityFlushTimer === null) {
      activityFlushTimer = setTimeout(flushActivityResults, ACTIVITY_BATCH_FLUSH_MS)
    }
  }

  function flushInbound() {
    flushTimer = null
    const batch = inboundBuffer.splice(0, inboundBuffer.length)
    for (const response of batch) {
      // Preserve ordering relative to activity frames while still coalescing them.
      if (response.result?.type !== 'execution_activity') {
        flushActivityResults()
      }
      dispatchResponse(response)
    }
  }

  function bufferInbound(response: JsonRpcResponse) {
    inboundBuffer.push(response)
    if (flushTimer === null) {
      if (typeof requestAnimationFrame === 'function') {
        flushTimer = requestAnimationFrame(flushInbound)
      } else {
        flushTimer = window.setTimeout(flushInbound, 16)
      }
    }
  }

  // Only after the server confirms the session: frames sent before auth are rejected and lost.
  function flushMessageQueue() {
    while (messageQueue.length > 0 && ws && ws.readyState === WebSocket.OPEN) {
      const queued = messageQueue.shift()
      if (queued) {
        const requestId = ++messageIdCounter
        ws.send(
          JSON.stringify({
            id: requestId,
            jsonrpc: '2.0',
            method: queued.method,
            params: queued.params,
          }),
        )
      }
    }
  }

  function dispatchResponse(response: JsonRpcResponse) {
    if (response.error) {
      const isAuthError =
        response.error.code === INVALID_TOKEN_CODE ||
        (response.error.code === NOT_AUTHENTICATED_CODE && !useAuthStore.getState().isAuthenticated)

      if (isAuthError) {
        void handleAuthError(response.error.message)
        return
      }

      if (response.id === 0) {
        set({ error: response.error.message })
        ws?.close()
        return
      }
      if (typeof response.id === 'number') {
        const failedSubscription = pendingSubscriptions.get(response.id)
        if (failedSubscription) {
          pendingSubscriptions.delete(response.id)
          scheduleSubscriptionRetry(failedSubscription)
        }
      }
      const errorData = response.error.data as Record<string, unknown> | undefined
      const errorChatId = errorData?.chatId as string | undefined

      if (errorChatId) {
        useChatStore.getState().handleErrorResponse(response.error, errorChatId)
      } else {
        toast.error(response.error.message)
      }
      return
    }

    if (response.result?.type) {
      const { type } = response.result
      // Any RPC result bearing our request id is the ack for a pending subscription
      // request, regardless of which result type the server chose to send first.
      if (typeof response.id === 'number') {
        confirmSubscription(response.id)
      }
      switch (type) {
        case 'auth': {
          authenticated = true
          set({ error: null, isConnected: true, isConnecting: false })
          const wasInPlaceReauth = reauthenticatingInPlace
          reauthenticatingInPlace = false
          // The socket is only usable once the server confirms the session: flush messages
          // queued while connecting. An in-place token refresh reuses the same server-side
          // session, so subscriptions (and the persisted activity list) are left untouched.
          flushMessageQueue()
          if (!wasInPlaceReauth) {
            resubscribe()
          }
          break
        }
        case 'canvas':
          handleCanvasResult(response.result)
          break
        case 'chat_error':
          handleChatErrorResult(response.result)
          break
        case 'chat_subscription':
          break
        case 'chat_usage_changed':
          handleChatUsageChangedResult(response.result)
          break
        case 'complete':
          handleCompleteResult(response.result)
          break
        case 'execution_activity':
          enqueueActivityResult(response.result)
          break
        case 'execution_diff_changed':
          handleExecutionDiffChangedResult(response.result)
          break
        case 'execution_logs':
          handleExecutionLogsResult(response.result)
          break
        case 'execution_output':
          handleExecutionOutputResult(response.result)
          break
        case 'execution_status_changed':
          handleExecutionStatusChangedResult(response.result)
          break
        case 'execution_subscription':
          break
        case 'ingestion':
          handleIngestionResult(response.result)
          break
        case 'message':
          handleMessageResult(response.result)
          break
        case 'message_chunk':
          handleMessageChunkResult(response.result)
          break
        case 'message_retract':
          handleMessageRetractResult(response.result)
          break
        case 'ping':
          break
        case 'planning_status':
          handlePlanningStatusResult(response.result)
          break
        case 'subscription':
          break
        case 'team_entity_changed':
          handleTeamEntityChangedResult(response.result)
          break
        case 'telemetry':
          handleTelemetryResult(response.result)
          break
        case 'user_entity_changed':
          handleUserEntityChangedResult(response.result)
          break
      }
    }
  }

  function handleMessageResult(messageResult: MessageResult) {
    useChatStore.getState().handleMessageResult(messageResult)
  }

  function handleMessageChunkResult(messageChunkResult: MessageChunkResult) {
    useChatStore.getState().handleMessageChunkResult(messageChunkResult)
  }

  function handleMessageRetractResult(messageRetractResult: MessageRetractResult) {
    useChatStore.getState().handleMessageRetractResult(messageRetractResult)
  }

  function handlePlanningStatusResult(result: PlanningStatusResult) {
    useChatStore.getState().handlePlanningStatusResult(result)
  }

  function handleCompleteResult(completeResult: CompleteResult) {
    useChatStore.getState().handleCompleteResult(completeResult)
  }

  function handleChatErrorResult(chatErrorResult: ChatErrorResult) {
    useChatStore.getState().handleChatErrorResult(chatErrorResult)
  }

  function handleTelemetryResult(telemetryResult: TelemetryResult) {
    useChatStore.getState().handleTelemetryEvent(telemetryResult.chatId, telemetryResult)
  }

  function handleExecutionOutputResult(result: ExecutionOutputResult) {
    const linePrefix =
      result.stream === 'stderr' ? '[Error]' : result.stream === 'agent' ? '[Agent]' : '[Output]'
    useExecutionStore.getState().addLog(result.executionId, `${linePrefix} ${result.line}`)
  }

  function handleExecutionLogsResult(result: ExecutionLogsResult) {
    useExecutionStore.getState().handleLogsResult(result)
  }

  function handleCanvasResult(canvasResult: CanvasResult) {
    useCanvasStore.getState().handleCanvasEvent(canvasResult)
  }

  function handleUserEntityChangedResult(result: UserEntityChangedResult) {
    if (result.entity === 'TEAMS') {
      void queryClient.invalidateQueries({ queryKey: ['teams'] })
    }
  }

  function sendSubscription(teamId: string, method: 'subscribe' | 'unsubscribe') {
    if (!ws || ws.readyState !== WebSocket.OPEN || !authenticated) return
    const requestId = ++messageIdCounter
    const params = { teamId }
    if (method === 'subscribe') {
      pendingSubscriptions.set(requestId, { method, params })
    }
    ws.send(
      JSON.stringify({
        id: requestId,
        jsonrpc: '2.0',
        method,
        params,
      }),
    )
  }

  function sendSubscriptionFrame(method: string, params: Record<string, unknown>) {
    if (!ws || ws.readyState !== WebSocket.OPEN) return
    const requestId = ++messageIdCounter
    pendingSubscriptions.set(requestId, { method, params })
    ws.send(JSON.stringify({ id: requestId, jsonrpc: '2.0', method, params }))
  }

  function sendSubscriptions(clearActivities: boolean) {
    if (!ws || ws.readyState !== WebSocket.OPEN) return

    if (subscribedTeamId) {
      sendSubscription(subscribedTeamId, 'subscribe')
    }

    const { subscribedChatIds } = useChatStore.getState()
    const currentTeamId = useAuthStore.getState().currentTeamId
    for (const chatId of subscribedChatIds) {
      sendSubscriptionFrame('chat.subscribe', {
        chatId,
        teamId: currentTeamId || undefined,
      })
    }

    for (const executionId of Object.keys(useExecutionStore.getState().subscriberCounts)) {
      // Only wipe local activity state when establishing a fresh server session, where
      // the server replays persisted activities. Retries must not wipe already-loaded logs.
      if (clearActivities) {
        useActivityStore.getState().clearActivities(executionId)
      }
      sendSubscriptionFrame('execution.subscribe', { executionId })
    }
  }

  /**
   * Re-issue every active subscription after the server confirms a new or reconnected session.
   * The server treats repeated subscribe calls as idempotent, so this is safe on reconnects.
   * In-place token refreshes deliberately do not call this: the server-side session keeps its
   * subscriptions, and replaying history would wipe local activity state for no reason.
   */
  function resubscribe() {
    subscriptionRetries = 0
    retrySubscriptionQueue.length = 0
    if (subscriptionRetryTimer !== null) {
      clearTimeout(subscriptionRetryTimer)
      subscriptionRetryTimer = null
    }
    sendSubscriptions(true)
  }

  function confirmSubscription(id: unknown) {
    if (typeof id === 'number' && pendingSubscriptions.delete(id)) {
      subscriptionRetries = 0
    }
  }

  function scheduleSubscriptionRetry(subscription: {
    method: string
    params: Record<string, unknown>
  }) {
    retrySubscriptionQueue.push(subscription)
    if (subscriptionRetries >= MAX_SUBSCRIPTION_RETRIES || subscriptionRetryTimer !== null) {
      return
    }
    subscriptionRetries++
    subscriptionRetryTimer = setTimeout(() => {
      subscriptionRetryTimer = null
      if (!ws || ws.readyState !== WebSocket.OPEN) {
        retrySubscriptionQueue.length = 0
        return
      }
      const batch = retrySubscriptionQueue.splice(0, retrySubscriptionQueue.length)
      for (const entry of batch) {
        sendSubscriptionFrame(entry.method, entry.params)
      }
    }, 1000 * subscriptionRetries)
  }

  function reauthenticate(token: string) {
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      reauthenticatingInPlace = false
      return
    }
    // Only skip resubscribe() when this socket has already authenticated once.
    // If initial auth failed (e.g., expired token on reconnect) or hasn't finished yet,
    // the server session holds no subscriptions and must resubscribe on confirmation.
    reauthenticatingInPlace = authenticated
    const requestId = ++messageIdCounter
    ws.send(
      JSON.stringify({
        id: requestId,
        jsonrpc: '2.0',
        method: 'auth',
        params: { token },
      }),
    )
  }

  function clearPongTimeout() {
    pongDeadline = null
    if (pongTimeoutTimer !== null) {
      clearTimeout(pongTimeoutTimer)
      pongTimeoutTimer = null
    }
  }

  function sendPing() {
    if (!ws || ws.readyState !== WebSocket.OPEN || pongTimeoutTimer !== null) return
    const requestId = ++messageIdCounter
    const sentAt = Date.now()
    lastPingSentAt = sentAt
    pongDeadline = sentAt + PONG_TIMEOUT_MS
    try {
      ws.send(
        JSON.stringify({
          id: requestId,
          jsonrpc: '2.0',
          method: 'ping',
          params: {},
        }),
      )
    } catch (error) {
      console.warn('WebSocket heartbeat send failed; forcing reconnect', error)
      clearPongTimeout()
      ws.close()
      return
    }

    // A half-open socket keeps ws.OPEN while the server has already dropped the
    // session, so detect a missed pong and reconnect.
    pongTimeoutTimer = setTimeout(() => {
      pongTimeoutTimer = null
      const deadlineMissed = pongDeadline !== null && lastInboundAt <= lastPingSentAt
      pongDeadline = null
      if (deadlineMissed) {
        console.warn('WebSocket heartbeat timed out; forcing reconnect')
        ws?.close()
      }
    }, PONG_TIMEOUT_MS)
  }

  function startHeartbeat() {
    if (heartbeatTimer !== null) return
    heartbeatTimer = setInterval(() => {
      sendPing()
    }, HEARTBEAT_INTERVAL_MS)
  }

  function stopHeartbeat() {
    if (heartbeatTimer !== null) {
      clearInterval(heartbeatTimer)
      heartbeatTimer = null
    }
    clearPongTimeout()
  }

  function handleResume() {
    if (!useAuthStore.getState().isAuthenticated) return
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return
    if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      connect()
      return
    }
    if (ws.readyState !== WebSocket.OPEN) return
    if (pongDeadline !== null && Date.now() >= pongDeadline && lastInboundAt <= lastPingSentAt) {
      console.warn('WebSocket heartbeat deadline missed while hidden; forcing reconnect')
      clearPongTimeout()
      ws.close()
      return
    }
    if (pongDeadline === null && Date.now() - lastInboundAt >= HEARTBEAT_INTERVAL_MS) {
      sendPing()
    }
  }

  let resumeListenersBound = false

  function bindResumeListeners() {
    // Re-registered on each connect() and detached in cleanup(), so the only alive
    // store instance ever holds these listeners (no orphaned closures after HMR
    // or test module resets).
    if (resumeListenersBound) return
    resumeListenersBound = true
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', handleResume)
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('pageshow', handleResume)
      window.addEventListener('online', handleResume)
    }
  }

  function cleanup() {
    if (resumeListenersBound) {
      resumeListenersBound = false
      if (typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', handleResume)
      }
      if (typeof window !== 'undefined') {
        window.removeEventListener('pageshow', handleResume)
        window.removeEventListener('online', handleResume)
      }
    }
    if (ws) {
      ws.onopen = null
      ws.onmessage = null
      ws.onerror = null
      ws.onclose = null
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        ws.close()
      }
      ws = null
    }
    flushActivityResults()
    if (reconnectTimer) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
    if (subscriptionRetryTimer !== null) {
      clearTimeout(subscriptionRetryTimer)
      subscriptionRetryTimer = null
    }
    pendingSubscriptions.clear()
    retrySubscriptionQueue.length = 0
    subscriptionRetries = 0
    if (flushTimer !== null) {
      if (typeof cancelAnimationFrame === 'function') {
        cancelAnimationFrame(flushTimer)
      } else {
        clearTimeout(flushTimer)
      }
      flushTimer = null
    }
    clearActivityFlushTimer()
    stopHeartbeat()
    inboundBuffer.length = 0
    isRefreshing = false
    authenticated = false
    reauthenticatingInPlace = false
  }

  function scheduleReconnect() {
    if (reconnectTimer !== null) return
    reconnectAttempts++
    const timeout = Math.min(
      1000 * Math.pow(2, Math.min(reconnectAttempts, 6)),
      MAX_RECONNECT_DELAY_MS,
    )
    reconnectTimer = setTimeout(connect, timeout)
    if (reconnectAttempts >= 5) {
      set({ error: 'Connection lost. Reconnecting…' })
    }
  }

  function connect() {
    if (ws?.readyState === WebSocket.OPEN || ws?.readyState === WebSocket.CONNECTING) {
      return
    }
    if (reconnectTimer !== null) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
    bindResumeListeners()

    set({ isConnecting: true })

    try {
      const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
      const host = window.location.host
      const url = WS_URL.startsWith('/') ? `${protocol}//${host}${WS_URL}` : WS_URL

      ws = new WebSocket(url)

      ws.onopen = () => {
        authenticated = false
        // Stay not-connected until the server confirms auth so the UI does not report
        // a usable session before subscriptions can be established.
        set({ error: null, isConnected: false, isConnecting: true })
        reconnectAttempts = 0
        lastInboundAt = Date.now()
        clearPongTimeout()

        if (hasConnectedOnce) {
          // Broadcasts are not replayed, so refetch to recover events missed while down.
          void queryClient.invalidateQueries()
        }
        hasConnectedOnce = true

        const token = useAuthStore.getState().accessToken
        lastAuthToken = token
        reauthenticatingInPlace = false
        if (token) {
          const requestId = ++messageIdCounter
          ws?.send(
            JSON.stringify({
              id: requestId,
              jsonrpc: '2.0',
              method: 'auth',
              params: { token },
            }),
          )
        }
        startHeartbeat()

        // Subscriptions and queued messages are flushed from the auth confirmation, not
        // here: frames sent before the session is authenticated are rejected and lost.
        resyncActiveExecution()
      }

      ws.onmessage = (event) => {
        lastInboundAt = Date.now()
        clearPongTimeout()
        try {
          const response = JSON.parse(event.data) as JsonRpcResponse
          // The auth handshake gates every other send, so it must not wait behind the
          // inbound batching window; handle it immediately.
          if (response.result?.type === 'auth') {
            dispatchResponse(response)
          } else {
            bufferInbound(response)
          }
        } catch (error) {
          console.error('Failed to parse WebSocket message:', error)
        }
      }

      ws.onerror = () => {
        set({ error: 'Failed to connect to server' })
      }

      ws.onclose = (event?: CloseEvent) => {
        cleanup()
        set({ isConnected: false, isConnecting: false })

        useChatStore.getState().handleDisconnect()

        const isAuthTimeout = event?.code === 1008
        const isUnauthenticated = !useAuthStore.getState().isAuthenticated

        if (isAuthTimeout || isUnauthenticated) {
          resetAuthAndStop(event?.reason || (isAuthTimeout ? 'Authentication timeout' : undefined))
          return
        }

        scheduleReconnect()
      }
    } catch (error) {
      set({ error: 'Failed to initialize connection', isConnecting: false })
      console.error('WebSocket connection error:', error)
      scheduleReconnect()
    }
  }

  function disconnect() {
    cleanup()
    reconnectAttempts = 0
    subscriptionRetries = 0
    hasConnectedOnce = false
    messageQueue.length = 0
    set({ error: null, isConnected: false, isConnecting: false })
  }

  function send<M extends keyof ClientRpcMethods>(method: M, params: ClientRpcMethods[M]): void {
    if (!ws || ws.readyState !== WebSocket.OPEN || !authenticated) {
      // Subscriptions are managed declaratively: recording the intent in store state is
      // enough, because resubscribe() re-issues them once the session is confirmed.
      if (SUBSCRIPTION_METHODS.has(method)) {
        return
      }
      messageQueue.push({ method, params: params as Record<string, unknown> })
      return
    }

    const requestId = ++messageIdCounter
    const request = {
      id: requestId,
      jsonrpc: '2.0',
      method,
      params,
    }

    try {
      ws.send(JSON.stringify(request))
    } catch (error) {
      console.error('Failed to send request:', error)
    }
  }

  function subscribe(teamId: string) {
    if (subscribedTeamId === teamId) {
      return
    }
    subscribedTeamId = teamId
    set({ subscribedTeamId })
    sendSubscription(teamId, 'subscribe')
  }

  function unsubscribe(teamId: string) {
    if (subscribedTeamId !== teamId) {
      return
    }
    subscribedTeamId = null
    set({ subscribedTeamId })
    sendSubscription(teamId, 'unsubscribe')
  }

  if (typeof useAuthStore.subscribe === 'function') {
    useAuthStore.subscribe(() => {
      syncTeamSubscription()
      const currentToken = useAuthStore.getState().accessToken
      if (currentToken !== lastAuthToken) {
        lastAuthToken = currentToken
        if (currentToken) {
          reauthenticate(currentToken)
        }
      }
    })
  }

  return {
    connect,
    disconnect,
    error: null,
    isConnected: false,
    isConnecting: false,
    resetAuthAndStop,
    send,
    subscribe,
    subscribedTeamId: null,
    unsubscribe,
  }
})

export function handleChatUsageChangedResult(result: ChatUsageChangedResult): void {
  if (result.teamId !== useAuthStore.getState().currentTeamId) return
  void queryClient.invalidateQueries({ queryKey: ['chat-usage', result.teamId, result.chatId] })
}

export function handleExecutionDiffChangedResult(result: ExecutionDiffChangedResult): void {
  if (result.teamId !== useAuthStore.getState().currentTeamId) return
  void queryClient.invalidateQueries({
    queryKey: DIFF_QUERY_KEYS.execution(result.chatId, result.executionId),
  })
  void queryClient.invalidateQueries({
    queryKey: teamEntityQueryKey('CHATS', result.teamId) ?? ['chats', result.teamId],
  })
}

export function handleExecutionStatusChangedResult(result: ExecutionStatusChangedResult): void {
  if (result.teamId !== useAuthStore.getState().currentTeamId) return
  void queryClient.invalidateQueries({ queryKey: [CHAT_EXECUTIONS_QUERY_KEY, result.chatId] })
  void queryClient.invalidateQueries({
    queryKey: teamEntityQueryKey('CHATS', result.teamId) ?? ['chats', result.teamId],
  })
}

export function handleIngestionResult(result: IngestionResult): void {
  const teamId = useAuthStore.getState().currentTeamId
  const repoId = result.event.repositoryId
  if (!teamId || !repoId) return
  void queryClient.invalidateQueries({ queryKey: ['batch-history', teamId, repoId] })
  void queryClient.invalidateQueries({
    queryKey: ['batch-stats', teamId, repoId, result.event.batchId],
  })
  for (const wikiKey of ['wiki-page', 'wiki-children', 'wiki-pages', 'wiki-tree'] as const) {
    void queryClient.invalidateQueries({ queryKey: [wikiKey, teamId, repoId] })
  }
}

export function handleTeamEntityChangedResult(result: TeamEntityChangedResult): void {
  if (result.teamId !== useAuthStore.getState().currentTeamId) return
  const queryKey = teamEntityQueryKey(result.entity, result.teamId)
  if (queryKey) {
    void queryClient.invalidateQueries({ queryKey })
  }
  if (result.entity === 'ENVIRONMENTS') {
    // Executions embed their environment status, so refresh the open chat's on env changes.
    const currentChatId = useChatStore.getState().currentChatId
    if (currentChatId) {
      void queryClient.invalidateQueries({ queryKey: [CHAT_EXECUTIONS_QUERY_KEY, currentChatId] })
    }
  }
  if (result.entity === 'USAGE' || result.entity === 'SANDBOX_EXECUTIONS') {
    void queryClient.invalidateQueries({ queryKey: ['team-usage-summary', result.teamId] })
    void queryClient.invalidateQueries({ queryKey: ['team-usage-logs', result.teamId] })
  }
}

let lastTeamId: null | string = null

function syncTeamSubscription() {
  const currentTeamId = useAuthStore.getState().currentTeamId
  if (currentTeamId !== lastTeamId) {
    if (lastTeamId) {
      useWebSocketStore.getState().unsubscribe(lastTeamId)
    }
    lastTeamId = currentTeamId
    if (lastTeamId) {
      useWebSocketStore.getState().subscribe(lastTeamId)
    }
  }
}

syncTeamSubscription()
