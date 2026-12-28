import { z } from 'zod'

import { ACTIVITY_KINDS } from '@/types/activity-kind'
import { WIRE_ACTIVITY_TYPES } from '@/types/activity-type'

const uuid = z.string().uuid()

const activityKind = z.enum(ACTIVITY_KINDS)

const approvalOptionKind = z.enum(['allow_always', 'allow_once', 'reject_always', 'reject_once'])

const permissionOption = z
  .object({ kind: approvalOptionKind, name: z.string(), optionId: z.string() })
  .strict()

const commandSegment = z
  .object({
    preApproved: z.boolean().optional(),
    ruleType: z.enum(['EXACT', 'PREFIX_WILD', 'TOOL_KIND']).optional(),
    suggestedRoot: z.string(),
    text: z.string(),
  })
  .strict()

const permissionDiffSchema = z
  .object({
    newText: z.string().optional(),
    oldText: z.string().optional(),
    path: z.string().optional(),
  })
  .passthrough()
  .optional()

const hitlKind = z.enum(['approval', 'question'])
const hitlResponse = z.enum(['approved', 'answered', 'declined', 'cancelled'])
const hitlState = z.enum(['awaiting_human', 'resolved'])

const hitlResolver = z
  .object({
    displayName: z.string().optional(),
    kind: z.enum(['user', 'rule', 'policy', 'timeout', 'system']),
    userId: uuid.optional(),
  })
  .strict()
  .optional()

const planEntryPriority = z.enum(['high', 'medium', 'low'])
const planEntryStatus = z.enum(['pending', 'in_progress', 'completed'])

const planEntrySchema = z
  .object({
    content: z.string(),
    priority: planEntryPriority,
    status: planEntryStatus,
  })
  .passthrough()

const hitlReplyTargetSchema = z
  .object({
    body: z.string().optional(),
    commentId: z.string().optional(),
    generalComment: z.boolean().optional(),
    prNumber: z.number().int().optional(),
    threadId: z.string().optional(),
  })
  .strict()

const hitlQuestionOptionSchema = z
  .object({
    description: z.string().optional(),
    id: z.string(),
    kind: z.enum(['decision', 'reply', 'custom']),
    label: z.string(),
    reply: hitlReplyTargetSchema.optional(),
  })
  .strict()

const hitlQuestionSchema = z
  .object({
    description: z.string().optional(),
    id: z.string(),
    options: z.array(hitlQuestionOptionSchema),
    required: z.boolean().optional(),
    title: z.string(),
  })
  .strict()

const hitlSkillWriteSchema = z
  .object({
    description: z.string().optional(),
    name: z.string(),
    path: z.string(),
    sha256: z.string().regex(/^[0-9a-f]{64}$/),
    sizeBytes: z.number().int().min(1),
  })
  .optional()

const hitlSchema = z
  .object({
    commandSegments: z.array(commandSegment).optional(),
    content: z.record(z.string(), z.unknown()).optional(),
    diff: permissionDiffSchema,
    form: z.record(z.string(), z.unknown()).optional(),
    kind: hitlKind,
    message: z.string(),
    optionId: z.string().optional(),
    options: z.array(permissionOption).optional(),
    parseWarning: z.string().optional(),
    questions: z.array(hitlQuestionSchema).optional(),
    resolvedBy: hitlResolver,
    response: hitlResponse.optional(),
    skillWrite: hitlSkillWriteSchema,
    state: hitlState.optional(),
    title: z.string().optional(),
    toolKind: z.string().optional(),
  })
  .passthrough()
  .optional()

const attachmentKind = z.enum(['image', 'markdown'])

const activityAttachmentSchema = z
  .object({
    contentType: z.string().optional(),
    id: z.string().optional(),
    kind: attachmentKind,
    title: z.string().optional(),
    viewUrl: z.string().optional(),
  })
  .strict()

const activityDetailSchema = z
  .object({
    attachment: activityAttachmentSchema.optional(),
    baseBranch: z.string().optional(),
    commitSha: z.string().optional(),
    diff: z
      .object({
        newText: z.string().optional(),
        oldText: z.string().optional(),
        path: z.string().optional(),
      })
      .passthrough()
      .optional(),
    exitCode: z.number().int().optional(),
    headBranch: z.string().optional(),
    hitl: hitlSchema,
    isUpdate: z.boolean().optional(),
    kind: activityKind.optional(),
    locations: z
      .array(
        z.object({ line: z.number().int().optional(), path: z.string().optional() }).passthrough(),
      )
      .optional(),
    messageId: z.string().optional(),
    output: z.string().optional(),
    plan: z.array(planEntrySchema).optional(),
    previewActiveUntil: z.string().datetime().optional(),
    previewLabel: z.string().optional(),
    previewUrl: z.string().optional(),
    prNumber: z.number().int().optional(),
    providerType: z.string().optional(),
    prUrl: z.string().optional(),
    role: z.string().optional(),
    title: z.string().optional(),
    truncated: z.boolean().optional(),
  })
  .passthrough()

const telemetryEvents = [
  z.object({ text: z.string() }).strict(),
  z.object({ taskId: z.string(), thought: z.string(), toolName: z.string() }).strict(),
  z.object({ status: z.string(), taskId: z.string() }).strict(),
  z.object({ status: z.string(), taskId: z.string() }).strict(),
  z.object({ error: z.string(), taskId: z.string() }).strict(),
] as const

const canvasEvents = [
  z
    .object({
      canvasType: z.enum(['SPEC', 'DOCUMENT']),
      chatId: uuid,
      content: z.string(),
      documentId: z.string(),
      isNewRepo: z.boolean(),
      repoLabel: z.string().optional(),
      title: z.string(),
    })
    .strict(),
  z
    .object({
      canvasType: z.enum(['SPEC', 'DOCUMENT']),
      chatId: uuid,
      content: z.string(),
      documentId: z.string(),
      isNewRepo: z.boolean(),
      repoLabel: z.string().optional(),
      title: z.string(),
      version: z.number().int(),
    })
    .strict(),
  z.object({ chatId: uuid, documentId: z.string(), version: z.number().int() }).strict(),
  z.object({ chatId: uuid, documentId: z.string() }).strict(),
  z.object({ chatId: uuid, documentId: z.string(), errorMessage: z.string() }).strict(),
] as const

export const CLIENT_RESULTS = {
  auth: z
    .object({ status: z.enum(['authenticated']), type: z.literal('auth'), userId: z.string() })
    .strict(),
  canvas: z.object({ event: z.union(canvasEvents), type: z.literal('canvas') }).strict(),
  chat_error: z
    .object({
      chatId: uuid,
      code: z.number().int(),
      message: z.string(),
      messageId: z.string(),
      turnActive: z.boolean().optional(),
      type: z.literal('chat_error'),
    })
    .strict(),
  chat_subscription: z
    .object({ chatId: uuid, status: z.string(), type: z.literal('chat_subscription') })
    .strict(),
  chat_usage_changed: z
    .object({
      chatId: uuid,
      teamId: uuid,
      type: z.literal('chat_usage_changed'),
    })
    .strict(),
  complete: z
    .object({
      chatId: uuid.nullable().optional(),
      messageCount: z.number().int(),
      messageId: z.string().nullable().optional(),
      turnActive: z.boolean().optional(),
      type: z.literal('complete'),
    })
    .strict(),
  execution_acp_initialized: z
    .object({
      agentName: z.string(),
      agentVersion: z.string(),
      executionId: uuid,
      sessionId: z.string(),
      type: z.literal('execution_acp_initialized'),
    })
    .strict(),
  execution_activity: z
    .object({
      actionId: z.string().optional(),
      activityType: z.enum(WIRE_ACTIVITY_TYPES),
      createdAt: z.string(),
      description: z.string(),
      detail: activityDetailSchema.optional(),
      executionId: uuid,
      status: z.enum(['pending', 'in_progress', 'completed', 'failed']),
      type: z.literal('execution_activity'),
    })
    .strict(),
  execution_diff_changed: z
    .object({
      chatId: uuid,
      executionId: uuid,
      teamId: uuid,
      type: z.literal('execution_diff_changed'),
    })
    .strict(),
  execution_logs: z
    .object({
      environmentId: uuid,
      executionId: uuid,
      lines: z.array(z.string()),
      status: z.enum(['CONNECTED', 'PENDING_CONNECT', 'SLEEPING', 'TERMINATED']),
      type: z.literal('execution_logs'),
    })
    .strict(),
  execution_output: z
    .object({
      executionId: uuid,
      line: z.string(),
      stream: z.enum(['stdout', 'stderr', 'agent']),
      type: z.literal('execution_output'),
    })
    .strict(),
  execution_status_changed: z
    .object({
      chatId: uuid,
      executionId: uuid,
      teamId: uuid,
      type: z.literal('execution_status_changed'),
    })
    .strict(),
  execution_subscription: z
    .object({ executionId: uuid, status: z.string(), type: z.literal('execution_subscription') })
    .strict(),
  ingestion: z
    .object({
      event: z
        .object({
          batchId: uuid,
          commitHash: z.string().nullable().optional(),
          completedAt: z.string().nullable().optional(),
          repositoryId: uuid,
          status: z.enum(['QUEUED', 'PROCESSING', 'SUCCESS', 'FAILED']),
        })
        .strict(),
      type: z.literal('ingestion'),
    })
    .strict(),
  message: z
    .object({
      chatId: uuid,
      content: z.string(),
      messageId: z.string(),
      role: z.enum(['user', 'assistant', 'system', 'tool']),
      timestamp: z.string(),
      type: z.literal('message'),
    })
    .strict(),
  message_chunk: z
    .object({
      attempt: z.number().int().min(1),
      chatId: uuid,
      content: z.string(),
      messageId: z.string(),
      role: z.enum(['user', 'assistant', 'system', 'tool']),
      timestamp: z.string(),
      type: z.literal('message_chunk'),
    })
    .strict(),
  message_retract: z
    .object({
      attempt: z.number().int().min(1),
      chatId: uuid,
      messageId: z.string(),
      type: z.literal('message_retract'),
    })
    .strict(),
  ping: z.object({ status: z.enum(['pong']), type: z.literal('ping') }).strict(),
  planning_status: z
    .object({
      chatId: uuid,
      metadata: z.record(z.string(), z.unknown()).optional(),
      reason: z.string().optional(),
      status: z.string(),
      turnActive: z.boolean().optional(),
      type: z.literal('planning_status'),
    })
    .strict(),
  subscription: z
    .object({ channel: z.string(), message: z.string(), type: z.literal('subscription') })
    .strict(),
  team_entity_changed: z
    .object({
      entity: z.enum([
        'REPOSITORIES',
        'CREDENTIALS',
        'MODEL_PROVIDERS',
        'ENVIRONMENTS',
        'SANDBOX_EXECUTIONS',
        'CHATS',
        'PERMISSIONS',
        'USAGE',
        'TEAM_WIKI',
        'SKILLS',
      ]),
      teamId: uuid,
      type: z.literal('team_entity_changed'),
    })
    .strict(),
  telemetry: z
    .object({
      attempt: z.number().int().min(1),
      chatId: uuid,
      event: z.union(telemetryEvents),
      type: z.literal('telemetry'),
    })
    .strict(),
  user_entity_changed: z
    .object({
      entity: z.enum(['TEAMS', 'PROFILE']),
      type: z.literal('user_entity_changed'),
      userId: uuid,
    })
    .strict(),
} as const
