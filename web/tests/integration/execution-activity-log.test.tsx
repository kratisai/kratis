import { fireEvent, within } from '@testing-library/react'
import { act } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { useActivityStore } from '@/store/activity-store'

import { addFetchHandler, setupFetchMock } from '../support/test-fetch-mocks'
import { renderWithProviders, screen, waitFor } from '../support/test-render'
import {
  setupConnected,
  triggerMockExecutionActivity,
  triggerMockExecutionOutput,
  triggerMockPermissionRequired,
  triggerMockPermissionResolved,
} from '../support/test-websocket'

const EXECUTION_ID = 'exec-1'

interface ScrollCall {
  el: Element
  options?: boolean | ScrollIntoViewOptions
}

function captureScrollCalls() {
  const calls: ScrollCall[] = []
  const spy = vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (
    this: Element,
    options?: boolean | ScrollIntoViewOptions,
  ) {
    calls.push({ el: this, options })
  })
  return {
    calls,
    restore: () => {
      spy.mockRestore()
    },
  }
}

/** jsdom has no layout, so metrics must be shadowed to simulate a scrolled-up document. */
function stubDocumentScrollMetrics(metrics: {
  clientHeight: number
  scrollHeight: number
  scrollTop: number
}) {
  const el = document.documentElement as unknown as Record<string, number>
  for (const prop of ['clientHeight', 'scrollHeight', 'scrollTop'] as const) {
    Object.defineProperty(el, prop, { configurable: true, value: metrics[prop] })
  }
  return () => {
    for (const prop of ['clientHeight', 'scrollHeight', 'scrollTop'] as const) {
      delete el[prop]
    }
  }
}

describe('Execution Activity Log', () => {
  setupFetchMock()

  beforeEach(() => {
    // Clear activity store
    useActivityStore.getState().clearActivities('current')
    useActivityStore.getState().clearActivities(EXECUTION_ID)
  })

  it('renders server timestamps for end-turn and publish activities', async () => {
    const timestamp = '2026-10-20T17:32:12.672Z'
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'END_TURN',
      'Agent turn complete (end_turn)',
      'completed',
      'turn:prompt-1',
      undefined,
      timestamp,
    )
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PUBLISH',
      'Published changes',
      'completed',
      'pub:cs:exec-1:1',
      { headBranch: 'feature' },
      timestamp,
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    const times = await screen.findAllByText(/ago|in /)
    expect(times).toHaveLength(2)
    times.forEach((time) => {
      expect(time.tagName).toBe('TIME')
      expect(time).toHaveAttribute('dateTime', timestamp)
      expect(time).toHaveAttribute('title', new Date(timestamp).toLocaleString())
    })
  })

  it('refreshes relative timestamps while the view stays open', () => {
    setupConnected()
    useActivityStore.getState().handleActivityEvent({
      actionId: 'turn:prompt-1',
      activityType: 'END_TURN',
      createdAt: '2026-10-20T17:27:00.000Z',
      description: 'Agent turn complete',
      executionId: EXECUTION_ID,
      status: 'completed',
      type: 'execution_activity',
    })

    vi.useFakeTimers()
    try {
      vi.setSystemTime(new Date('2026-10-20T17:32:00.000Z'))
      renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
      expect(screen.getByText('5 minutes ago')).toBeInTheDocument()

      act(() => {
        vi.advanceTimersByTime(60_000)
      })
      expect(screen.getByText('6 minutes ago')).toBeInTheDocument()
    } finally {
      vi.useRealTimers()
    }
  })

  it('renders thinking activity', async () => {
    const ws = setupConnected()

    // Trigger a THINKING execution_activity frame
    triggerMockExecutionActivity(ws, EXECUTION_ID, 'THINKING', 'Analyzing the codebase structure')

    // Render the activity log for that execution
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    // Assert thinking card appears with the "Thinking" prefix
    await waitFor(() => {
      expect(screen.getByText('Thinking ...')).toBeInTheDocument()
      expect(screen.getByText(/Analyzing the codebase structure/)).toBeInTheDocument()
    })
  })

  it('renders tool execution activities from the store', () => {
    useActivityStore.setState({
      activitiesByExecution: {
        [EXECUTION_ID]: [
          {
            collapsed: false,
            executionId: EXECUTION_ID,
            id: 'tool-1',
            startedAt: '2024-06-15T10:30:00.000Z',
            state: 'completed',
            taskId: 'task-1',
            thought: 'Searching for files',
            toolName: 'file_search',
            type: 'tool_execution',
          },
        ],
      },
    })

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(screen.getByText('file_search')).toBeInTheDocument()
    expect(screen.getByText('Searching for files')).toBeInTheDocument()
  })

  it('renders command execution with permission prompt inline', async () => {
    const ws = setupConnected()

    // Trigger permission_required event
    triggerMockPermissionRequired(ws, EXECUTION_ID, 'npm run build')

    // Render the activity log with the actual executionId
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    // Assert approval prompt appears in timeline
    await waitFor(() => {
      expect(screen.getByText('Permission request required')).toBeInTheDocument()
    })
    expect(screen.getByText(/npm run build/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /Allow once/i })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /Reject/i })).toBeInTheDocument()
  })

  it('collapses resolved permission into summary', async () => {
    const ws = setupConnected()

    // Trigger permission_required
    triggerMockPermissionRequired(ws, EXECUTION_ID, 'rm -rf /tmp/cache')

    // Trigger permission_resolved (approved)
    triggerMockPermissionResolved(
      ws,
      EXECUTION_ID,
      'rm -rf /tmp/cache',
      true,
      'user-1',
      'Test User',
    )

    // Render the activity log
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    // Assert resolved state is shown (collapsed summary)
    await waitFor(() => {
      expect(screen.getByText('rm -rf /tmp/cache')).toBeInTheDocument()
    })
    expect(screen.queryByText(/Permission approved/)).not.toBeInTheDocument()
    // Approve/Reject buttons should not be visible
    expect(screen.queryByRole('button', { name: /Allow once/i })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Reject/i })).not.toBeInTheDocument()
  })

  it('never shows the approval prompt for a request the control plane resolved itself', async () => {
    const ws = setupConnected()
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    triggerMockExecutionActivity(ws, EXECUTION_ID, 'COMMAND', 'git status', 'pending', 'tc-rule')
    await waitFor(() => {
      expect(screen.getByText('git status')).toBeInTheDocument()
    })
    expect(screen.queryByText('Permission request required')).not.toBeInTheDocument()

    triggerMockPermissionResolved(
      ws,
      EXECUTION_ID,
      'git status',
      true,
      null,
      'Remembered rule',
      'tc-rule',
    )

    await waitFor(() => {
      expect(screen.getByText('git status')).toBeInTheDocument()
    })
    expect(screen.queryByText(/Permission approved/)).not.toBeInTheDocument()
    expect(screen.queryByText('Permission request required')).not.toBeInTheDocument()
  })

  it('shows empty state when no activities', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(screen.getByText('No activity yet')).toBeInTheDocument()
  })

  it('auto-scrolls with instant scrolling when a new activity arrives', async () => {
    const scrollSpy = vi.spyOn(Element.prototype, 'scrollIntoView')
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    scrollSpy.mockClear()

    useActivityStore.getState().handleActivityEvent({
      actionId: 'a1',
      activityType: 'RESEARCH',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'read pom.xml',
      executionId: EXECUTION_ID,
      status: 'completed',
      type: 'execution_activity',
    })

    await waitFor(() => {
      expect(scrollSpy).toHaveBeenCalledWith(
        expect.objectContaining({ behavior: 'auto', block: 'end' }),
      )
    })
    scrollSpy.mockRestore()
  })

  it('does not yank the view back to the bottom after the user scrolls up', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { calls, restore } = captureScrollCalls()
    const restoreMetrics = stubDocumentScrollMetrics({
      clientHeight: 200,
      scrollHeight: 5000,
      scrollTop: 0,
    })
    // Recompute the near-bottom state against the stubbed metrics.
    document.documentElement.dispatchEvent(new Event('scroll'))

    try {
      useActivityStore.getState().handleActivityEvent({
        actionId: 'a-scrolled-up',
        activityType: 'RESEARCH',
        createdAt: '2026-10-20T17:32:12.672Z',
        description: 'read pom.xml',
        executionId: EXECUTION_ID,
        status: 'in_progress',
        type: 'execution_activity',
      })

      await waitFor(() => {
        expect(screen.getByText('read pom.xml')).toBeInTheDocument()
      })
      expect(calls).toHaveLength(0)
    } finally {
      restore()
      restoreMetrics()
    }
  })

  it('scrolls an approval prompt into view when it merges into the current activity', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { calls, restore } = captureScrollCalls()

    useActivityStore.getState().handleActivityEvent({
      actionId: 'tc-approve-scroll',
      activityType: 'COMMAND',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'systemctl restart app',
      executionId: EXECUTION_ID,
      status: 'in_progress',
      type: 'execution_activity',
    })
    await waitFor(() => {
      expect(screen.getByText('systemctl restart app')).toBeInTheDocument()
    })

    // Merges into the existing activity in place — no length change, so only
    // the prompt scroll can bring the card into view.
    useActivityStore.getState().handleActivityEvent({
      actionId: 'tc-approve-scroll',
      activityType: 'COMMAND',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'systemctl restart app',
      detail: {
        hitl: {
          kind: 'approval',
          message: 'Allow systemctl restart app?',
          state: 'awaiting_human',
        },
      },
      executionId: EXECUTION_ID,
      status: 'pending',
      type: 'execution_activity',
    })

    await waitFor(() => {
      expect(screen.getByText('Permission request required')).toBeInTheDocument()
    })

    const prompt = screen.getByText('Permission request required').closest('[data-activity-id]')
    expect(prompt).not.toBeNull()
    const promptCall = calls.find((call) => call.el === prompt)
    expect(promptCall?.options).toEqual({ behavior: 'auto', block: 'center' })
    restore()
  })

  it('scrolls a question prompt into view when a HITL question arrives', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { calls, restore } = captureScrollCalls()

    useActivityStore.getState().handleActivityEvent({
      actionId: 'el-scroll',
      activityType: 'ELICITATION',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'Choose a deployment target',
      detail: {
        hitl: {
          form: { properties: { target: { type: 'string' } }, type: 'object' },

          kind: 'question',
          message: 'Choose a deployment target',
          state: 'awaiting_human',
        },
      },
      executionId: EXECUTION_ID,
      status: 'pending',
      type: 'execution_activity',
    })

    await waitFor(() => {
      expect(screen.getByText('Agent Question')).toBeInTheDocument()
    })

    const prompt = screen.getByText('Agent Question').closest('[data-activity-id]')
    expect(prompt).not.toBeNull()
    const promptCall = calls.find((call) => call.el === prompt)
    expect(promptCall?.options).toEqual({ behavior: 'auto', block: 'center' })
    restore()
  })

  it('does not chase the list bottom while a HITL prompt is pending', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { calls, restore } = captureScrollCalls()

    useActivityStore.getState().handleActivityEvent({
      actionId: 'el-follow',
      activityType: 'ELICITATION',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'Choose a deployment target',
      detail: {
        hitl: {
          form: { properties: { target: { type: 'string' } }, type: 'object' },

          kind: 'question',
          message: 'Choose a deployment target',
          state: 'awaiting_human',
        },
      },
      executionId: EXECUTION_ID,
      status: 'pending',
      type: 'execution_activity',
    })
    await waitFor(() => {
      expect(screen.getByText('Agent Question')).toBeInTheDocument()
    })
    calls.length = 0

    useActivityStore.getState().handleActivityEvent({
      actionId: 'a-follow',
      activityType: 'RESEARCH',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'read pom.xml',
      executionId: EXECUTION_ID,
      status: 'in_progress',
      type: 'execution_activity',
    })
    await waitFor(() => {
      expect(screen.getByText('read pom.xml')).toBeInTheDocument()
    })
    expect(calls).toHaveLength(0)
    restore()
  })

  it('renders command execution output when active', async () => {
    // Directly populate the activity store with a command execution activity
    // First trigger a permission required to create the activity
    const ws = setupConnected()

    triggerMockPermissionRequired(ws, EXECUTION_ID, 'echo hello')
    triggerMockPermissionResolved(ws, EXECUTION_ID, 'echo hello', true, 'user-1', 'Test User')

    triggerMockExecutionOutput(ws, '$ hello', 'stdout', EXECUTION_ID)
    triggerMockExecutionOutput(ws, '$ world', 'stdout', EXECUTION_ID)

    // Render the activity log
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    // The command should be shown (either as resolved approval or active command)
    await waitFor(() => {
      expect(screen.getByText(/echo hello/)).toBeInTheDocument()
    })
    expect(screen.queryByText(/\$ hello/)).not.toBeInTheDocument()
    expect(screen.queryByText(/\$ world/)).not.toBeInTheDocument()
  })

  it('renders replayed command output from the persisted detail transcript', () => {
    // A late joiner has no live execution_output lines; the full transcript
    // arrives persisted in the final execution_activity detail.output.
    useActivityStore.setState({
      activitiesByExecution: {
        [EXECUTION_ID]: [
          {
            actionId: 'a1',
            approvalRequired: false,
            collapsed: false,
            command: 'apt-get install -y openjdk-17-jdk maven',
            detail: {
              exitCode: 1,
              kind: 'execute',
              output:
                'Reading package lists...\nE: Permission denied\n\nCommand exited with code 100',
            },
            executionId: EXECUTION_ID,
            exitCode: 1,
            id: 'cmd-1',
            startedAt: '2024-06-15T10:30:00.000Z',
            state: 'error',
            type: 'command_execution' as const,
          },
        ],
      },
    })

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(screen.getByText(/Reading package lists/)).toBeInTheDocument()
    expect(screen.getByText(/Command exited with code 100/)).toBeInTheDocument()
    expect(screen.getByText(/exit: 1/)).toBeInTheDocument()
  })

  it('sends optional feedback with the rejection as steering guidance', async () => {
    const ws = setupConnected()
    triggerMockPermissionRequired(ws, EXECUTION_ID, 'npm run build')

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await waitFor(() => {
      expect(screen.getByText('Permission request required')).toBeInTheDocument()
    })

    const captured: Array<Record<string, unknown>> = []
    addFetchHandler((url, options) => {
      if (url.includes('/api/v1/hitl/resolve') && options.method === 'POST') {
        captured.push(JSON.parse(String(options.body)) as Record<string, unknown>)
        return new Response(null, { status: 204 })
      }
      return null
    })

    await user.click(screen.getByRole('button', { name: 'Message to agent' }))
    await user.type(screen.getByLabelText('Message to agent'), 'use pnpm instead of npm')
    await user.click(screen.getByRole('button', { name: /Reject/i }))

    await waitFor(() => {
      expect(captured).toHaveLength(1)
    })
    expect(captured[0]).toEqual({
      actionId: 'npm run build',
      executionId: EXECUTION_ID,
      feedback: 'use pnpm instead of npm',
      optionId: 'reject-once',
      response: 'declined',
    })
  })

  it('sends optional feedback when declining a question', async () => {
    setupConnected()
    useActivityStore.getState().handleActivityEvent({
      actionId: 'el-feedback',
      activityType: 'ELICITATION',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'Choose a deployment target',
      detail: {
        hitl: {
          form: { properties: { target: { type: 'string' } }, type: 'object' },

          kind: 'question',
          message: 'Choose a deployment target',
          state: 'awaiting_human',
        },
      },
      executionId: EXECUTION_ID,
      status: 'pending',
      type: 'execution_activity',
    })

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await waitFor(() => {
      expect(screen.getByText('Agent Question')).toBeInTheDocument()
    })

    const captured: Array<Record<string, unknown>> = []
    addFetchHandler((url, options) => {
      if (url.includes('/api/v1/hitl/resolve') && options.method === 'POST') {
        captured.push(JSON.parse(String(options.body)) as Record<string, unknown>)
        return new Response(null, { status: 204 })
      }
      return null
    })

    await user.click(screen.getByRole('button', { name: 'Message to agent' }))
    await user.type(screen.getByLabelText('Message to agent'), 'staging is offline, use preview')
    await user.click(screen.getByRole('button', { name: 'Decline' }))

    await waitFor(() => {
      expect(captured).toHaveLength(1)
    })
    expect(captured[0]).toEqual({
      actionId: 'el-feedback',
      executionId: EXECUTION_ID,
      feedback: 'staging is offline, use preview',
      response: 'declined',
    })
  })

  it('shows a timed-out approval as unanswered instead of rejected', async () => {
    const ws = setupConnected()
    triggerMockPermissionRequired(ws, EXECUTION_ID, 'rm -rf /tmp/cache')

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await waitFor(() => {
      expect(screen.getByText('Permission request required')).toBeInTheDocument()
    })

    triggerMockPermissionResolved(
      ws,
      EXECUTION_ID,
      'rm -rf /tmp/cache',
      false,
      null,
      'System (timeout)',
      'rm -rf /tmp/cache',
      'reject-once',
      'cancelled',
    )

    const summary = await screen.findByText(/Permission request timed out/)
    expect(screen.queryByText(/no response/i)).not.toBeInTheDocument()
    expect(screen.queryByText(/Permission rejected/)).not.toBeInTheDocument()

    await user.click(summary.closest('[role="button"]')!)
    expect(await screen.findByText('No response')).toBeInTheDocument()
  })

  it('shows a user-dismissed approval as cancelled', async () => {
    const ws = setupConnected()
    triggerMockPermissionRequired(ws, EXECUTION_ID, 'rm -rf /tmp/cache')

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await waitFor(() => {
      expect(screen.getByText('Permission request required')).toBeInTheDocument()
    })

    triggerMockPermissionResolved(
      ws,
      EXECUTION_ID,
      'rm -rf /tmp/cache',
      false,
      'user-1',
      'Test User',
      'rm -rf /tmp/cache',
      'reject-once',
      'cancelled',
    )

    const summary = await screen.findByText(/Permission request cancelled/)
    expect(screen.queryByText(/Permission rejected/)).not.toBeInTheDocument()

    await user.click(summary.closest('[role="button"]')!)
    expect(await screen.findByText('Cancelled by user')).toBeInTheDocument()
  })

  it('attributes a system-cancelled approval without blaming the user', async () => {
    useActivityStore.setState({
      activitiesByExecution: {
        [EXECUTION_ID]: [
          {
            approvalRequired: true,
            collapsed: true,
            command: 'rm -rf /tmp/cache',
            executionId: EXECUTION_ID,
            hitlResponse: 'cancelled',
            id: 'act-system-cancelled',
            resolvedBy: { kind: 'system' },
            startedAt: '2026-01-01T00:00:00Z',
            state: 'completed',
            type: 'command_execution',
          },
        ],
      },
    })

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    const summary = await screen.findByText('Permission request cancelled: rm -rf /tmp/cache')
    expect(screen.queryByText(/Cancelled by user/)).not.toBeInTheDocument()

    await user.click(summary.closest('[role="button"]')!)
    expect(await screen.findByText('Cancelled by system')).toBeInTheDocument()
  })

  it('renders warning activity with warning badge and message', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'WARNING',
      'Invalid approval request from agent/sidecar: options must not be empty',
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await waitFor(() => {
      expect(screen.getAllByText('Warning').length).toBeGreaterThanOrEqual(1)
      expect(
        screen.getByText('Invalid approval request from agent/sidecar: options must not be empty'),
      ).toBeInTheDocument()
    })
  })

  it('does not show Permission rejected for active command with approvalRequired but no hitlResponse', () => {
    useActivityStore.setState({
      activitiesByExecution: {
        [EXECUTION_ID]: [
          {
            actionId: 'tc-cmd',
            approvalRequired: true,
            collapsed: false,
            command: 'go test ./...',
            executionId: EXECUTION_ID,
            id: 'act-cmd',
            startedAt: '2026-01-01T00:00:00Z',
            state: 'active',
            type: 'command_execution',
          },
        ],
      },
    })

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(screen.getByText('go test ./...')).toBeInTheDocument()
    expect(screen.queryByText(/Permission rejected/)).not.toBeInTheDocument()
    expect(screen.queryByText('Permission request required')).not.toBeInTheDocument()
  })

  it('renders an attachment thumbnail that expands to the full image', async () => {
    useActivityStore.getState().handleActivityEvent({
      actionId: 'attachment:shot-1',
      activityType: 'ATTACHMENT',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: 'Published image attachment',
      detail: {
        attachment: {
          contentType: 'image/png',
          id: 'shot-1',
          kind: 'image',
          title: 'Checkout screenshot',
          viewUrl: '/attachments/env-1/shot-1',
        },
      },
      executionId: EXECUTION_ID,
      status: 'completed',
      type: 'execution_activity',
    })

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    const thumbnail = await screen.findByAltText('Checkout screenshot')
    expect(thumbnail).toHaveAttribute('src', '/attachments/env-1/shot-1')
    expect(screen.getByRole('button', { name: 'Open image: Checkout screenshot' })).toBeInTheDocument()

    fireEvent.click(thumbnail)

    const dialog = await screen.findByRole('dialog')
    const expanded = within(dialog).getByAltText('Checkout screenshot')
    expect(expanded).toHaveAttribute('src', '/attachments/env-1/shot-1')

    fireEvent.click(within(dialog).getByRole('button', { name: 'Maximize image' }))
    expect(within(dialog).getByRole('button', { name: 'Fit image to screen' })).toBeInTheDocument()
    expect(expanded).toHaveAttribute('data-maximized', 'true')

    fireEvent.click(within(dialog).getByRole('button', { name: 'Fit image to screen' }))
    expect(within(dialog).getByRole('button', { name: 'Maximize image' })).toBeInTheDocument()
    expect(expanded).toHaveAttribute('data-maximized', 'false')
  })

  it('renders an open preview link for a published preview', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PUBLISH',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      { previewLabel: 'Web app', previewUrl: '/preview/env-1/3000/' },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    const link = await screen.findByRole('link', { name: /Open preview/ })
    expect(link).toHaveAttribute('href', '/preview/env-1/3000/')
  })
})
