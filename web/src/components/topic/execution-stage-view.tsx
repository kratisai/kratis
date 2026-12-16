import { useSearch } from '@tanstack/react-router'
import {
  FileDiff,
  FileOutput,
  Loader2,
  Moon,
  MoreHorizontal,
  Play,
  Square,
  Terminal,
} from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'

import type { Activity } from '@/types/execution-activity-types'

import { ExecutionDiffTab } from '@/components/session/diff/execution-diff-tab'
import { SteeringBar } from '@/components/session/diff/steering-bar'
import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { harnessDisplayName } from '@/components/session/execution-harness-badge'
import { ExecutionUsageSummary } from '@/components/session/execution-usage-summary'
import { AllowAllPermissionsToggle } from '@/components/topic/allow-all-permissions-toggle'
import { CiSteeringToggle } from '@/components/topic/ci-steering-toggle'
import { PrCiStatus } from '@/components/topic/pr-ci-status'
import { TransientActivityStatus } from '@/components/topic/transient-activity-status'
import { Button } from '@/components/ui/button'
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { useChatExecutions, useHaltExecution } from '@/hooks/use-executions'
import { useIsBelowXl, useIsMobile } from '@/hooks/use-is-mobile'
import { downloadActivityLog } from '@/lib/activity-log-export'
import { downloadPatchFile } from '@/lib/publish-api'
import { useActivityStore } from '@/store/activity-store'
import { useDiffReviewStore } from '@/store/diff-review-store'
import { useExecutionStore } from '@/store/execution-store'

const EMPTY_ACTIVITIES: Activity[] = []

interface ExecutionStageViewProps {
  chatId: string
  executionId: string
  tab?: ExecutionSubTab
}

type ExecutionSubTab = 'activity' | 'changes'

export function ExecutionStageView({ chatId, executionId, tab }: ExecutionStageViewProps) {
  const search: { tab?: string } = useSearch({ strict: false })
  const activeSubTab: ExecutionSubTab = tab ?? (search.tab === 'changes' ? 'changes' : 'activity')

  const [isAutoHidden, setIsAutoHidden] = useState(false)
  const lastScrollTopRef = useRef(0)
  const isMobile = useIsMobile()
  const isBelowXl = useIsBelowXl()

  const diffViewMode = useDiffReviewStore((state) => state.diffViewMode)
  const { data: executions = [] } = useChatExecutions(chatId)
  const execution = executions.find((e) => e.id === executionId)
  const resumeEnvironment = useResumeEnvironment()
  const haltExecution = useHaltExecution()
  const environmentId = execution?.environmentId ?? null
  const environmentStatus = execution?.environmentStatus
  const isEnvironmentSleeping = environmentStatus === 'SLEEPING'
  const isEnvironmentAwake = environmentStatus === undefined || environmentStatus === 'CONNECTED'

  const terminalOpen = useExecutionStore((state) => state.terminalOpen)
  const setTerminalOpen = useExecutionStore((state) => state.setTerminalOpen)
  const subscribeExecution = useExecutionStore((state) => state.subscribeExecution)
  const unsubscribeExecution = useExecutionStore((state) => state.unsubscribeExecution)

  const handleResume = () => {
    if (!environmentId) return
    // Console replay is driven by the PENDING_CONNECT -> CONNECTED transition, not by resume.
    resumeEnvironment.mutate(environmentId)
  }

  const activities = useActivityStore((state) =>
    executionId ? (state.activitiesByExecution[executionId] ?? EMPTY_ACTIVITIES) : EMPTY_ACTIVITIES,
  )
  const latestTransientActivity = useActivityStore((state) =>
    executionId ? (state.latestTransientActivity[executionId] ?? null) : null,
  )
  const agentName = execution?.harness ? harnessDisplayName(execution.harness) : undefined

  useEffect(() => {
    if (!executionId) return
    subscribeExecution(executionId)
    return () => unsubscribeExecution(executionId)
  }, [executionId, subscribeExecution, unsubscribeExecution])

  useEffect(() => {
    if (!isMobile) return

    const handleWindowScroll = () => {
      const currentScrollY = window.scrollY
      const scrollable = document.documentElement
      const isScrollingDown = currentScrollY > lastScrollTopRef.current && currentScrollY > 40
      const isAtBottom = currentScrollY + window.innerHeight >= scrollable.scrollHeight - 20
      const isAtTop = currentScrollY < 20

      if (isAtTop || isAtBottom) {
        setIsAutoHidden(false)
      } else if (isScrollingDown) {
        setIsAutoHidden(true)
      } else {
        setIsAutoHidden(false)
      }

      lastScrollTopRef.current = currentScrollY
    }

    window.addEventListener('scroll', handleWindowScroll, { passive: true })
    return () => window.removeEventListener('scroll', handleWindowScroll)
  }, [isMobile])

  const handleScroll = (e: React.UIEvent<HTMLDivElement>) => {
    if (isMobile) return
    const el = e.currentTarget
    const currentScrollTop = el.scrollTop
    const isScrollingDown = currentScrollTop > lastScrollTopRef.current && currentScrollTop > 40
    const isAtBottom = currentScrollTop + el.clientHeight >= el.scrollHeight - 20
    const isAtTop = currentScrollTop < 20

    if (isAtTop || isAtBottom) {
      setIsAutoHidden(false)
    } else if (isScrollingDown) {
      setIsAutoHidden(true)
    } else {
      setIsAutoHidden(false)
    }

    lastScrollTopRef.current = currentScrollTop
  }

  const handleHalt = () => {
    if (!execution) return
    haltExecution.mutate({ chatId, executionId: execution.id })
  }

  const handleDownloadDiff = () => {
    void downloadPatchFile(chatId, executionId)
      .then(() => toast.success('Diff downloaded'))
      .catch(() => toast.error('Failed to download diff'))
  }

  const hasActiveExecution = execution?.status === 'RUNNING' || execution?.status === 'IDLE'
  const canHalt = Boolean(execution) && (isEnvironmentSleeping || isEnvironmentAwake)
  const canViewTerminal = hasActiveExecution && isEnvironmentAwake

  return (
    <div
      className="flex h-full w-full min-w-0 flex-col md:overflow-hidden"
      data-testid="execution-stage-view"
    >
      <div className="border-border/60 bg-muted/20 hidden min-h-9.5 items-center justify-between gap-2 border-b px-3 py-1.5 backdrop-blur-xs select-none md:flex">
        <div className="min-w-0">
          {execution && <PrCiStatus chatId={chatId} executionId={execution.id} />}
        </div>
        <div className="flex shrink-0 items-center gap-1.5 sm:gap-2">
          <AllowAllPermissionsToggle chatId={chatId} />
          <CiSteeringToggle chatId={chatId} />

          <div className="hidden sm:block">
            <ExecutionUsageSummary chatId={chatId} executionId={executionId} />
          </div>

          {canViewTerminal && (
            <Button
              aria-label={terminalOpen ? 'Hide terminal' : 'Show terminal'}
              className="text-muted-foreground hover:text-foreground h-7 w-7"
              onClick={() => setTerminalOpen(!terminalOpen)}
              size="icon"
              variant="ghost"
            >
              <Terminal className="h-3.5 w-3.5" />
            </Button>
          )}

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                aria-label="Activity log options"
                className="text-muted-foreground hover:text-foreground h-7 w-7"
                size="icon"
                variant="ghost"
              >
                <MoreHorizontal className="h-3.5 w-3.5" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-44">
              {canViewTerminal && (
                <DropdownMenuItem onClick={() => setTerminalOpen(!terminalOpen)}>
                  <Terminal className="mr-2 h-3.5 w-3.5" />
                  {terminalOpen ? 'Hide terminal' : 'Show terminal'}
                </DropdownMenuItem>
              )}
              {isEnvironmentSleeping && (
                <DropdownMenuItem disabled={resumeEnvironment.isPending} onClick={handleResume}>
                  <Play className="mr-2 h-3.5 w-3.5 fill-current" />
                  Resume environment
                </DropdownMenuItem>
              )}
              <DropdownMenuItem
                onClick={() => {
                  try {
                    downloadActivityLog(activities, executionId)
                    toast.success('Activity log downloaded')
                  } catch {
                    toast.error('Failed to download activity log')
                  }
                }}
              >
                <FileOutput className="mr-2 h-3.5 w-3.5" />
                Export activity log
              </DropdownMenuItem>
              <DropdownMenuItem onClick={handleDownloadDiff}>
                <FileDiff className="mr-2 h-3.5 w-3.5" />
                Download diff (.patch)
              </DropdownMenuItem>
              {canHalt && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    className="text-destructive focus:text-destructive"
                    disabled={haltExecution.isPending}
                    onClick={handleHalt}
                  >
                    <Square className="mr-2 h-3.5 w-3.5 fill-current" />
                    Halt
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </div>

      {execution?.latestPullRequest?.prNumber &&
        execution.latestPullRequest.prStatus !== 'MERGED' &&
        execution.latestPullRequest.prStatus !== 'CLOSED' &&
        execution.status !== 'COMPLETED' &&
        execution.environmentStatus !== 'TERMINATED' && (
          <div className="border-border/60 flex flex-wrap items-center justify-between gap-2 border-b px-3 py-2 md:hidden">
            <PrCiStatus chatId={chatId} executionId={execution.id} />
          </div>
        )}

      {isEnvironmentSleeping && (
        <div
          className="border-border/60 flex items-center justify-between gap-3 border-b bg-indigo-500/10 px-3 py-2 text-xs text-indigo-700 dark:text-indigo-300"
          data-testid="execution-sleeping-banner"
        >
          <span className="flex min-w-0 items-center gap-2">
            <Moon className="h-3.5 w-3.5 shrink-0" />
            <span className="truncate">
              Environment is asleep. Resume it to steer the agent or publish changes.
            </span>
          </span>
          <Button
            className="h-7 shrink-0 text-xs"
            disabled={resumeEnvironment.isPending || !environmentId}
            onClick={handleResume}
            size="sm"
            variant="secondary"
          >
            {resumeEnvironment.isPending ? (
              <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
            ) : (
              <Play className="mr-1 h-3.5 w-3.5 fill-current" />
            )}
            Resume environment
          </Button>
        </div>
      )}

      {/* Main Tab Content */}
      <div className="relative flex min-h-0 flex-1 overflow-visible md:overflow-hidden">
        {activeSubTab === 'activity' ? (
          <div
            className="min-w-0 flex-1 [scroll-padding-bottom:5rem] overflow-visible pb-20 md:overflow-auto"
            onScroll={handleScroll}
          >
            <div className="mx-auto w-full max-w-4xl min-w-0 px-2 sm:px-4">
              <ExecutionActivityLog executionId={executionId} />
            </div>
          </div>
        ) : (
          /* Changes is active */
          <div className="flex min-h-0 min-w-0 flex-1 overflow-visible md:overflow-hidden">
            {/* If Unified diff mode on widescreen, show 50% Activity Log on the left */}
            {diffViewMode === 'unified' && !isBelowXl && (
              <div
                className="border-border/60 hidden min-w-0 flex-1 [scroll-padding-bottom:5rem] flex-col overflow-auto border-r pb-20 xl:flex xl:max-w-[50%]"
                onScroll={handleScroll}
              >
                <div className="w-full px-2 sm:px-4">
                  <ExecutionActivityLog executionId={executionId} />
                </div>
              </div>
            )}

            {/* Diff pane: 50% in unified mode on widescreen, 100% in split mode and on small-desktop/mobile */}
            <div className="min-w-0 flex-1 overflow-visible md:overflow-hidden">
              <ExecutionDiffTab
                chatId={chatId}
                environmentStatus={environmentStatus}
                executionId={executionId}
                executionStatus={execution?.status}
                onScroll={handleScroll}
              />
            </div>
          </div>
        )}

        {/*
          Transient agent status: directly below the activity log, above the steering bar. The
          container is a row-direction flex box, so the bar is positioned out of flow: it spans the
          log width (max-w-4xl, like the log column) and clears the steering bar's height.
        */}
        <div
          className="pointer-events-none fixed inset-x-0 bottom-[max(5rem,calc(env(safe-area-inset-bottom)+4.5rem))] z-20 px-3 md:absolute md:bottom-20"
          data-testid="transient-activity-status-slot"
        >
          <div className="mx-auto w-full max-w-4xl">
            <TransientActivityStatus
              activity={latestTransientActivity}
              agentName={agentName}
              environmentStatus={environmentStatus}
            />
          </div>
        </div>

        {/* Continuous Steering & Publish Bar */}
        <SteeringBar
          chatId={chatId}
          environmentStatus={environmentStatus}
          executionId={executionId}
          executionStatus={execution?.status}
          isAutoHidden={isAutoHidden}
        />
      </div>
    </div>
  )
}
