import { fireEvent, within } from '@testing-library/react'
import { act } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { CLIENT_RESULTS } from '@/protocol/client-results'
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

function captureWindowScrollTo() {
  const spy = vi.spyOn(window, 'scrollTo').mockImplementation((() => undefined))
  return {
    calls: spy.mock.calls,
    restore: () => {
      spy.mockRestore()
    },
    spy,
  }
}

function isBottomScrollCall(call: readonly unknown[]): boolean {
  const first = call[0]
  let top = 0
  if (typeof first === 'number') {
    top = first
  } else if (first !== null && typeof first === 'object' && 'top' in first) {
    top = Number((first as { top?: number | string }).top ?? 0)
  }
  return top > 0
}

/** jsdom has no layout; shadow the clamped bubble metrics so overflow is detectable. */
function stubBubbleOverflowMetrics() {
  const originalResizeObserver = globalThis.ResizeObserver
  let clientHeight = 60
  let scrollHeight: null | number = null
  const resizeCallbacks = new Set<() => void>()

  globalThis.ResizeObserver = class {
    private notify: () => void

    constructor(callback: ResizeObserverCallback) {
      this.notify = () => callback([], this)
      resizeCallbacks.add(this.notify)
    }

    disconnect() {
      resizeCallbacks.delete(this.notify)
    }
    observe() {}
    unobserve() {}
  }
  Object.defineProperty(HTMLElement.prototype, 'clientHeight', {
    configurable: true,
    get(this: HTMLElement) {
      return this.dataset.testid === 'user-message-content' ? clientHeight : 0
    },
  })
  Object.defineProperty(HTMLElement.prototype, 'scrollHeight', {
    configurable: true,
    get(this: HTMLElement) {
      if (this.dataset.testid !== 'user-message-content') return 0
      return scrollHeight ?? Math.min(600, this.textContent.length * 4)
    },
  })
  return {
    resize(next: { clientHeight?: number; scrollHeight?: number }) {
      clientHeight = next.clientHeight ?? clientHeight
      scrollHeight = next.scrollHeight ?? scrollHeight
      act(() => {
        resizeCallbacks.forEach((callback) => callback())
      })
    },
    restore() {
      delete (HTMLElement.prototype as unknown as Record<string, unknown>).clientHeight
      delete (HTMLElement.prototype as unknown as Record<string, unknown>).scrollHeight
      globalThis.ResizeObserver = originalResizeObserver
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

  afterEach(() => {
    vi.restoreAllMocks()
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
    const { restore, spy: scrollSpy } = captureWindowScrollTo()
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
        expect.objectContaining({ behavior: 'auto', top: expect.any(Number) }),
      )
    })
    restore()
  })

  it('does not yank the view back to the bottom after the user scrolls up', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { restore, spy: scrollTo } = captureWindowScrollTo()
    const restoreMetrics = stubDocumentScrollMetrics({
      clientHeight: 200,
      scrollHeight: 5000,
      scrollTop: 0,
    })
    // Recompute the near-bottom state against the stubbed metrics.
    window.dispatchEvent(new Event('scroll'))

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
      const bottomCalls = scrollTo.mock.calls.filter(isBottomScrollCall)
      expect(bottomCalls).toHaveLength(0)
    } finally {
      restore()
      restoreMetrics()
    }
  })

  it('scrolls an approval prompt into view when it merges into the current activity', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { restore, spy: scrollTo } = captureWindowScrollTo()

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
    scrollTo.mockClear()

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
      expect(scrollTo).toHaveBeenCalled()
    })
    restore()
  })

  it('scrolls a question prompt into view when a HITL question arrives', async () => {
    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    const { restore, spy: scrollTo } = captureWindowScrollTo()
    scrollTo.mockClear()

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

    await waitFor(() => {
      expect(scrollTo).toHaveBeenCalled()
    })
    restore()
  })

  it('does not chase the list bottom or re-center a HITL prompt on subsequent updates', async () => {
    const restoreMetrics = stubDocumentScrollMetrics({
      clientHeight: 200,
      scrollHeight: 5000,
      scrollTop: 4800,
    })
    const { restore, spy: scrollTo } = captureWindowScrollTo()
    try {
      renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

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
      scrollTo.mockClear()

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
      await act(async () => {
        await new Promise<void>((resolve) => window.requestAnimationFrame(() => resolve()))
      })
      const bottomCalls = scrollTo.mock.calls.filter(isBottomScrollCall)
      expect(bottomCalls).toHaveLength(0)
      expect(scrollTo).not.toHaveBeenCalled()
    } finally {
      restoreMetrics()
      restore()
    }
  })

  it('merges mixed actionId and id-less replayed frames in both directions', () => {
    const store = useActivityStore.getState()
    const createdAt = '2026-10-20T17:32:12.672Z'

    // Case 1: stored row carries actionId, replayed frame omits it.
    store.handleActivityEvents([
      {
        actionId: 'msg-1',
        activityType: 'MESSAGE',
        createdAt,
        description: 'Hello from agent',
        executionId: EXECUTION_ID,
        status: 'in_progress',
        type: 'execution_activity',
      },
      {
        activityType: 'MESSAGE',
        createdAt,
        description: 'Hello from agent',
        executionId: EXECUTION_ID,
        status: 'completed',
        type: 'execution_activity',
      },
    ])

    // Case 2: stored row omits actionId, replayed frame carries it.
    store.handleActivityEvents([
      {
        activityType: 'THINKING',
        createdAt,
        description: 'Planning fix',
        executionId: EXECUTION_ID,
        status: 'in_progress',
        type: 'execution_activity',
      },
      {
        actionId: 'thought-2',
        activityType: 'THINKING',
        createdAt,
        description: 'Planning fix',
        executionId: EXECUTION_ID,
        status: 'completed',
        type: 'execution_activity',
      },
    ])

    const items = useActivityStore.getState().activitiesByExecution[EXECUTION_ID] ?? []
    expect(items).toHaveLength(2)
    expect(items[0]).toMatchObject({ actionId: 'msg-1', state: 'completed', type: 'message' })
    expect(items[1]).toMatchObject({ actionId: 'thought-2', state: 'completed', type: 'thinking' })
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
    expect(
      screen.getByRole('button', { name: 'Open image: Checkout screenshot' }),
    ).toBeInTheDocument()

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

  it('renders a PREVIEW activity as a violet preview card, never as a publish', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      { previewLabel: 'Web app', previewUrl: '/preview/env-1/3000/' },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Preview: Web app')).toBeInTheDocument()
    const link = screen.getByRole('link', { name: /Open preview/ })
    expect(link).toHaveAttribute('href', '/preview/env-1/3000/')
    expect(document.querySelector('[data-activity-accent="preview"]')).not.toBeNull()
    expect(screen.queryByText('Published changes')).not.toBeInTheDocument()
    expect(screen.queryByText(/View Pull Request/)).not.toBeInTheDocument()
  })

  it('shows a live preview countdown with discrete extend and stop controls', async () => {
    const now = Date.parse('2026-10-20T17:32:12.672Z')
    vi.spyOn(Date, 'now').mockReturnValue(now)
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      {
        previewActiveUntil: new Date(now + 3 * 60 * 60_000 + 45 * 60_000).toISOString(),
        previewLabel: 'Web app',
        previewUrl: '/preview/env-1/3000/',
      },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('(available for 3h 45m)')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Extend' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Stop preview' })).toBeInTheDocument()
    vi.restoreAllMocks()
  })

  it('retains an expired preview without lifecycle controls', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      {
        previewActiveUntil: new Date(Date.now() - 60_000).toISOString(),
        previewLabel: 'Web app',
        previewUrl: '/preview/env-1/3000/',
      },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('(expired)')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Extend' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Stop preview' })).not.toBeInTheDocument()
  })

  it('keeps a PR publish green with its pull request link', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PUBLISH',
      'Published changes',
      'completed',
      'publish:cs:1',
      {
        commitSha: 'abcdef1234567890',
        headBranch: 'feature',
        prNumber: 42,
        prUrl: 'https://github.com/test/repo/pull/42',
      },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect((await screen.findAllByText('Published changes')).length).toBeGreaterThan(0)
    const link = screen.getByRole('link', { name: /View Pull Request #42/ })
    expect(link).toHaveAttribute('href', 'https://github.com/test/repo/pull/42')
    expect(document.querySelector('[data-activity-accent="publish"]')).not.toBeNull()
    expect(screen.queryByText(/Open preview/)).not.toBeInTheDocument()
  })

  it('renders an image attachment with the sky accent', async () => {
    useActivityStore
      .getState()
      .handleActivityEvent(attachmentFrame('shot-1', 'image', 'Checkout screenshot'))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(
      await screen.findByRole('button', { name: 'Open image: Checkout screenshot' }),
    ).toBeInTheDocument()
    expect(document.querySelector('[data-activity-accent="image"]')).not.toBeNull()
  })

  it('keeps image and markdown attachments open when newer activities arrive', async () => {
    useActivityStore
      .getState()
      .handleActivityEvent(attachmentFrame('shot-1', 'image', 'Checkout screenshot'))
    useActivityStore
      .getState()
      .handleActivityEvent(attachmentFrame('notes-1', 'markdown', 'Release notes'))
    useActivityStore.getState().handleActivityEvent({
      actionId: 'tc-after-attachments',
      activityType: 'RESEARCH',
      createdAt: '2026-10-20T17:33:12.672Z',
      description: 'Reading main.go',
      executionId: EXECUTION_ID,
      status: 'completed',
      type: 'execution_activity',
    })

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(
      await screen.findByRole('button', { name: 'Open image: Checkout screenshot' }),
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Open file: Release notes' })).toBeInTheDocument()
  })

  it('renders a markdown attachment with the amber accent and a file glyph', async () => {
    useActivityStore
      .getState()
      .handleActivityEvent(attachmentFrame('notes-1', 'markdown', 'Release notes'))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(
      await screen.findByRole('button', { name: 'Open file: Release notes' }),
    ).toBeInTheDocument()
    expect(document.querySelector('[data-activity-accent="markdown"]')).not.toBeNull()
    expect(document.querySelector('[data-activity-accent="image"]')).toBeNull()
  })

  it('renders eight consecutive images as one carousel card', async () => {
    const images = Array.from({ length: 8 }, (_, index) =>
      attachmentFrame(`img-${index + 1}`, 'image', `Shot ${index + 1}`),
    )
    images.forEach((frame) => useActivityStore.getState().handleActivityEvent(frame))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Published images')).toBeInTheDocument()
    expect(screen.getByText('8 images')).toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /^Open image \d+: / })).toHaveLength(8)
    expect(screen.getByRole('button', { name: 'Previous image' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Next image' })).toBeInTheDocument()
    expect(document.querySelectorAll('[data-activity-id]')).toHaveLength(1)
    expect(screen.queryByText('Published changes')).not.toBeInTheDocument()
  })

  it('renders three consecutive markdown files as one file list card', async () => {
    ;['notes-1', 'notes-2', 'notes-3'].forEach((id, index) =>
      useActivityStore
        .getState()
        .handleActivityEvent(attachmentFrame(id, 'markdown', `Note ${index + 1}`)),
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Published markdown files')).toBeInTheDocument()
    expect(screen.getByText('3 files')).toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /^Open file \d+: / })).toHaveLength(3)
  })

  it('splits attachment runs at a kind change without merging other activities', async () => {
    ;[
      attachmentFrame('i1', 'image', 'Shot 1'),
      attachmentFrame('i2', 'image', 'Shot 2'),
      attachmentFrame('m1', 'markdown', 'Notes'),
      attachmentFrame('i3', 'image', 'Shot 3'),
      attachmentFrame('i4', 'image', 'Shot 4'),
    ].forEach((frame) => useActivityStore.getState().handleActivityEvent(frame))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findAllByText('Published images')).toHaveLength(2)
    expect(screen.getAllByText('2 images')).toHaveLength(2)
    expect(screen.getAllByText('Notes').length).toBeGreaterThan(0)
    expect(document.querySelectorAll('[data-activity-id]')).toHaveLength(3)
  })

  it('does not wrap a lone attachment in a group card', async () => {
    useActivityStore
      .getState()
      .handleActivityEvent(attachmentFrame('solo', 'image', 'Lone screenshot'))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(
      await screen.findByRole('button', { name: 'Open image: Lone screenshot' }),
    ).toBeInTheDocument()
    expect(screen.queryByText(/images$/)).not.toBeInTheDocument()
  })

  it('opens the shared image dialog at the clicked thumbnail index', async () => {
    Array.from({ length: 8 }, (_, index) =>
      attachmentFrame(`img-${index + 1}`, 'image', `Shot ${index + 1}`),
    ).forEach((frame) => useActivityStore.getState().handleActivityEvent(frame))

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    await screen.findByText('Published images')
    fireEvent.click(screen.getByRole('button', { name: 'Open image 3: Shot 3' }))

    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByText('Shot 3')).toBeInTheDocument()
    expect(within(dialog).getByText('Image 3 of 8')).toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Next image' }))
    expect(within(dialog).getByText('Image 4 of 8')).toBeInTheDocument()
  })

  it('keeps PREVIEW and PUBLISH rows expanded once followed', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      { previewLabel: 'Web app', previewUrl: '/preview/env-1/3000/' },
    )
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'END_TURN',
      'Agent turn complete',
      'completed',
      'turn:1',
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Preview: Web app')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /Open preview/ })).toBeInTheDocument()

    act(() => {
      useActivityStore.getState().handleActivityEvent({
        actionId: 'publish:2',
        activityType: 'PUBLISH',
        createdAt: '2026-10-20T17:33:12.672Z',
        description: 'Published changes',
        detail: { prNumber: 7, prUrl: 'https://github.com/test/repo/pull/7' },
        executionId: EXECUTION_ID,
        status: 'completed',
        type: 'execution_activity',
      })
      useActivityStore.getState().handleActivityEvent({
        actionId: 'turn:2',
        activityType: 'END_TURN',
        createdAt: '2026-10-20T17:34:12.672Z',
        description: 'Agent turn complete',
        executionId: EXECUTION_ID,
        status: 'completed',
        type: 'execution_activity',
      })
    })

    await waitFor(() => {
      for (const publishText of screen.getAllByText('Published changes')) {
        expect(publishText.closest('[aria-expanded="false"]')).toBeNull()
      }
    })
    expect(screen.getByRole('link', { name: /View Pull Request #7/ })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /Open preview/ })).toBeInTheDocument()
  })

  it('updates a re-published PREVIEW card in place by actionId', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app' on sandbox port 3000",
      'completed',
      'preview:3000',
      { previewLabel: 'Web app', previewUrl: '/preview/env-1/3000/' },
    )
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'PREVIEW',
      "Published preview 'Web app v2' on sandbox port 3000",
      'completed',
      'preview:3000',
      { previewLabel: 'Web app v2', previewUrl: '/preview/env-1/3000/' },
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Preview: Web app v2')).toBeInTheDocument()
    expect(screen.queryByText('Preview: Web app')).not.toBeInTheDocument()
    expect(document.querySelectorAll('[data-activity-accent="preview"]')).toHaveLength(1)
  })

  it('parses attachment and preview frames through the client zod registry', () => {
    const executionId = '00000000-0000-4000-8000-000000000001'
    const attachment = CLIENT_RESULTS.execution_activity.parse({
      ...attachmentFrame('shot-9', 'image', 'Parsed screenshot'),
      executionId,
    })
    expect(attachment.activityType).toBe('ATTACHMENT')
    const preview = CLIENT_RESULTS.execution_activity.parse({
      actionId: 'preview:3000',
      activityType: 'PREVIEW',
      createdAt: '2026-10-20T17:32:12.672Z',
      description: "Published preview 'Web app'",
      detail: { previewLabel: 'Web app', previewUrl: '/preview/env-1/3000/' },
      executionId,
      status: 'completed',
      type: 'execution_activity',
    })
    expect(preview.activityType).toBe('PREVIEW')
  })

  it('renders a user steering message as a right-aligned bubble with a show more toggle', async () => {
    const metrics = stubBubbleOverflowMetrics()
    try {
      const ws = setupConnected()
      const longText = 'Please use pnpm instead of npm for every command. '.repeat(6).trim()
      triggerMockExecutionActivity(ws, EXECUTION_ID, 'MESSAGE', longText, 'completed', 'steer:p1', {
        messageId: 'steer:p1',
        role: 'user',
      })

      const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

      const content = await screen.findByTestId('user-message-content')
      expect(content.closest('.justify-end')).not.toBeNull()
      expect(content).toHaveClass('line-clamp-3')
      expect(content).toHaveClass('text-sm')
      expect(content).toHaveTextContent(longText)

      const showMore = await screen.findByRole('button', { name: /show more/i })
      expect(showMore).toHaveAttribute('aria-expanded', 'false')

      await user.click(showMore)

      expect(content).not.toHaveClass('line-clamp-3')
      expect(content).toHaveTextContent(longText)
      expect(screen.getByRole('button', { name: /show less/i })).toHaveAttribute(
        'aria-expanded',
        'true',
      )
    } finally {
      metrics.restore()
    }
  })

  it('hides the toggle for a short user message', async () => {
    const metrics = stubBubbleOverflowMetrics()
    try {
      const ws = setupConnected()
      triggerMockExecutionActivity(
        ws,
        EXECUTION_ID,
        'MESSAGE',
        'Looks good',
        'completed',
        'steer:p2',
        {
          messageId: 'steer:p2',
          role: 'user',
        },
      )

      renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

      const content = await screen.findByTestId('user-message-content')
      expect(content).toHaveClass('line-clamp-3')
      expect(screen.queryByRole('button', { name: /show more/i })).not.toBeInTheDocument()
    } finally {
      metrics.restore()
    }
  })

  it('clears the show more toggle when the bubble no longer overflows', async () => {
    const metrics = stubBubbleOverflowMetrics()
    try {
      const ws = setupConnected()
      const longText = 'Please use pnpm instead of npm for every command. '.repeat(6).trim()
      triggerMockExecutionActivity(ws, EXECUTION_ID, 'MESSAGE', longText, 'completed', 'steer:p3', {
        messageId: 'steer:p3',
        role: 'user',
      })

      renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

      expect(await screen.findByRole('button', { name: /show more/i })).toBeInTheDocument()

      metrics.resize({ clientHeight: 900, scrollHeight: 300 })

      await waitFor(() =>
        expect(screen.queryByRole('button', { name: /show more/i })).not.toBeInTheDocument(),
      )
    } finally {
      metrics.restore()
    }
  })

  it('keeps links inside an expanded steering message keyboard-activatable', async () => {
    const metrics = stubBubbleOverflowMetrics()
    try {
      const ws = setupConnected()
      const longText = `${'Please use pnpm instead of npm for every command. '.repeat(6).trim()} [Guidance link](https://example.com/guidance)`
      triggerMockExecutionActivity(ws, EXECUTION_ID, 'MESSAGE', longText, 'completed', 'steer:p5', {
        messageId: 'steer:p5',
        role: 'user',
      })

      const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

      await user.click(await screen.findByRole('button', { name: /show more/i }))

      const content = screen.getByTestId('user-message-content')
      const link = screen.getByRole('link', { name: 'Guidance link' })
      expect(fireEvent.keyDown(link, { key: 'Enter' })).toBe(true)
      expect(fireEvent.keyDown(link, { key: ' ' })).toBe(true)
      expect(content).toHaveClass('overflow-x-auto')
    } finally {
      metrics.restore()
    }
  })

  it('renders transient transition rows without crashing the log', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'SLEEP',
      'Agent has gone to sleep',
      'completed',
      'transition-sleep-1',
      undefined,
      '2026-10-20T17:32:10.000Z',
    )
    triggerMockExecutionActivity(ws, EXECUTION_ID, 'RESEARCH', 'Reading main.go', 'in_progress', 'tc-1')
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'RESUME',
      'Agent has resumed',
      'completed',
      'transition-resume-1',
      undefined,
      '2026-10-20T17:32:20.000Z',
    )

    renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)

    expect(await screen.findByText('Reading main.go')).toBeInTheDocument()
    expect(useActivityStore.getState().activitiesByExecution[EXECUTION_ID].filter((a) => a.type === 'sleep' || a.type === 'resume')).toHaveLength(2)
  })

  it('keeps the user steering bubble visible when all activities are collapsed', async () => {
    const ws = setupConnected()
    triggerMockExecutionActivity(
      ws,
      EXECUTION_ID,
      'MESSAGE',
      'Looks good',
      'completed',
      'steer:p4',
      {
        messageId: 'steer:p4',
        role: 'user',
      },
    )

    const { user } = renderWithProviders(<ExecutionActivityLog executionId={EXECUTION_ID} />)
    expect(await screen.findByTestId('user-message-content')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: /collapse all activities/i }))

    const content = screen.getByTestId('user-message-content')
    expect(content).toBeInTheDocument()
    expect(content).toHaveClass('line-clamp-3')
  })
})

function attachmentFrame(id: string, kind: 'image' | 'markdown', title: string) {
  return {
    actionId: `attachment:${id}`,
    activityType: 'ATTACHMENT' as const,
    createdAt: '2026-10-20T17:32:12.672Z',
    description: `Published attachment ${title}`,
    detail: {
      attachment: {
        contentType: kind === 'image' ? 'image/png' : 'text/markdown',
        id,
        kind,
        title,
        viewUrl: `/attachments/env-1/${id}`,
      },
    },
    executionId: EXECUTION_ID,
    status: 'completed' as const,
    type: 'execution_activity' as const,
  }
}
