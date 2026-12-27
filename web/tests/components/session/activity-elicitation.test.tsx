import { useState } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import type { ElicitationActivity } from '@/types/execution-activity-types'

import { ActivityElicitation } from '@/components/session/activities/activity-elicitation'
import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { useActivityStore } from '@/store/activity-store'
import { useDraftStore } from '@/store/draft-store'

import { renderWithProviders, screen, waitFor } from '../../support/test-render'

const resolveHitl = vi.fn()

const activity: ElicitationActivity = {
  actionId: 'action-1',
  collapsed: false,
  executionId: 'exec-1',
  form: {
    properties: {
      first: { title: 'First question', type: 'string' },
      second: { title: 'Second question', type: 'string' },
    },
    required: ['first', 'second'],
    type: 'object',
  },
  id: 'activity-1',
  message: 'Answer these questions',
  startedAt: '2026-01-01T00:00:00Z',
  state: 'pending_approval',
  type: 'elicitation',
}

const structuredActivity: ElicitationActivity = {
  actionId: 'consult-1',
  collapsed: false,
  executionId: 'exec-1',
  id: 'activity-2',
  message: 'PR feedback consultation',
  questions: [
    {
      description: 'Reviewer asked why input is trusted.',
      id: 'q1',
      options: [
        {
          description: 'Add Objects.requireNonNull',
          id: 'guard',
          kind: 'decision',
          label: 'Add guard',
        },
        {
          id: 'reply',
          kind: 'reply',
          label: 'Post reply',
          reply: {
            body: 'Validated at controller boundary.',
            prNumber: 42,
            threadId: 't-1',
          },
        },
        {
          id: 'custom',
          kind: 'custom',
          label: 'Other (type your own answer)',
        },
      ],
      required: true,
      title: 'Null check in FooService',
    },
    {
      id: 'q2',
      options: [
        { id: 'rename', kind: 'decision', label: 'Rename helper' },
        { id: 'custom', kind: 'custom', label: 'Other (type your own answer)' },
      ],
      required: true,
      title: 'Helper naming',
    },
  ],
  startedAt: '2026-01-01T00:00:00Z',
  state: 'pending_approval',
  type: 'elicitation',
}

describe('ActivityElicitation multi-question form', () => {
  beforeEach(() => {
    resolveHitl.mockReset()
    resolveHitl.mockResolvedValue(undefined)
    useActivityStore.setState({ resolveHitl })
    useDraftStore.setState({ drafts: {} })
  })

  it('walks questions one by one and submits all answers at once', async () => {
    const { user } = renderWithProviders(
      <ActivityElicitation activity={activity} executionId="exec-1" />,
    )

    expect(screen.getByText('Question 1 of 2')).toBeInTheDocument()
    expect(screen.queryByLabelText('Second question')).not.toBeInTheDocument()

    await user.type(screen.getByLabelText('First question'), 'alpha')
    await user.click(screen.getByRole('button', { name: 'Next' }))

    expect(screen.getByText('Question 2 of 2')).toBeInTheDocument()
    expect(screen.queryByLabelText('First question')).not.toBeInTheDocument()

    await user.type(screen.getByLabelText('Second question'), 'beta')
    await user.click(screen.getByRole('button', { name: 'Submit all' }))

    await waitFor(() => {
      expect(resolveHitl).toHaveBeenCalledWith(
        'exec-1',
        'action-1',
        'answered',
        undefined,
        { first: 'alpha', second: 'beta' },
        undefined,
        '',
      )
    })
  })

  it('keeps submit disabled until required questions are answered', async () => {
    const { user } = renderWithProviders(
      <ActivityElicitation activity={activity} executionId="exec-1" />,
    )

    await user.click(screen.getByRole('button', { name: 'Next' }))
    const submit = screen.getByRole('button', { name: 'Submit all' })

    expect(submit).toBeDisabled()
    await user.type(screen.getByLabelText('Second question'), 'beta')
    expect(submit).toBeDisabled()
  })

  it('goes back to a previous question without losing answers', async () => {
    const { user } = renderWithProviders(
      <ActivityElicitation activity={activity} executionId="exec-1" />,
    )

    await user.type(screen.getByLabelText('First question'), 'alpha')
    await user.click(screen.getByRole('button', { name: 'Next' }))
    await user.click(screen.getByRole('button', { name: 'Back' }))

    expect(screen.getByLabelText('First question')).toHaveValue('alpha')
  })

  it('renders structured questions as radio options with PR reply preview and custom answer input', async () => {
    const { user } = renderWithProviders(
      <ActivityElicitation activity={structuredActivity} executionId="exec-1" />,
    )

    expect(screen.getByText('Question 1 of 2')).toBeInTheDocument()
    expect(screen.getByText('Reviewer asked why input is trusted.')).toBeInTheDocument()
    expect(screen.getByText('PR #42 · thread t-1')).toBeInTheDocument()
    expect(screen.getByText('Validated at controller boundary.')).toBeInTheDocument()

    await user.click(screen.getByRole('radio', { name: /Post reply/i }))
    await user.click(screen.getByRole('button', { name: 'Next' }))

    await user.click(screen.getByRole('radio', { name: /Other/i }))
    await user.type(screen.getByLabelText('Helper naming custom answer'), 'Use parseToken')

    await user.click(screen.getByRole('button', { name: 'Submit all' }))

    await waitFor(() => {
      expect(resolveHitl).toHaveBeenCalledWith(
        'exec-1',
        'consult-1',
        'answered',
        undefined,
        {
          answers: {
            q1: {
              kind: 'reply',
              label: 'Post reply',
              optionId: 'reply',
              text: 'Validated at controller boundary.',
            },
            q2: {
              kind: 'custom',
              label: 'Other (type your own answer)',
              optionId: 'custom',
              text: 'Use parseToken',
            },
          },
        },
        undefined,
        '',
      )
    })
  })

  it('hides the feedback field when every question offers a custom option', () => {
    renderWithProviders(<ActivityElicitation activity={structuredActivity} executionId="exec-1" />)

    expect(
      screen.queryByRole('button', { name: 'Message to agent' }),
    ).not.toBeInTheDocument()
  })

  it('keeps the feedback field when a question lacks a custom option and sends its text', async () => {
    const partiallyCustomActivity: ElicitationActivity = {
      ...structuredActivity,
      questions: [
        structuredActivity.questions![0],
        {
          id: 'q2',
          options: [{ id: 'rename', kind: 'decision', label: 'Rename helper' }],
          required: true,
          title: 'Helper naming',
        },
      ],
    }

    const { user } = renderWithProviders(
      <ActivityElicitation activity={partiallyCustomActivity} executionId="exec-1" />,
    )

    await user.click(screen.getByRole('button', { name: 'Message to agent' }))
    await user.type(screen.getByLabelText('Message to agent'), 'staging is offline')
    await user.click(screen.getByRole('button', { name: 'Decline' }))

    await waitFor(() => {
      expect(resolveHitl).toHaveBeenCalledWith(
        'exec-1',
        'consult-1',
        'declined',
        undefined,
        undefined,
        undefined,
        'staging is offline',
      )
    })
  })

  it('keeps the feedback field for the generic schema fallback without questions', () => {
    renderWithProviders(<ActivityElicitation activity={activity} executionId="exec-1" />)

    expect(screen.getByRole('button', { name: 'Message to agent' })).toBeInTheDocument()
  })

  it('rejects non-numeric custom input when schema property type is integer', async () => {
    const numericQuestionActivity: ElicitationActivity = {
      actionId: 'num-1',
      collapsed: false,
      executionId: 'exec-1',
      form: {
        properties: {
          retries: { title: 'Retry count', type: 'integer' },
        },
        required: ['retries'],
        type: 'object',
      },
      id: 'activity-num',
      message: 'Retry count',
      questions: [
        {
          id: 'retries',
          options: [{ id: 'custom', kind: 'custom', label: 'Type your answer' }],
          required: true,
          title: 'Retry count',
        },
      ],
      startedAt: '2026-01-01T00:00:00Z',
      state: 'pending_approval',
      type: 'elicitation',
    }

    const { user } = renderWithProviders(
      <ActivityElicitation activity={numericQuestionActivity} executionId="exec-1" />,
    )

    const input = screen.getByLabelText('Retry count')
    await user.type(input, 'abc')
    expect(screen.getByRole('button', { name: 'Submit' })).toBeDisabled()

    await user.clear(input)
    await user.type(input, '3')
    expect(screen.getByRole('button', { name: 'Submit' })).toBeEnabled()
  })

  it('renders resolved consultation answers and reply URL', async () => {
    const resolvedActivity: ElicitationActivity = {
      actionId: 'consult-done',
      collapsed: true,
      content: {
        answers: {
          q1: {
            kind: 'reply',
            optionId: 'reply-ok',
            replyPosted: true,
            replyUrl: 'https://github.com/acme/repo/pull/42#r1',
          },
        },
        feedback: 'Keep diffs focused',
      },
      executionId: 'exec-resolved',
      id: 'activity-resolved',
      message: 'PR feedback consultation',
      questions: [
        {
          id: 'q1',
          options: [
            {
              id: 'reply-ok',
              kind: 'reply',
              label: 'Post reply',
              reply: { body: 'Handled upstream', prNumber: 42, threadId: 't1' },
            },
          ],
          required: true,
          title: 'Null check comment',
        },
      ],
      response: 'answered',
      startedAt: '2026-01-01T00:00:00Z',
      state: 'completed',
      type: 'elicitation',
    }

    useActivityStore.setState({
      activitiesByExecution: { 'exec-resolved': [resolvedActivity] },
    })

    const { user } = renderWithProviders(<ExecutionActivityLog executionId="exec-resolved" />)

    await user.click(screen.getByText(/Question answered: PR feedback consultation/i))

    expect(screen.getByText('Null check comment')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /Reply posted/i })).toHaveAttribute(
      'href',
      'https://github.com/acme/repo/pull/42#r1',
    )
    expect(screen.getByText('Feedback: Keep diffs focused')).toBeInTheDocument()
  })

  it('parses legacy consultation prefixes into headline and assessment', () => {
    const legacyActivity: ElicitationActivity = {
      ...structuredActivity,
      message:
        'PR feedback: Reviewer asked for a null check.\n\nAgent assessment: Evidence shows it is valid.',
    }

    renderWithProviders(<ActivityElicitation activity={legacyActivity} executionId="exec-1" />)

    expect(screen.getByText('Reviewer asked for a null check.')).toBeInTheDocument()
    expect(screen.getByText('Evidence shows it is valid.')).toBeInTheDocument()
    expect(screen.queryByText(/PR feedback:/)).not.toBeInTheDocument()
    expect(screen.queryByText(/Agent assessment:/)).not.toBeInTheDocument()
  })

  it('splits a clean consultation message into headline and assessment', () => {
    const cleanActivity: ElicitationActivity = {
      ...structuredActivity,
      message: 'Reviewer asked for a null check.\n\nEvidence shows it is valid.',
    }

    renderWithProviders(<ActivityElicitation activity={cleanActivity} executionId="exec-1" />)

    expect(screen.getByText('Reviewer asked for a null check.')).toBeInTheDocument()
    expect(screen.getByText('Evidence shows it is valid.')).toBeInTheDocument()
  })

  it('hides boilerplate reply descriptions and keeps an accessible reply label', async () => {
    const boilerplateActivity: ElicitationActivity = {
      ...structuredActivity,
      questions: [
        {
          ...structuredActivity.questions![0],
          options: [
            {
              description: 'Posts the drafted reply to the review thread.',
              id: 'reply',
              kind: 'reply',
              label: 'Post reply',
              reply: {
                body: 'Validated at controller boundary.',
                prNumber: 42,
                threadId: 't-1',
              },
            },
          ],
        },
      ],
    }

    const { user } = renderWithProviders(
      <ActivityElicitation activity={boilerplateActivity} executionId="exec-1" />,
    )

    expect(
      screen.queryByText('Posts the drafted reply to the review thread.'),
    ).not.toBeInTheDocument()

    await user.click(screen.getByRole('radio', { name: /Post reply/i }))

    expect(screen.getByText('PR reply text', { selector: 'label' })).toHaveClass('sr-only')
    const replyBox = screen.getByLabelText('PR reply text')
    expect(replyBox).toHaveClass('min-h-[36px]')
    expect(replyBox).toHaveValue('Validated at controller boundary.')
  })

  it('accepts multi-line input in the custom answer field', async () => {
    const { user } = renderWithProviders(
      <ActivityElicitation activity={structuredActivity} executionId="exec-1" />,
    )

    await user.click(screen.getByRole('radio', { name: /Other/i }))
    const customAnswer = screen.getByLabelText('Null check in FooService custom answer')
    expect(customAnswer).toHaveClass('min-h-[36px]')

    await user.type(customAnswer, 'Line one{enter}Line two')

    expect(customAnswer).toHaveValue('Line one\nLine two')
  })

  it('keeps feedback drafts separate for elicitations without actionId', async () => {
    const first: ElicitationActivity = {
      ...activity,
      actionId: undefined,
      id: 'activity-missing-1',
      message: 'First request',
    }
    const second: ElicitationActivity = {
      ...activity,
      actionId: undefined,
      id: 'activity-missing-2',
      message: 'Second request',
    }
    const { user } = renderWithProviders(
      <>
        <ActivityElicitation activity={first} executionId="exec-1" />
        <ActivityElicitation activity={second} executionId="exec-1" />
      </>,
    )

    const toggles = screen.getAllByRole('button', { name: 'Message to agent' })
    await user.click(toggles[0])
    await user.click(toggles[1])
    const fields = screen.getAllByLabelText('Message to agent')
    await user.type(fields[0], 'First feedback')
    await user.type(fields[1], 'Second feedback')

    expect(fields[0]).toHaveValue('First feedback')
    expect(fields[1]).toHaveValue('Second feedback')
  })

  it.each(['', '   '] as const)(
    'keeps feedback drafts separate for elicitations sharing blank actionId %j',
    async (blankActionId) => {
      const first: ElicitationActivity = {
        ...activity,
        actionId: blankActionId,
        id: 'activity-blank-1',
        message: 'First blank request',
        startedAt: '2026-01-01T00:00:00Z',
      }
      const second: ElicitationActivity = {
        ...activity,
        actionId: blankActionId,
        id: 'activity-blank-2',
        message: 'Second blank request',
        startedAt: '2026-01-01T00:01:00Z',
      }
      const { user } = renderWithProviders(
        <>
          <ActivityElicitation activity={first} executionId="exec-1" />
          <ActivityElicitation activity={second} executionId="exec-1" />
        </>,
      )

      const toggles = screen.getAllByRole('button', { name: 'Message to agent' })
      await user.click(toggles[0])
      await user.click(toggles[1])
      const fields = screen.getAllByLabelText('Message to agent')
      await user.type(fields[0], 'First blank feedback')
      await user.type(fields[1], 'Second blank feedback')

      expect(fields[0]).toHaveValue('First blank feedback')
      expect(fields[1]).toHaveValue('Second blank feedback')
    },
  )

  it('restores a blank-actionId feedback draft after replay recreates activity ids', async () => {
    const first: ElicitationActivity = {
      ...activity,
      actionId: '',
      id: 'activity-before-replay',
      message: 'Stable replay prompt',
      startedAt: '2026-01-01T00:00:00Z',
    }
    const firstRender = renderWithProviders(
      <ActivityElicitation activity={first} executionId="exec-1" />,
    )

    await firstRender.user.click(screen.getByRole('button', { name: 'Message to agent' }))
    await firstRender.user.type(screen.getByLabelText('Message to agent'), 'Survive replay')
    firstRender.unmount()

    const { user } = renderWithProviders(
      <ActivityElicitation
        activity={{ ...first, id: 'activity-after-replay' }}
        executionId="exec-1"
      />,
    )
    await user.click(screen.getByRole('button', { name: 'Message to agent' }))

    expect(screen.getByLabelText('Message to agent')).toHaveValue('Survive replay')
  })

  it('keeps typed feedback when actionId arrives on a later elicitation update', async () => {
    const withoutActionId: ElicitationActivity = {
      ...activity,
      actionId: undefined,
      id: 'activity-late-action',
      message: 'Late action request',
    }
    function Harness() {
      const [actionId, setActionId] = useState<string | undefined>(undefined)
      return (
        <>
          <ActivityElicitation
            activity={{ ...withoutActionId, actionId }}
            executionId="exec-1"
          />
          <button onClick={() => setActionId('late-action')} type="button">
            Attach action
          </button>
        </>
      )
    }
    const { user } = renderWithProviders(<Harness />)

    await user.click(screen.getByRole('button', { name: 'Message to agent' }))
    const field = screen.getByLabelText('Message to agent')
    await user.type(field, 'Keep this feedback')

    await user.click(screen.getByRole('button', { name: 'Attach action' }))

    await waitFor(() => {
      expect(screen.getByLabelText('Message to agent')).toHaveValue('Keep this feedback')
    })
  })

  it('preserves drafted custom and reply text when switching radio options', async () => {
    const switchingActivity: ElicitationActivity = {
      actionId: 'action-draft',
      collapsed: false,
      executionId: 'exec-draft',
      id: 'activity-draft',
      message: 'Choose approach',
      questions: [
        {
          id: 'q1',
          options: [
            { id: 'opt-a', kind: 'decision', label: 'Option A' },
            {
              id: 'opt-reply',
              kind: 'reply',
              label: 'Reply',
              reply: { body: 'Initial reply', prNumber: 42, threadId: 't1' },
            },
            { id: 'custom', kind: 'custom', label: 'Other' },
          ],
          required: true,
          title: 'How should we proceed?',
        },
      ],
      startedAt: '2026-01-01T00:00:00Z',
      state: 'pending_approval',
      type: 'elicitation',
    }

    const { user } = renderWithProviders(
      <ActivityElicitation activity={switchingActivity} executionId="exec-draft" />,
    )

    await user.click(screen.getByLabelText('Other'))
    await user.type(screen.getByLabelText('How should we proceed? custom answer'), 'My custom note')
    await user.click(screen.getByLabelText(/Reply/))
    const replyBox = screen.getByLabelText(/PR reply text/i)
    await user.clear(replyBox)
    await user.type(replyBox, 'Edited reply')

    await user.click(screen.getByLabelText('Option A'))
    await user.click(screen.getByLabelText('Other'))
    expect(screen.getByLabelText('How should we proceed? custom answer')).toHaveValue(
      'My custom note',
    )

    await user.click(screen.getByLabelText(/Reply/))
    expect(screen.getByLabelText(/PR reply text/i)).toHaveValue('Edited reply')
  })

  it('navigates between single-custom and multi-option questions without crashing or leaking drafts', async () => {
    const mixedActivity: ElicitationActivity = {
      actionId: 'action-mixed',
      collapsed: false,
      executionId: 'exec-mixed',
      id: 'activity-mixed',
      message: 'Mixed questions',
      questions: [
        {
          id: 'q-multi',
          options: [
            { id: 'fast', kind: 'decision', label: 'Fast' },
            { id: 'custom', kind: 'custom', label: 'Other' },
          ],
          required: true,
          title: 'Choose mode',
        },
        {
          id: 'q-single',
          options: [{ id: 'custom', kind: 'custom', label: 'Other' }],
          required: true,
          title: 'Single custom note',
        },
        {
          id: 'q-multi-2',
          options: [
            { id: 'safe', kind: 'decision', label: 'Safe' },
            { id: 'custom', kind: 'custom', label: 'Other' },
          ],
          required: true,
          title: 'Second choice',
        },
      ],
      startedAt: '2026-01-01T00:00:00Z',
      state: 'pending_approval',
      type: 'elicitation',
    }

    const { user } = renderWithProviders(
      <ActivityElicitation activity={mixedActivity} executionId="exec-mixed" />,
    )

    // Draft custom text on q-multi, then switch to Next -> single-custom -> Next -> multi-option.
    await user.click(screen.getByLabelText('Other'))
    await user.type(screen.getByLabelText('Choose mode custom answer'), 'q1 secret draft')
    await user.click(screen.getByRole('button', { name: 'Next' }))

    await user.type(screen.getByLabelText('Single custom note'), 'single value')
    await user.click(screen.getByRole('button', { name: 'Next' }))

    // Selecting 'Other' on q-multi-2 must start empty, not leak q1's 'custom' draft.
    await user.click(screen.getByLabelText('Other'))
    expect(screen.getByLabelText('Second choice custom answer')).toHaveValue('')

    // Navigate Back twice to verify q-multi preserved its answer and hooks stay consistent.
    await user.click(screen.getByRole('button', { name: 'Back' }))
    expect(screen.getByLabelText('Single custom note')).toHaveValue('single value')
    await user.click(screen.getByRole('button', { name: 'Back' }))
    expect(screen.getByLabelText('Choose mode custom answer')).toHaveValue('q1 secret draft')
  })
})
