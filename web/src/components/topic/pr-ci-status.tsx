import { ExternalLink } from 'lucide-react'

import { Button } from '@/components/ui/button'
import { useChatExecutions, useInvestigateCiFailure } from '@/hooks/use-executions'
import { isSafeHttpUrl } from '@/lib/utils'

interface PrCiStatusProps {
  chatId: string
  executionId: string
}

export function PrCiStatus({ chatId, executionId }: PrCiStatusProps) {
  const { data: executions = [] } = useChatExecutions(chatId)
  const execution = executions.find((item) => item.id === executionId)
  const changeSet = execution?.latestPullRequest
  const investigate = useInvestigateCiFailure(chatId, executionId)

  if (
    !execution ||
    !changeSet?.prNumber ||
    changeSet.prStatus === 'MERGED' ||
    changeSet.prStatus === 'CLOSED' ||
    execution.status === 'COMPLETED' ||
    execution.environmentStatus === 'TERMINATED'
  ) {
    return null
  }

  const failed = changeSet.prChecksState === 'FAILED'
  const isRunning = execution.status === 'RUNNING'
  const isSleeping = execution.environmentStatus === 'SLEEPING'
  const label =
    changeSet.prChecksState === 'PENDING'
      ? 'CI running'
      : changeSet.prChecksState
        ? `CI ${changeSet.prChecksState.toLowerCase()}`
        : 'CI unknown'

  const buttonText = isRunning ? 'Running...' : isSleeping ? 'Wake & investigate' : 'Investigate'

  return (
    <div className="flex min-w-0 items-center gap-2 text-xs" data-testid="pr-ci-status">
      <span className={failed ? 'text-destructive font-medium' : 'text-muted-foreground'}>
        PR #{changeSet.prNumber} · {label}
      </span>
      <Button
        aria-label="Investigate CI failure"
        className="h-7"
        disabled={!failed || isRunning || investigate.isPending}
        onClick={() => investigate.mutate()}
        size="sm"
        title={
          isSleeping
            ? 'Wake the sleeping sandbox and ask the agent to investigate'
            : 'Ask the agent to investigate CI failure'
        }
        type="button"
        variant="outline"
      >
        {buttonText}
      </Button>
      {isSafeHttpUrl(changeSet.prUrl) && (
        <a
          aria-label="Open pull request"
          className="text-muted-foreground hover:text-foreground"
          href={changeSet.prUrl}
          rel="noreferrer"
          target="_blank"
        >
          <ExternalLink className="h-3.5 w-3.5" />
        </a>
      )}
    </div>
  )
}
