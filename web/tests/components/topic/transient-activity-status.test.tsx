import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'

import type { Activity } from '@/types/execution-activity-types'

import { TransientActivityStatus } from '@/components/topic/transient-activity-status'

function transitionActivity(transition: 'RESUME' | 'SLEEP'): Activity {
  const type = transition === 'SLEEP' ? 'sleep' : 'resume'
  return {
    collapsed: true,
    description: transition === 'SLEEP' ? 'Claude Code has gone to sleep' : 'Claude Code has resumed',
    endedAt: '2026-01-01T00:00:00.000Z',
    executionId: 'exec-1',
    id: `transition-${transition}`,
    startedAt: '2026-01-01T00:00:00.000Z',
    state: 'completed',
    type,
  }
}

describe('TransientActivityStatus', () => {
  it('shows the sleeping state with the sleep indicator', () => {
    render(
      <TransientActivityStatus activity={transitionActivity('SLEEP')} agentName="OpenCode" />,
    )

    expect(screen.getByTestId('transient-activity-status')).toBeInTheDocument()
    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'OpenCode is sleeping',
    )
    expect(screen.getByTestId('transient-activity-status-sleep-indicator')).toHaveTextContent('zzz')
  })

  it('falls back to "Agent" when the harness is unknown', () => {
    render(<TransientActivityStatus activity={transitionActivity('SLEEP')} />)

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'Agent is sleeping',
    )
  })

  it('shows the waking state with a spinner while the sandbox connects', () => {
    render(
      <TransientActivityStatus
        activity={transitionActivity('SLEEP')}
        agentName="OpenCode"
        environmentStatus="PENDING_CONNECT"
      />,
    )

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'OpenCode is waking',
    )
    expect(screen.queryByTestId('transient-activity-status-sleep-indicator')).not.toBeInTheDocument()
  })

  it('shows the resumed state after a resume transition', () => {
    render(
      <TransientActivityStatus activity={transitionActivity('RESUME')} agentName="OpenCode" />,
    )

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'OpenCode resumed',
    )
  })

  it('shows the waiting for CI state when Kratis will automate the CI result', () => {
    render(
      <TransientActivityStatus activity={null} agentName="Kilo" isWaitingForCi />,
    )

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'Kilo is waiting for CI completion',
    )
  })

  it('prefers the waking state over waiting for CI while the sandbox connects', () => {
    render(
      <TransientActivityStatus
        activity={transitionActivity('RESUME')}
        agentName="Kilo"
        environmentStatus="PENDING_CONNECT"
        isWaitingForCi
      />,
    )

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent('Kilo is waking')
  })

  it('falls back to "Agent" while waiting for CI when the harness is unknown', () => {
    render(<TransientActivityStatus activity={null} isWaitingForCi />)

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'Agent is waiting for CI completion',
    )
  })

  it('renders nothing when no transient activity is active', () => {
    const { container } = render(<TransientActivityStatus activity={null} agentName="OpenCode" />)

    expect(container).toBeEmptyDOMElement()
  })
})
