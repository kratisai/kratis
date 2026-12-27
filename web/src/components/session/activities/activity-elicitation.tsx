import { HelpCircle, MessageSquareReply } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'

import type {
  ElicitationActivity,
  HitlQuestion,
  HitlQuestionOption,
  HitlReplyTarget,
} from '@/types/execution-activity-types'

import { HitlFeedbackField } from '@/components/session/activities/hitl-feedback-field'
import { AutoExpandingTextarea } from '@/components/ui/auto-expanding-textarea'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Checkbox } from '@/components/ui/checkbox'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import { useDraft } from '@/hooks/use-draft'
import { queryClient } from '@/lib/query-client'
import { cn } from '@/lib/utils'
import { useActivityStore } from '@/store/activity-store'
import { draftKeys, useDraftStore } from '@/store/draft-store'

interface ActivityElicitationProps {
  activity: ElicitationActivity
  executionId: string
}

interface ConsultationMessage {
  assessment?: string
  headline: string
}

interface QuestionAnswerState {
  kind: HitlQuestionOption['kind']
  label: string
  optionId: string
  text?: string
}

interface SchemaOption {
  const?: string
  description?: string
  title?: string
}

interface SchemaProperty {
  anyOf?: SchemaOption[]
  description?: string
  enum?: string[]
  items?: { anyOf?: SchemaOption[]; oneOf?: SchemaOption[]; type?: string }
  oneOf?: SchemaOption[]
  title?: string
  type?: string
}

export function ActivityElicitation({ activity, executionId }: ActivityElicitationProps) {
  const resolveHitl = useActivityStore((s) => s.resolveHitl)
  const questions = activity.questions ?? []
  const hasStructuredQuestions = questions.length > 0
  const actionId = activity.actionId ?? ''

  const [answers, setAnswers] = useState<Partial<Record<string, QuestionAnswerState>>>(() =>
    initialAnswersFor(questions),
  )
  const [values, setValues] = useState<Record<string, boolean | string | string[]>>(() => {
    const initial: Record<string, boolean> = {}
    const formProps = (activity.form ?? {}) as { properties?: Record<string, SchemaProperty> }
    for (const [key, prop] of Object.entries(formProps.properties ?? {})) {
      if (prop.type === 'boolean') initial[key] = false
    }
    return initial
  })
  const showFeedback = !hasCustomEscapeHatch(questions)
  const feedbackKey = draftKeys.hitlFeedback(executionId, elicitationFeedbackIdentity(activity))
  const [feedback, setFeedback] = useDraft(feedbackKey)
  const previousFeedbackKeyRef = useRef(feedbackKey)
  useEffect(() => {
    const previousKey = previousFeedbackKeyRef.current
    if (previousKey === feedbackKey) return
    previousFeedbackKeyRef.current = feedbackKey
    const store = useDraftStore.getState()
    const previousValue = store.drafts[previousKey]
    if (previousValue && !store.drafts[feedbackKey]) {
      store.setDraft(feedbackKey, previousValue)
    }
    store.setDraft(previousKey, '')
  }, [feedbackKey])
  const [isSubmitting, setIsSubmitting] = useState(false)
  const [step, setStep] = useState(0)

  const schema = (activity.form ?? {}) as {
    properties?: Record<string, SchemaProperty>
    required?: string[]
  }
  const properties = schema.properties ?? {}
  const entries = Object.entries(properties)
  const required = schema.required ?? []

  const totalItems = hasStructuredQuestions ? questions.length : entries.length
  const currentQuestion = hasStructuredQuestions ? questions[step] : undefined
  const currentEntry = !hasStructuredQuestions ? entries[step] : undefined
  const isLast = step >= totalItems - 1

  const missingRequired = hasStructuredQuestions
    ? questions.some((question) => {
        const answer = answers[question.id]
        const propType = (properties[question.id] as SchemaProperty | undefined)?.type
        if (answer?.kind === 'custom' && numericInputError(answer.text ?? '', propType)) {
          return true
        }
        if (question.required === false) return false
        if (!answer) return true
        if (answer.kind === 'custom') {
          return (answer.text ?? '').trim() === ''
        }
        if (answer.kind === 'reply') {
          const opt = question.options.find((item) => item.id === answer.optionId)
          const replyText = answer.text ?? opt?.reply?.body ?? ''
          return replyText.trim() === ''
        }
        return false
      })
    : required.some((key) => {
        const val = values[key]
        if (Array.isArray(val)) return val.length === 0
        if ((properties[key] as SchemaProperty | undefined)?.type === 'boolean') return false
        return !(key in values) || val === ''
      })

  const totalLabel = totalItems > 1 ? `Question ${step + 1} of ${totalItems}` : null
  const consultation = parseConsultationMessage(activity.message)

  const submit = async (response: 'answered' | 'cancelled' | 'declined') => {
    setIsSubmitting(true)
    try {
      const content =
        response === 'answered' ? (hasStructuredQuestions ? { answers } : values) : undefined
      await resolveHitl(executionId, actionId, response, undefined, content, undefined, feedback)
      setFeedback('')
    } catch {
      toast.error('This request has expired or was resolved elsewhere.')
      void queryClient.invalidateQueries()
    } finally {
      setIsSubmitting(false)
    }
  }

  return (
    <Card className="min-w-0 gap-0 rounded-lg border-blue-500/40 bg-blue-50/60 p-3 shadow-none sm:p-3.5 dark:bg-blue-950/20">
      <CardHeader className="p-0">
        <CardTitle className="text-xs font-semibold tracking-wide text-blue-800 uppercase dark:text-blue-200">
          Agent Question
        </CardTitle>
      </CardHeader>
      <CardContent className="min-w-0 space-y-2 p-0 pt-1.5">
        <div className="flex min-w-0 items-start gap-2 text-sm">
          <HelpCircle className="mt-0.5 h-4 w-4 shrink-0" />
          <div className="min-w-0 flex-1 space-y-0.5">
            {consultation.headline && (
              <p className="min-w-0 font-medium break-words whitespace-pre-wrap">
                {consultation.headline}
              </p>
            )}
            {consultation.assessment && (
              <p className="text-muted-foreground text-xs break-words whitespace-pre-wrap">
                {consultation.assessment}
              </p>
            )}
          </div>
        </div>

        {totalLabel && (
          <div aria-live="polite" className="text-muted-foreground text-xs font-medium">
            {totalLabel}
          </div>
        )}

        {currentQuestion && (
          <StructuredQuestionField
            answer={answers[currentQuestion.id]}
            disabled={isSubmitting}
            onChange={(next) => setAnswers((prev) => ({ ...prev, [currentQuestion.id]: next }))}
            propType={(properties[currentQuestion.id] as SchemaProperty | undefined)?.type}
            question={currentQuestion}
          />
        )}

        {currentEntry && (
          <SchemaField
            key={currentEntry[0]}
            onChange={(value) => setValues((prev) => ({ ...prev, [currentEntry[0]]: value }))}
            property={currentEntry[1]}
            value={values[currentEntry[0]]}
          />
        )}

        {showFeedback && (
          <HitlFeedbackField
            disabled={isSubmitting}
            id={`${actionId}-feedback`}
            onChange={setFeedback}
            placeholder="Guidance sent with your response, e.g. staging is offline, try preview"
            value={feedback}
          />
        )}

        <div className="flex flex-wrap gap-2">
          {step > 0 && (
            <Button
              disabled={isSubmitting}
              onClick={() => setStep((prev) => Math.max(0, prev - 1))}
              size="sm"
              variant="outline"
            >
              Back
            </Button>
          )}
          {!isLast && (
            <Button
              disabled={isSubmitting}
              onClick={() => setStep((prev) => Math.min(totalItems - 1, prev + 1))}
              size="sm"
              variant="outline"
            >
              Next
            </Button>
          )}
          {isLast && (
            <Button
              disabled={isSubmitting || missingRequired}
              onClick={() => {
                void submit('answered')
              }}
              size="sm"
              variant="default"
            >
              {totalItems > 1 ? 'Submit all' : 'Submit'}
            </Button>
          )}
          <Button
            disabled={isSubmitting}
            onClick={() => {
              void submit('declined')
            }}
            size="sm"
            variant="outline"
          >
            Decline
          </Button>
          <Button
            disabled={isSubmitting}
            onClick={() => {
              void submit('cancelled')
            }}
            size="sm"
            variant="outline"
          >
            Cancel
          </Button>
        </div>
      </CardContent>
    </Card>
  )
}

function formatReplyTargetLabel(reply?: HitlReplyTarget): string {
  if (!reply) return 'PR reply'
  const pr = reply.prNumber ? `PR #${reply.prNumber}` : 'PR'
  if (reply.generalComment) return `${pr} · general comment`
  if (reply.threadId) return `${pr} · thread ${reply.threadId}`
  if (reply.commentId) return `${pr} · comment ${reply.commentId}`
  return `${pr} reply`
}

const feedbackPrefix = /^PR feedback:\s*/i
const agentAssessmentMarker = /(?:^|\n\s*\n)\s*Agent assessment:\s*/i

function elicitationFeedbackIdentity(activity: ElicitationActivity): string {
  const actionId = activity.actionId?.trim()
  if (actionId) return actionId
  // Replay recreates client activity ids, while server timestamps and messages survive.
  return `fallback:${activity.startedAt}:${activity.message}`
}

/** Every structured question carries a custom free-text option, so the standalone
 * 'Message to agent' field duplicates it and stays hidden unless a question lacks one. */
function hasCustomEscapeHatch(questions: HitlQuestion[]): boolean {
  return (
    questions.length > 0 &&
    questions.every((question) => question.options.some((option) => option.kind === 'custom'))
  )
}

function initialAnswersFor(questions: HitlQuestion[]): Record<string, QuestionAnswerState> {
  const initial: Record<string, QuestionAnswerState> = {}
  for (const question of questions) {
    if (question.options.length === 1 && question.options[0].kind === 'custom') {
      const only = question.options[0]
      initial[question.id] = {
        kind: 'custom',
        label: only.label,
        optionId: only.id,
        text: '',
      }
    }
  }
  return initial
}

function isBoilerplateOptionDescription(description: string | undefined): boolean {
  if (!description) return false
  return description.trim().toLowerCase().startsWith('posts the drafted reply')
}

function isValidNumericInput(raw: string, propType: string): boolean {
  const num = Number(raw)
  if (!Number.isFinite(num)) return false
  return propType === 'integer' ? Number.isInteger(num) : true
}

function numericInputError(raw: string, propType: string | undefined): null | string {
  const trimmed = raw.trim()
  if (!propType || (propType !== 'integer' && propType !== 'number')) return null
  if (trimmed === '') return null
  if (isValidNumericInput(trimmed, propType)) return null
  return propType === 'integer' ? 'Enter a whole number' : 'Enter a valid number'
}

function optionLabel(option: SchemaOption): string {
  return option.title ?? option.const ?? ''
}

function parseConsultationMessage(message: string): ConsultationMessage {
  let text = message.trim()
  if (!text) return { headline: '' }
  const hadFeedbackPrefix = feedbackPrefix.test(text)
  if (hadFeedbackPrefix) text = text.replace(feedbackPrefix, '')

  if (hadFeedbackPrefix || agentAssessmentMarker.test(text)) {
    const marker = agentAssessmentMarker.exec(text)
    if (marker) {
      const headline = text.slice(0, marker.index).trim()
      const assessment = text.slice(marker.index + marker[0].length).trim()
      return { assessment: assessment || undefined, headline }
    }
    return { headline: text }
  }

  const paragraphBreak = text.indexOf('\n\n')
  if (paragraphBreak === -1) return { headline: text }
  return {
    assessment: text.slice(paragraphBreak + 2).trim() || undefined,
    headline: text.slice(0, paragraphBreak).trim(),
  }
}

function propertyOptions(property: SchemaProperty): SchemaOption[] {
  return property.oneOf ?? property.anyOf ?? []
}

function SchemaField({
  onChange,
  property,
  value,
}: {
  onChange: (value: boolean | string | string[]) => void
  property: SchemaProperty
  value: boolean | string | string[] | undefined
}) {
  const label = property.title ?? property.description
  const description = property.title ? property.description : undefined
  const options = propertyOptions(property)
  const arrayOptions = property.type === 'array' ? propertyOptions(property.items ?? {}) : []

  if (property.type === 'boolean') {
    return (
      <div className="space-y-1">
        <div className="flex items-center gap-2">
          <Checkbox
            checked={value === true}
            onCheckedChange={(checked) => onChange(checked === true)}
          />
          {label && <Label className="text-sm font-normal">{label}</Label>}
        </div>
        {description && <p className="text-muted-foreground text-xs">{description}</p>}
      </div>
    )
  }

  if (options.length > 0) {
    return (
      <div className="space-y-1">
        {label && <Label className="text-sm font-normal">{label}</Label>}
        {description && <p className="text-muted-foreground text-xs">{description}</p>}
        <Select
          onValueChange={(next) => onChange(next)}
          value={typeof value === 'string' ? value : undefined}
        >
          <SelectTrigger className="w-full">
            <SelectValue placeholder="Select an option" />
          </SelectTrigger>
          <SelectContent>
            {options.map((option) => (
              <SelectItem key={optionLabel(option)} value={option.const ?? optionLabel(option)}>
                {optionLabel(option)}
              </SelectItem>
            ))}
          </SelectContent>
        </Select>
      </div>
    )
  }

  if (arrayOptions.length > 0) {
    const selected = Array.isArray(value) ? value : []
    return (
      <div className="space-y-1">
        {label && <Label className="text-sm font-normal">{label}</Label>}
        {description && <p className="text-muted-foreground text-xs">{description}</p>}
        <div className="space-y-1">
          {arrayOptions.map((option) => {
            const optionValue = option.const ?? optionLabel(option)
            const checked = selected.includes(optionValue)
            return (
              <div className="flex items-center gap-2" key={optionValue}>
                <Checkbox
                  checked={checked}
                  onCheckedChange={(isChecked) => {
                    const next = isChecked
                      ? [...selected, optionValue]
                      : selected.filter((item) => item !== optionValue)
                    onChange(next)
                  }}
                />
                <Label className="text-sm font-normal">{optionLabel(option)}</Label>
              </div>
            )
          })}
        </div>
      </div>
    )
  }

  return (
    <div className="space-y-1">
      {label && (
        <Label className="text-sm font-normal" htmlFor={`schema-field-${label}`}>
          {label}
        </Label>
      )}
      {description && <p className="text-muted-foreground text-xs">{description}</p>}
      <Input
        id={label ? `schema-field-${label}` : undefined}
        onChange={(event) => onChange(event.target.value)}
        type={property.type === 'number' || property.type === 'integer' ? 'number' : 'text'}
        value={typeof value === 'string' ? value : ''}
      />
    </div>
  )
}

function StructuredQuestionField({
  answer,
  disabled,
  onChange,
  propType,
  question,
}: {
  answer: QuestionAnswerState | undefined
  disabled: boolean
  onChange: (next: QuestionAnswerState) => void
  propType?: string
  question: HitlQuestion
}) {
  const [draftTextByOption, setDraftTextByOption] = useState<Partial<Record<string, string>>>({})
  const draftKey = (optionId: string) => `${question.id}:${optionId}`
  const numericError =
    answer?.kind === 'custom' ? numericInputError(answer.text ?? '', propType) : null
  const isSingleCustomOnly = question.options.length === 1 && question.options[0].kind === 'custom'

  if (isSingleCustomOnly) {
    const only = question.options[0]
    const inputId = `question-input-${question.id}`
    return (
      <div className="space-y-1.5">
        <Label className="text-sm font-medium" htmlFor={inputId}>
          {question.title}
        </Label>
        {question.description && (
          <p className="text-muted-foreground text-xs break-words">{question.description}</p>
        )}
        <AutoExpandingTextarea
          aria-invalid={numericError !== null || undefined}
          disabled={disabled}
          id={inputId}
          onChange={(event) =>
            onChange({
              kind: 'custom',
              label: only.label,
              optionId: only.id,
              text: event.target.value,
            })
          }
          placeholder={only.label}
          value={answer?.text ?? ''}
        />
        {numericError && <p className="text-destructive text-xs">{numericError}</p>}
      </div>
    )
  }

  const groupName = `question-radio-${question.id}`

  return (
    <div className="space-y-2">
      <div className="space-y-0.5">
        <div className="text-sm font-medium">{question.title}</div>
        {question.description && (
          <p className="text-muted-foreground text-xs break-words">{question.description}</p>
        )}
      </div>

      <div aria-label={question.title} className="space-y-1.5" role="radiogroup">
        {question.options.map((option) => {
          const checked = answer?.optionId === option.id
          const radioId = `${groupName}-${option.id}`
          return (
            <div
              className={cn(
                'rounded-md border px-2 py-1.5 transition-colors',
                checked
                  ? 'border-blue-500/60 bg-blue-50/70 dark:bg-blue-950/30'
                  : 'border-border/50 bg-background/40',
              )}
              key={option.id}
            >
              <label className="flex cursor-pointer items-start gap-2 text-sm" htmlFor={radioId}>
                <input
                  checked={checked}
                  className="mt-0.5 h-3.5 w-3.5 shrink-0 accent-blue-600"
                  disabled={disabled}
                  id={radioId}
                  name={groupName}
                  onChange={() =>
                    onChange({
                      kind: option.kind,
                      label: option.label,
                      optionId: option.id,
                      text:
                        option.kind === 'custom'
                          ? (draftTextByOption[draftKey(option.id)] ?? '')
                          : option.kind === 'reply'
                            ? (draftTextByOption[draftKey(option.id)] ?? option.reply?.body ?? '')
                            : undefined,
                    })
                  }
                  type="radio"
                />
                <span className="min-w-0 flex-1 space-y-0.5">
                  <span className="flex flex-wrap items-center gap-1.5 font-medium">
                    <span>{option.label}</span>
                    {option.kind === 'reply' && (
                      <Badge className="gap-1 text-[10px]" variant="secondary">
                        <MessageSquareReply className="h-3 w-3" />
                        {formatReplyTargetLabel(option.reply)}
                      </Badge>
                    )}
                  </span>
                  {option.description && !isBoilerplateOptionDescription(option.description) && (
                    <span className="text-muted-foreground block text-xs break-words">
                      {option.description}
                    </span>
                  )}
                  {option.kind === 'reply' && option.reply?.body && !checked && (
                    <span className="text-muted-foreground border-border/50 block border-l pl-2 text-xs break-words whitespace-pre-wrap">
                      {option.reply.body}
                    </span>
                  )}
                </span>
              </label>

              {checked && option.kind === 'custom' && (
                <div className="border-border/50 mt-1.5 border-t pt-1.5">
                  <AutoExpandingTextarea
                    aria-invalid={numericError !== null || undefined}
                    aria-label={`${question.title} custom answer`}
                    className="border-0 bg-transparent px-0 py-1 shadow-none focus-visible:ring-0"
                    disabled={disabled}
                    onChange={(event) => {
                      const text = event.target.value
                      setDraftTextByOption((prev) => ({ ...prev, [draftKey(option.id)]: text }))
                      onChange({
                        kind: 'custom',
                        label: option.label,
                        optionId: option.id,
                        text,
                      })
                    }}
                    placeholder="Type your response"
                    value={answer.text ?? ''}
                  />
                  {numericError && <p className="text-destructive text-xs">{numericError}</p>}
                </div>
              )}

              {checked && option.kind === 'reply' && (
                <div className="border-border/50 mt-1.5 space-y-1 border-t pt-1.5">
                  <Label className="sr-only" htmlFor={`${radioId}-reply-body`}>
                    PR reply text
                  </Label>
                  <AutoExpandingTextarea
                    aria-label="PR reply text"
                    className="border-0 bg-transparent px-0 py-1 text-xs shadow-none focus-visible:ring-0 md:text-xs"
                    disabled={disabled}
                    id={`${radioId}-reply-body`}
                    onChange={(event) => {
                      const text = event.target.value
                      setDraftTextByOption((prev) => ({ ...prev, [draftKey(option.id)]: text }))
                      onChange({
                        kind: 'reply',
                        label: option.label,
                        optionId: option.id,
                        text,
                      })
                    }}
                    value={answer.text ?? option.reply?.body ?? ''}
                  />
                </div>
              )}
            </div>
          )
        })}
      </div>
    </div>
  )
}
