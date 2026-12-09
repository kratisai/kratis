import { useNavigate, useParams, useRouterState, useSearch } from '@tanstack/react-router'
import {
  Activity as ActivityIcon,
  Bot,
  Check,
  ChevronDown,
  FileText,
  GitCompare,
  MessageSquare,
  Moon,
  ShieldCheck,
} from 'lucide-react'
import { useEffect } from 'react'
import { toast } from 'sonner'

import type { ExecutionDisplayStatus } from '@/lib/execution-api'
import type { CanvasDocument } from '@/types/canvas-types'

import { AgentBrandIcon } from '@/components/session/agent-brand-icon'
import { harnessDisplayName } from '@/components/session/execution-harness-badge'
import { Button } from '@/components/ui/button'
import {
  DropdownMenu,
  DropdownMenuCheckboxItem,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu'
import {
  useChatCiSteering,
  useChatPermissions,
  useUpdateChatCiSteering,
  useUpdateChatPermissions,
} from '@/hooks/use-chats'
import { useChatExecutions } from '@/hooks/use-executions'
import { executionDisplayStatus } from '@/lib/execution-api'
import { cn } from '@/lib/utils'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'

const EMPTY_CANVASES: CanvasDocument[] = []
const EMPTY_UNREAD: string[] = []

export function MobileTopicSelector() {
  const navigate = useNavigate()
  const isOnChatRoute = useRouterState({
    select: (state) => state.location.pathname.startsWith('/chats/'),
  })
  const params = useParams({ strict: false })
  const search: { tab?: string } = useSearch({ strict: false })

  const chatId = isOnChatRoute ? (params.id ?? null) : null
  const docId = isOnChatRoute ? params.docId : undefined
  const executionId = isOnChatRoute ? params.executionId : undefined

  const canvases = useCanvasStore((state) =>
    chatId ? (state.canvases[chatId] ?? EMPTY_CANVASES) : EMPTY_CANVASES,
  )
  const unreadDocIds = useCanvasStore((state) =>
    chatId ? (state.unreadCanvasDocIds[chatId] ?? EMPTY_UNREAD) : EMPTY_UNREAD,
  )
  const clearCanvasActivity = useCanvasStore((state) => state.clearCanvasActivity)

  useEffect(() => {
    if (chatId && docId && unreadDocIds.includes(docId)) {
      clearCanvasActivity(chatId, docId)
    }
  }, [chatId, clearCanvasActivity, docId, unreadDocIds])

  const { data: executions = [] } = useChatExecutions(chatId)

  const teamId = useAuthStore((state) => state.currentTeamId)
  const allowAllPermissions = useChatPermissions(chatId)
  const updatePermissions = useUpdateChatPermissions(teamId)
  const autoSteerCiFailures = useChatCiSteering(chatId)
  const updateCiSteering = useUpdateChatCiSteering(teamId)

  const handleToggleAllowAll = (checked: boolean) => {
    if (!chatId) return
    updatePermissions.mutate(
      { allowAllPermissions: checked, chatId },
      { onError: () => toast.error('Failed to update permission mode') },
    )
  }

  const handleToggleCiSteering = (checked: boolean) => {
    if (!chatId) return
    updateCiSteering.mutate(
      { autoSteerCiFailures: checked, chatId },
      { onError: () => toast.error('Failed to update CI steering mode') },
    )
  }

  if (!isOnChatRoute || !chatId) {
    return null
  }

  const activeDoc = canvases.find((d) => d.documentId === docId)
  const activeExecutionIndex = executions.findIndex((e) => e.id === executionId)
  const hasUnread = docId ? unreadDocIds.some((id) => id !== docId) : unreadDocIds.length > 0

  // Derive active label for mobile trigger
  let activeLabel = 'Design & Plan'
  let ActiveIcon = MessageSquare

  if (executionId) {
    const runNum = activeExecutionIndex >= 0 ? activeExecutionIndex + 1 : 1
    if (search.tab === 'changes') {
      activeLabel = `Run ${runNum} · Changes`
      ActiveIcon = GitCompare
    } else {
      activeLabel = `Run ${runNum} · Logs`
      ActiveIcon = ActivityIcon
    }
  } else if (docId && activeDoc) {
    activeLabel = activeDoc.title
    ActiveIcon = FileText
  }

  const orderedExecutions = executions
    .map((exec, idx) => ({ ...exec, runNumber: idx + 1 }))
    .reverse()

  const navigateToChat = () => {
    void navigate({
      params: { id: chatId },
      state: { explicitChat: true },
      to: '/chats/$id',
    })
  }

  const navigateToDoc = (targetDocId: string) => {
    if (chatId) {
      clearCanvasActivity(chatId, targetDocId)
    }
    void navigate({
      params: { docId: targetDocId, id: chatId },
      to: '/chats/$id/canvas/$docId',
    })
  }

  const navigateToExecution = (targetExecId: string, tab: 'activity' | 'changes') => {
    void navigate({
      params: { executionId: targetExecId, id: chatId },
      search: tab === 'changes' ? { tab: 'changes' } : {},
      to: '/chats/$id/executions/$executionId',
    })
  }

  return (
    <div className="flex items-center md:hidden" data-testid="mobile-topic-selector">
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button
            aria-label="Topic navigation menu"
            className="hover:bg-accent/80 flex h-8 max-w-[170px] items-center gap-1.5 px-2 text-xs font-semibold sm:max-w-[240px]"
            size="sm"
            variant="ghost"
          >
            <ActiveIcon className="text-primary h-3.5 w-3.5 shrink-0" />
            <span className="truncate">{activeLabel}</span>
            {hasUnread && (
              <span
                className="relative flex h-2 w-2 shrink-0"
                data-testid="mobile-canvas-pulse-indicator"
              >
                <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-emerald-400 opacity-75" />
                <span className="relative inline-flex h-2 w-2 rounded-full bg-emerald-500" />
              </span>
            )}
            <ChevronDown className="h-3 w-3 shrink-0 opacity-60" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="start" className="max-h-[80vh] w-64 overflow-y-auto">
          {/* Design & Plan Group */}
          <DropdownMenuLabel className="text-muted-foreground text-[10px] font-semibold tracking-wider uppercase">
            Design & Plan
          </DropdownMenuLabel>
          <DropdownMenuItem onClick={navigateToChat}>
            <MessageSquare className="text-primary mr-2 h-3.5 w-3.5" />
            <span className="flex-1 truncate">Chat Conversation</span>
            {!executionId && !docId && <Check className="text-primary ml-1 h-3.5 w-3.5 shrink-0" />}
          </DropdownMenuItem>

          {canvases.map((doc) => {
            const isUnread = unreadDocIds.includes(doc.documentId)
            return (
              <DropdownMenuItem key={doc.documentId} onClick={() => navigateToDoc(doc.documentId)}>
                <FileText className="text-primary mr-2 h-3.5 w-3.5" />
                <span className="flex-1 truncate">{doc.title}</span>
                {isUnread && (
                  <span
                    className="ml-1 rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[10px] font-semibold text-emerald-600 dark:text-emerald-400"
                    data-testid={`mobile-canvas-unread-badge-${doc.documentId}`}
                  >
                    updated
                  </span>
                )}
                {docId === doc.documentId && (
                  <Check className="text-primary ml-1 h-3.5 w-3.5 shrink-0" />
                )}
              </DropdownMenuItem>
            )
          })}

          {/* Executions Group (ordered backwards: most recent first) */}
          {orderedExecutions.length > 0 && (
            <>
              <DropdownMenuSeparator />
              <DropdownMenuLabel className="text-muted-foreground text-[10px] font-semibold tracking-wider uppercase">
                Executions ({orderedExecutions.length})
              </DropdownMenuLabel>
              {orderedExecutions.map((exec) => {
                const isCurrentExec = executionId === exec.id
                return (
                  <div className="py-1" key={exec.id}>
                    <div className="text-muted-foreground flex items-center justify-between px-2 py-0.5 text-[11px] font-medium">
                      <span className="flex items-center gap-1.5">
                        <ExecutionStatusDot status={executionDisplayStatus(exec)} />
                        Run {exec.runNumber}
                      </span>
                      <span className="flex items-center gap-1 font-mono text-[10px] opacity-80">
                        <AgentBrandIcon className="h-2.5 w-2.5" harness={exec.harness} />
                        <span>{harnessDisplayName(exec.harness ?? '')}</span>
                      </span>
                    </div>
                    <div className="space-y-0.5 pl-3">
                      <DropdownMenuItem
                        className="h-7 text-xs"
                        onClick={() => navigateToExecution(exec.id, 'activity')}
                      >
                        <ActivityIcon className="mr-2 h-3 w-3" />
                        <span className="flex-1">Activity Log</span>
                        {isCurrentExec && search.tab !== 'changes' && (
                          <Check className="text-primary ml-1 h-3.5 w-3.5 shrink-0" />
                        )}
                      </DropdownMenuItem>
                      <DropdownMenuItem
                        className="h-7 text-xs"
                        onClick={() => navigateToExecution(exec.id, 'changes')}
                      >
                        <GitCompare className="mr-2 h-3 w-3" />
                        <span className="flex-1">Changes</span>
                        {isCurrentExec && search.tab === 'changes' && (
                          <Check className="text-primary ml-1 h-3.5 w-3.5 shrink-0" />
                        )}
                      </DropdownMenuItem>
                    </div>
                  </div>
                )
              })}
            </>
          )}

          <DropdownMenuSeparator />
          <DropdownMenuCheckboxItem
            checked={allowAllPermissions}
            className="text-xs"
            disabled={updatePermissions.isPending}
            onCheckedChange={handleToggleAllowAll}
            onSelect={(event) => event.preventDefault()}
          >
            <ShieldCheck className="text-primary mr-2 h-3.5 w-3.5" />
            Auto approve permission requests
          </DropdownMenuCheckboxItem>
          <DropdownMenuCheckboxItem
            checked={autoSteerCiFailures}
            className="text-xs"
            disabled={updateCiSteering.isPending}
            onCheckedChange={handleToggleCiSteering}
            onSelect={(event) => event.preventDefault()}
          >
            <Bot className="text-primary mr-2 h-3.5 w-3.5" />
            Auto-steer on CI failures
          </DropdownMenuCheckboxItem>
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  )
}

function ExecutionStatusDot({ status }: { status: ExecutionDisplayStatus }) {
  if (status === 'SLEEPING') {
    return (
      <Moon
        aria-label="Asleep"
        className="h-3 w-3 shrink-0 text-indigo-500"
        data-testid="mobile-execution-sleeping-icon"
      />
    )
  }
  const dotColor = status === 'RUNNING' ? 'bg-emerald-500 animate-pulse' : 'bg-emerald-600'
  return <span className={cn('h-1.5 w-1.5 shrink-0 rounded-full', dotColor)} />
}
