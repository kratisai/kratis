import { Loader2, Moon, Sun } from 'lucide-react'

import type { Activity } from '@/types/execution-activity-types'
import type { EnvironmentStatus } from '@/types/websocket-types'

const FALLBACK_AGENT_NAME = 'Agent'

interface TransientActivityStatusProps {
  /**
   * The newest transient activity of the execution. `null` means the agent is doing regular work.
   */
  activity: Activity | null | undefined
  /**
   * Display name of the active agent (harness). Falls back to "Agent" when unknown.
   */
  agentName?: string
  /**
   * Connection state of the sandbox. `PENDING_CONNECT` means the agent is waking up.
   */
  environmentStatus?: EnvironmentStatus
  isWaitingForCi?: boolean
}

/**
 * Transient status of the agent (sleeping, waking, resumed). It sits directly below the activity log
 * and above the steering bar so the reader always sees the agent's current state without scrolling.
 */
export function TransientActivityStatus({
  activity,
  agentName,
  environmentStatus,
  isWaitingForCi = false,
}: TransientActivityStatusProps) {
  const name = agentName?.trim() || FALLBACK_AGENT_NAME

  if (environmentStatus === 'PENDING_CONNECT') {
    return (
      <StatusBar>
        <Loader2 aria-hidden className="h-3.5 w-3.5 shrink-0 animate-spin" />
        <span data-testid="transient-activity-status-label">{name} is waking</span>
      </StatusBar>
    )
  }

  if (isWaitingForCi) {
    return (
      <StatusBar>
        <Loader2 aria-hidden className="h-3.5 w-3.5 shrink-0 animate-spin" />
        <span data-testid="transient-activity-status-label">
          {name} is waiting for CI completion
        </span>
      </StatusBar>
    )
  }

  const transition = transitionOf(activity)
  if (transition === undefined) {
    return null
  }

  if (transition === 'RESUME') {
    return (
      <StatusBar>
        <Sun aria-hidden className="h-3.5 w-3.5 shrink-0" />
        <span data-testid="transient-activity-status-label">{name} resumed</span>
      </StatusBar>
    )
  }

  return (
    <StatusBar>
      <Moon aria-hidden className="h-3.5 w-3.5 shrink-0" />
      <span data-testid="transient-activity-status-label">{name} is sleeping</span>
      <span
        aria-hidden
        className="transient-sleep-indicator text-muted-foreground/80"
        data-testid="transient-activity-status-sleep-indicator"
      >
        <span className="transient-sleep-z">z</span>
        <span className="transient-sleep-z">z</span>
        <span className="transient-sleep-z">z</span>
      </span>
    </StatusBar>
  )
}

function StatusBar({ children }: { children: React.ReactNode }) {
  return (
    <div
      className="border-border/60 text-muted-foreground bg-muted/30 flex items-center gap-2 border-t px-3 py-1.5 text-xs"
      data-testid="transient-activity-status"
      role="status"
    >
      {children}
    </div>
  )
}

/**
 * A sleep or resume transition states the agent's condition. An ended turn only says the turn is over,
 * so it leaves the slot empty until the next transition arrives.
 */
function transitionOf(activity: Activity | null | undefined): 'RESUME' | 'SLEEP' | undefined {
  if (!activity) return undefined
  if (activity.type === 'sleep') {
    return 'SLEEP'
  }
  if (activity.type === 'resume') {
    return 'RESUME'
  }
  return undefined
}
