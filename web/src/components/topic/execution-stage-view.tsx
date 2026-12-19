import { useSearch } from '@tanstack/react-router'
import { FileDiff, FileOutput, MoreHorizontal, Square, Terminal } from 'lucide-react'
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
import { useChatCiSteering } from '@/hooks/use-chats'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { useChatExecutions, useHaltExecution } from '@/hooks/use-executions'
import { useIsBelowXl, useIsMobile } from '@/hooks/use-is-mobile'
import { downloadActivityLog } from '@/lib/activity-log-export'
import { isExecutionWaitingForCi } from '@/lib/execution-api'
import { downloadPatchFile } from '@/lib/publish-api'
import { cn } from '@/lib/utils'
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

  const [isDrawerAutoHidden, setIsDrawerAutoHidden] = useState(false)
  const [wakeRequested, setWakeRequested] = useState(false)
  const lastScrollTopRef = useRef(0)
  const isMobile = useIsMobile()
  const isBelowXl = useIsBelowXl()

  const diffViewMode = useDiffReviewStore((state) => state.diffViewMode)
  const activeCommentBox = useDiffReviewStore((state) => state.activeCommentBox)
  const { data: executions = [] } = useChatExecutions(chatId)
  const execution = executions.find((e) => e.id === executionId)
  const resumeEnvironment = useResumeEnvironment()
  const haltExecution = useHaltExecution()
  const environmentId = execution?.environmentId ?? null
  const environmentStatus = execution?.environmentStatus
  const isEnvironmentSleeping = environmentStatus === 'SLEEPING'
  const isEnvironmentAwake = environmentStatus === undefined || environmentStatus === 'CONNECTED'
  const autoSteerCiFailures = useChatCiSteering(chatId)
  const isWaitingForCi = isExecutionWaitingForCi(execution, autoSteerCiFailures)

  const terminalOpen = useExecutionStore((state) => state.terminalOpen)
  const setTerminalOpen = useExecutionStore((state) => state.setTerminalOpen)
  const subscribeExecution = useExecutionStore((state) => state.subscribeExecution)
  const unsubscribeExecution = useExecutionStore((state) => state.unsubscribeExecution)

  useEffect(() => {
    setWakeRequested(false)
  }, [executionId, environmentId])

  useEffect(() => {
    if (environmentStatus !== 'SLEEPING') setWakeRequested(false)
  }, [environmentStatus])

  useEffect(() => {
    if (resumeEnvironment.isError) setWakeRequested(false)
  }, [resumeEnvironment.isError])

  const handleResume = () => {
    if (!environmentId || wakeRequested) return
    setWakeRequested(true)
    // Console replay is driven by the PENDING_CONNECT -> CONNECTED transition, not by resume.
    resumeEnvironment.mutate(environmentId)
  }

  const handleToggleTerminal = () => {
    if (!terminalOpen && isEnvironmentSleeping) {
      handleResume()
    }
    setTerminalOpen(!terminalOpen)
  }

  const isDrawerInteractionActive = () => {
    const activeElement = document.activeElement
    return (
      activeElement instanceof HTMLElement &&
      activeElement.closest('[data-testid="bottom-drawer"]') !== null
    )
  }

  const effectiveEnvironmentStatus =
    wakeRequested && isEnvironmentSleeping ? ('PENDING_CONNECT' as const) : environmentStatus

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

      if (isDrawerInteractionActive() || isAtTop || isAtBottom) {
        setIsDrawerAutoHidden(false)
      } else if (isScrollingDown) {
        setIsDrawerAutoHidden(true)
      } else {
        setIsDrawerAutoHidden(false)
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

    if (isDrawerInteractionActive() || isAtTop || isAtBottom) {
      setIsDrawerAutoHidden(false)
    } else if (isScrollingDown) {
      setIsDrawerAutoHidden(true)
    } else {
      setIsDrawerAutoHidden(false)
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
  const canViewTerminal = hasActiveExecution && (isEnvironmentAwake || isEnvironmentSleeping)
  const hasTransientStatus =
    effectiveEnvironmentStatus === 'PENDING_CONNECT' ||
    isWaitingForCi ||
    latestTransientActivity?.type === 'sleep' ||
    latestTransientActivity?.type === 'resume'
  const showBottomDrawer =
    hasTransientStatus || (activeCommentBox === null && effectiveEnvironmentStatus !== 'TERMINATED')

  return (
    <div
      className="flex w-full min-w-0 flex-col md:h-full md:min-h-0 md:overflow-hidden"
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
              onClick={handleToggleTerminal}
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
                <DropdownMenuItem onClick={handleToggleTerminal}>
                  <Terminal className="mr-2 h-3.5 w-3.5" />
                  {terminalOpen ? 'Hide terminal' : 'Show terminal'}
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

      {/* Main Tab Content */}
      <div className="relative flex min-h-0 flex-1 overflow-visible md:overflow-hidden">
        {activeSubTab === 'activity' ? (
          <div className="min-w-0 flex-1 overflow-visible md:overflow-auto" onScroll={handleScroll}>
            <div className="mx-auto w-full max-w-4xl min-w-0 px-2 sm:px-4">
              <ExecutionActivityLog
                chatId={chatId}
                environmentStatus={effectiveEnvironmentStatus}
                executionId={executionId}
                executionStatus={execution?.status}
              />
            </div>
          </div>
        ) : (
          /* Changes is active */
          <div className="flex min-h-0 min-w-0 flex-1 overflow-visible md:overflow-hidden">
            {/* If Unified diff mode on widescreen, show 50% Activity Log on the left */}
            {diffViewMode === 'unified' && !isBelowXl && (
              <div
                className="border-border/60 hidden min-w-0 flex-1 flex-col overflow-auto border-r xl:flex xl:max-w-[50%]"
                onScroll={handleScroll}
              >
                <div className="w-full px-2 sm:px-4">
                  <ExecutionActivityLog
                    chatId={chatId}
                    environmentStatus={effectiveEnvironmentStatus}
                    executionId={executionId}
                    executionStatus={execution?.status}
                  />
                </div>
              </div>
            )}

            {/* Diff pane: 50% in unified mode on widescreen, 100% in split mode and on small-desktop/mobile */}
            <div className="min-w-0 flex-1 overflow-visible md:overflow-hidden">
              <ExecutionDiffTab
                chatId={chatId}
                environmentId={environmentId}
                environmentStatus={effectiveEnvironmentStatus}
                executionId={executionId}
                executionStatus={execution?.status}
                onScroll={handleScroll}
                onWake={handleResume}
              />
            </div>
          </div>
        )}
      </div>

      {/* Docked Bottom Drawer */}
      {showBottomDrawer && (
        <div
          aria-hidden={isDrawerAutoHidden}
          className={cn(
            'bg-background/95 grid shrink-0 backdrop-blur-xs transition-all duration-300 ease-out',
            isDrawerAutoHidden
              ? 'grid-rows-[0fr] border-t-0 opacity-0'
              : 'border-border/60 grid-rows-[1fr] border-t',
          )}
          data-testid="bottom-drawer"
        >
          <div
            className={cn(
              'min-h-0 overflow-hidden',
              isDrawerAutoHidden && 'pointer-events-none invisible',
            )}
          >
            <div className="mx-auto w-full max-w-4xl space-y-2 px-3 py-2">
              <TransientActivityStatus
                activity={latestTransientActivity}
                agentName={agentName}
                environmentStatus={effectiveEnvironmentStatus}
                isWaitingForCi={isWaitingForCi}
              />
              <SteeringBar
                chatId={chatId}
                environmentId={environmentId}
                environmentStatus={effectiveEnvironmentStatus}
                executionId={executionId}
                executionStatus={execution?.status}
                onWake={handleResume}
              />
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
