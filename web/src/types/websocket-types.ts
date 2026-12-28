// JSON-RPC 2.0 WebSocket message types for Kratis API

import type { ActivityKind } from './activity-kind'
import type { WireActivityType } from './activity-type'
import type { IngestionStatus } from './auth-types'
import type { CanvasEvent } from './canvas-types'
import type { HitlRuleType } from './hitl-rule-types'

export type { ActivityKind } from './activity-kind'
export type { WireActivityType } from './activity-type'

export const JsonRpcErrorCodes = {
  INVALID_TOKEN: -32001,
  NOT_AUTHENTICATED: -32000,
} as const

export const INVALID_TOKEN_CODE = JsonRpcErrorCodes.INVALID_TOKEN
export const NOT_AUTHENTICATED_CODE = JsonRpcErrorCodes.NOT_AUTHENTICATED

export interface ActivityAttachment {
  contentType?: string
  id: string
  kind: 'image' | 'markdown'
  title?: string
  viewUrl?: string
}

export interface ActivityDetail {
  attachment?: ActivityAttachment
  baseBranch?: string
  commitSha?: string
  diff?: ActivityDiff
  exitCode?: number
  headBranch?: string
  hitl?: ActivityHitl
  isUpdate?: boolean
  kind?: ActivityKind
  locations?: ActivityLocation[]
  messageId?: string
  output?: string
  plan?: PlanEntry[]
  previewActiveUntil?: string
  previewLabel?: string
  previewUrl?: string
  prNumber?: number
  providerType?: string
  prUrl?: string
  role?: string
  title?: string
  truncated?: boolean
}

export interface ActivityDiff {
  newText?: string
  oldText?: string
  path?: string
}

export interface ActivityHitl {
  commandSegments?: CommandSegment[]
  content?: Record<string, unknown>
  diff?: ActivityDiff
  form?: Record<string, unknown>
  kind: HitlKind
  message: string
  optionId?: string
  options?: PermissionOption[]
  parseWarning?: string
  questions?: HitlQuestion[]
  resolvedBy?: HitlResolver
  response?: HitlResponse
  state?: HitlState
  title?: string
  toolKind?: string
}

export interface ActivityLocation {
  line?: number
  path?: string
}

export type ApprovalOptionKind = 'allow_always' | 'allow_once' | 'reject_always' | 'reject_once'

export interface AuthParams {
  token: string
}

export interface AuthResult {
  status: 'authenticated'
  type: 'auth'
  userId: string
}

export interface CanvasResult {
  event: CanvasEvent
  type: 'canvas'
}

export interface ChatCancelParams {
  chatId: string
  teamId?: string
}

export interface ChatContinueParams {
  chatId: string
  modelName?: string
  providerId?: string
  teamId?: string
}

export interface ChatErrorResult {
  chatId: string
  code: number
  message: string
  messageId: string
  turnActive?: boolean
  type: 'chat_error'
}
export interface ChatSendParams {
  chatId: string
  message: string
  modelName: string
  providerId: string
  teamId: string
}

export interface ChatSubscribeParams {
  chatId: string
  teamId?: string
}

export interface ChatSubscriptionResult {
  chatId: string
  status: string
  type: 'chat_subscription'
}

export interface ChatUnsubscribeParams {
  chatId: string
}

export interface ChatUsageChangedResult {
  chatId: string
  teamId: string
  type: 'chat_usage_changed'
}

export interface ClientRpcMethods {
  auth: AuthParams
  'chat.cancel': ChatCancelParams
  'chat.continue': ChatContinueParams
  'chat.send': ChatSendParams
  'chat.subscribe': ChatSubscribeParams
  'chat.unsubscribe': ChatUnsubscribeParams
  'execution.get_logs': ExecutionGetLogsParams
  'execution.subscribe': ExecutionSubscribeParams
  'execution.unsubscribe': ExecutionUnsubscribeParams
  ping: Record<string, never> | void
  subscribe: SubscribeParams
  unsubscribe: SubscribeParams
}

export interface CommandSegment {
  preApproved?: boolean
  ruleType?: HitlRuleType
  suggestedRoot: string
  text: string
}

export interface CompleteResult {
  chatId?: string
  messageCount?: number
  messageId?: string
  turnActive?: boolean
  type: 'complete'
}

export type EnvironmentStatus = 'CONNECTED' | 'PENDING_CONNECT' | 'SLEEPING' | 'TERMINATED'

export interface ExecutionActivityResult {
  actionId?: string
  activityType: WireActivityType
  createdAt: string
  description: string
  detail?: ActivityDetail
  executionId: string
  status: WireActivityStatus
  type: 'execution_activity'
}

export interface ExecutionDiffChangedResult {
  chatId: string
  executionId: string
  teamId: string
  type: 'execution_diff_changed'
}

export interface ExecutionGetLogsParams {
  executionId: string
  tailLines?: number
}

export interface ExecutionLogsResult {
  environmentId: string
  executionId: string
  lines: string[]
  status: EnvironmentStatus
  type: 'execution_logs'
}

export interface ExecutionOutputResult {
  executionId: string
  line: string
  stream: WireOutputStream
  type: 'execution_output'
}

export interface ExecutionStatusChangedResult {
  chatId: string
  executionId: string
  teamId: string
  type: 'execution_status_changed'
}

export interface ExecutionSubscribeParams {
  executionId: string
}

export interface ExecutionSubscriptionResult {
  executionId: string
  status: string
  type: 'execution_subscription'
}

export interface ExecutionUnsubscribeParams {
  executionId: string
}

export type HitlKind = 'approval' | 'question'

export interface HitlQuestion {
  description?: string
  id: string
  options: HitlQuestionOption[]
  required?: boolean
  title: string
}

export interface HitlQuestionOption {
  description?: string
  id: string
  kind: QuestionOptionKind
  label: string
  reply?: HitlReplyTarget
}

export interface HitlReplyTarget {
  body?: string
  commentId?: string
  generalComment?: boolean
  prNumber?: number
  threadId?: string
}

export interface HitlResolver {
  displayName?: string
  kind: HitlResolverKind
  userId?: string
}

export type HitlResolverKind = 'policy' | 'rule' | 'system' | 'timeout' | 'user'

export type HitlResponse = 'answered' | 'approved' | 'cancelled' | 'declined'

export type HitlState = 'awaiting_human' | 'resolved'

export interface IngestionEventPayload {
  batchId: string
  commitHash: null | string
  completedAt: null | string
  repositoryId: string
  status: IngestionStatus
}

export interface IngestionResult {
  event: IngestionEventPayload
  type: 'ingestion'
}

export interface JsonRpcError {
  code: number
  data?: unknown
  message: string
}

export interface JsonRpcRequest {
  id: number | string
  jsonrpc: '2.0'
  method: string
  params?: Record<string, unknown>
}

export interface JsonRpcResponse<T extends JsonRpcResult = JsonRpcResult> {
  error?: JsonRpcError
  id: null | number
  jsonrpc: '2.0'
  result?: T
}

export type JsonRpcResult =
  | AuthResult
  | CanvasResult
  | ChatErrorResult
  | ChatSubscriptionResult
  | ChatUsageChangedResult
  | CompleteResult
  | ExecutionActivityResult
  | ExecutionDiffChangedResult
  | ExecutionLogsResult
  | ExecutionOutputResult
  | ExecutionStatusChangedResult
  | ExecutionSubscriptionResult
  | IngestionResult
  | MessageChunkResult
  | MessageResult
  | MessageRetractResult
  | PingResult
  | PlanningStatusResult
  | SubscriptionResult
  | TeamEntityChangedResult
  | TelemetryResult
  | UserEntityChangedResult

export interface MessageChunkResult {
  attempt: number
  chatId?: string
  content: string
  messageId: string
  role: 'assistant' | 'system' | 'user'
  timestamp: string
  type: 'message_chunk'
}

export interface MessageResult {
  chatId?: string
  content: string
  messageId: string
  role: 'assistant' | 'system' | 'user'
  timestamp: string
  type: 'message'
}

export interface MessageRetractResult {
  attempt: number
  chatId: string
  messageId: string
  type: 'message_retract'
}

export interface PermissionOption {
  kind: ApprovalOptionKind
  name: string
  optionId: string
}

export interface PingResult {
  status: 'pong'
  type: 'ping'
}

export interface PlanEntry {
  content: string
  priority: PlanEntryPriority
  status: PlanEntryStatus
}

export type PlanEntryPriority = 'high' | 'low' | 'medium'

export type PlanEntryStatus = 'completed' | 'in_progress' | 'pending'

export interface PlanningStatusResult {
  chatId: string
  metadata?: Record<string, unknown>
  reason?: string
  status: 'paused' | 'resumed' | 'running'
  turnActive?: boolean
  type: 'planning_status'
}

export type QuestionOptionKind = 'custom' | 'decision' | 'reply'

export interface SubscribeParams {
  teamId: string
}

export interface SubscriptionResult {
  channel: string
  message: string
  type: 'subscription'
}

export interface TeamEntityChangedResult {
  entity: TeamEntityType
  teamId: string
  type: 'team_entity_changed'
}

export type TeamEntityType =
  | 'CHATS'
  | 'CREDENTIALS'
  | 'ENVIRONMENTS'
  | 'MODEL_PROVIDERS'
  | 'PERMISSIONS'
  | 'REPOSITORIES'
  | 'SANDBOX_EXECUTIONS'
  | 'SKILLS'
  | 'TEAM_WIKI'
  | 'USAGE'

export type TelemetryEvent = ThoughtEvent | ToolCompleteEvent | ToolErrorEvent | ToolStartEvent

export interface TelemetryResult {
  attempt: number
  chatId: string
  event: TelemetryEvent
  type: 'telemetry'
}

export interface ThoughtEvent {
  text: string
}

export interface ToolCompleteEvent {
  status: string
  taskId: string
}

export interface ToolErrorEvent {
  error: string
  taskId: string
}

export interface ToolStartEvent {
  taskId: string
  thought: string
  toolName: string
}

export interface UserEntityChangedResult {
  entity: UserEntityType
  type: 'user_entity_changed'
  userId: string
}

export type UserEntityType = 'PROFILE' | 'TEAMS'

export type WireActivityStatus = 'completed' | 'failed' | 'in_progress' | 'pending'

export type WireOutputStream = 'agent' | 'stderr' | 'stdout'
