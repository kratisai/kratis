import { Link, useMatchRoute, useRouterState } from '@tanstack/react-router'
import {
  Archive,
  BarChart3,
  BookOpen,
  CircleX,
  GitBranch,
  History,
  MessageSquare,
  RotateCcw,
  Settings,
  User,
  Users,
} from 'lucide-react'
import { useState } from 'react'

import type { ChatDto, TopicStatus } from '@/lib/chat-api'

import { Button } from '@/components/ui/button'
import { ScrollArea } from '@/components/ui/scroll-area'
import { Separator } from '@/components/ui/separator'
import { useArchiveChat, useChats, useUnarchiveChat } from '@/hooks/use-chats'
import { cn } from '@/lib/utils'
import { useAuthStore } from '@/store/auth-store'

import { WikiSidebarSection } from './wiki-sidebar-section'

const STALE_TOPIC_MS = 7 * 24 * 60 * 60 * 1000

type TopicUrl =
  | { params: { docId: string; id: string }; search: undefined; to: '/chats/$id/canvas/$docId' }
  | {
      params: { executionId: string; id: string }
      search: undefined | { tab: 'changes' }
      to: '/chats/$id/executions/$executionId'
    }
  | { params: { id: string }; search: undefined; to: '/chats/$id' }

export function topicUrl(chat: ChatDto): TopicUrl {
  if (chat.lastActivityType === 'EXECUTION' && chat.lastActivityTargetId) {
    return {
      params: { executionId: chat.lastActivityTargetId, id: chat.id },
      search: chat.status === 'Ready to publish' ? { tab: 'changes' } : undefined,
      to: '/chats/$id/executions/$executionId',
    }
  }
  if (chat.lastActivityType === 'CANVAS' && chat.lastActivityTargetId) {
    return {
      params: { docId: chat.lastActivityTargetId, id: chat.id },
      search: undefined,
      to: '/chats/$id/canvas/$docId',
    }
  }
  return { params: { id: chat.id }, search: undefined, to: '/chats/$id' }
}

const STATUS_STYLES: Record<TopicStatus, string> = {
  Blocked: 'text-amber-400',
  Idle: 'text-yellow-400',
  'MR merged': 'text-blue-400',
  'MR pushed': 'text-emerald-400',
  Planning: 'text-purple-400',
  'Ready to publish': 'text-amber-400',
  working: 'text-zinc-800 font-semibold dark:text-white',
}

interface TopicStatusLabelProps {
  lastActivityAt?: null | string
  status?: TopicStatus
}

function formatLastActivity(timestamp: number): string {
  return new Date(timestamp).toLocaleDateString(undefined, {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
  })
}

function topicActivityTimestamp(chat: ChatDto): number {
  return chat.lastActivityAt ? new Date(chat.lastActivityAt).getTime() : 0
}

function TopicStatusLabel({ lastActivityAt, status }: TopicStatusLabelProps) {
  const lastActivity = lastActivityAt ? new Date(lastActivityAt).getTime() : Number.NaN
  const inactive = Number.isFinite(lastActivity) && Date.now() - lastActivity > STALE_TOPIC_MS

  if (inactive) {
    return (
      <span className="block truncate text-[10px] leading-tight text-gray-500">
        {formatLastActivity(lastActivity)}
      </span>
    )
  }

  if (!status) {
    return null
  }

  return (
    <span className={cn('block truncate text-[10px] leading-tight', STATUS_STYLES[status])}>
      {status}
    </span>
  )
}

const navItems = [
  { icon: MessageSquare, label: 'Ask Kratis', to: '/ask' as const },
  { icon: GitBranch, label: 'Repos', to: '/repos' as const },
  { icon: BookOpen, label: 'Wiki', to: '/wiki' as const },
  { icon: BarChart3, label: 'Usage', to: '/usage' as const },
]

interface SidebarNavProps {
  className?: string
  onClose?: () => void
  showLabels?: boolean
}

export function SidebarNav({ className, onClose, showLabels = true }: SidebarNavProps) {
  const currentTeamId = useAuthStore((state) => state.currentTeamId)
  const [filter, setFilter] = useState<'all' | 'mine'>('mine')
  const [status, setStatus] = useState<'active' | 'archived'>('active')
  const matchRoute = useMatchRoute()
  const onWikiRoute = useRouterState({
    select: (state) => state.location.pathname.startsWith('/wiki'),
  })

  const { data: chats = [] } = useChats(currentTeamId, filter, status)
  const archiveChat = useArchiveChat(currentTeamId)
  const unarchiveChat = useUnarchiveChat(currentTeamId)

  const handleChatClick = () => {
    onClose?.()
  }

  const toggleFilter = () => {
    setFilter((prev) => (prev === 'mine' ? 'all' : 'mine'))
  }

  return (
    <div className={cn('flex min-h-0 flex-1 flex-col', className)}>
      <nav className="flex min-h-0 flex-1 flex-col space-y-1 overflow-hidden p-2">
        {navItems.map((item) => {
          const isActive =
            item.to === '/wiki' ? onWikiRoute : !!matchRoute({ fuzzy: true, to: item.to })
          const isExpandedWiki = showLabels && item.to === '/wiki' && onWikiRoute
          return (
            <div className={cn(isExpandedWiki && 'flex min-h-0 flex-1 flex-col')} key={item.to}>
              <Link
                className={cn(
                  'flex w-full shrink-0 items-center gap-3 rounded-md px-3 py-2 text-sm font-medium transition-colors',
                  isActive
                    ? 'bg-secondary text-secondary-foreground'
                    : 'text-muted-foreground hover:bg-accent hover:text-accent-foreground',
                  !showLabels && 'justify-center px-2',
                )}
                onClick={onClose}
                to={item.to}
              >
                <item.icon className="h-4 w-4 shrink-0" />
                {showLabels && <span>{item.label}</span>}
              </Link>
              {isExpandedWiki && (
                <ScrollArea className="min-h-0 flex-1">
                  <WikiSidebarSection onClose={onClose} />
                </ScrollArea>
              )}
            </div>
          )
        })}

        {showLabels && !onWikiRoute && (
          <>
            <Separator className="bg-sidebar-border my-4" />
            <div className="text-muted-foreground flex items-center justify-between px-2 py-1 text-xs">
              <div className="flex items-center gap-2">
                <History className="h-3 w-3" />
                <span>{status === 'active' ? 'Topics' : 'Archived Chats'}</span>
              </div>
              <div className="flex items-center gap-1">
                <Button
                  aria-label={
                    status === 'active' ? 'Switch to archived chats' : 'Switch to active chats'
                  }
                  className={cn(
                    'h-5 w-5 p-0',
                    status === 'archived' && 'bg-secondary text-secondary-foreground',
                  )}
                  onClick={() => setStatus((prev) => (prev === 'active' ? 'archived' : 'active'))}
                  size="icon"
                  title={status === 'active' ? 'View Archived Chats' : 'View Active Chats'}
                  variant="ghost"
                >
                  <Archive className="h-3 w-3" />
                </Button>
                {status === 'active' && (
                  <Button
                    aria-label="Toggle topic filter"
                    className="h-5 w-5 p-0"
                    onClick={toggleFilter}
                    size="icon"
                    variant="ghost"
                  >
                    {filter === 'mine' ? (
                      <User className="h-3 w-3" />
                    ) : (
                      <Users className="h-3 w-3" />
                    )}
                  </Button>
                )}
              </div>
            </div>
            <ScrollArea className="min-h-0 flex-1">
              {[...chats]
                .sort((a, b) => topicActivityTimestamp(b) - topicActivityTimestamp(a))
                .slice(0, 20)
                .map((chat) => {
                  const isActive = !!matchRoute({
                    fuzzy: true,
                    params: { id: chat.id },
                    to: '/chats/$id',
                  })
                  const topicTarget = topicUrl(chat)
                  return (
                    <div
                      className={cn(
                        'group relative flex w-full items-start rounded-md px-3 py-2 text-sm font-medium transition-colors',
                        isActive
                          ? 'bg-secondary text-secondary-foreground'
                          : 'text-muted-foreground hover:bg-sidebar-accent hover:text-foreground',
                      )}
                      key={chat.id}
                    >
                      <Link
                        className="min-w-0 flex-1 py-0.5 leading-snug break-words whitespace-normal"
                        onClick={handleChatClick}
                        params={topicTarget.params}
                        search={topicTarget.search}
                        to={topicTarget.to}
                      >
                        <span className="block">{chat.title}</span>
                        <TopicStatusLabel
                          lastActivityAt={chat.lastActivityAt}
                          status={chat.status}
                        />
                      </Link>
                      <Button
                        aria-label={status === 'active' ? 'Archive chat' : 'Unarchive chat'}
                        className={cn(
                          'pointer-events-none absolute top-1.5 right-1.5 h-6 w-6 shrink-0 opacity-0 transition-opacity group-hover:pointer-events-auto group-hover:opacity-100 focus-visible:pointer-events-auto focus-visible:opacity-100',
                          isActive
                            ? 'text-secondary-foreground/70 hover:bg-secondary-foreground/10 hover:text-secondary-foreground'
                            : 'text-muted-foreground hover:bg-sidebar-accent hover:text-foreground',
                        )}
                        onClick={(e) => {
                          e.preventDefault()
                          e.stopPropagation()
                          if (status === 'active') {
                            archiveChat.mutate(chat.id)
                          } else {
                            unarchiveChat.mutate(chat.id)
                          }
                        }}
                        size="icon"
                        title={status === 'active' ? 'Archive chat' : 'Unarchive chat'}
                        variant="ghost"
                      >
                        {status === 'active' ? (
                          <CircleX className="h-3.5 w-3.5" color={'red'} />
                        ) : (
                          <RotateCcw className="h-3.5 w-3.5" />
                        )}
                      </Button>
                    </div>
                  )
                })}
            </ScrollArea>
          </>
        )}
      </nav>

      {/* Footer */}
      <div className="border-sidebar-border border-t p-2">
        <Link
          className={cn(
            'flex w-full items-center gap-3 rounded-md px-3 py-2 text-sm font-medium transition-colors',
            matchRoute({ to: '/settings' })
              ? 'bg-secondary text-secondary-foreground'
              : 'text-muted-foreground hover:bg-accent hover:text-accent-foreground',
            !showLabels && 'justify-center px-2',
          )}
          onClick={onClose}
          to="/settings"
        >
          <Settings className="h-4 w-4 shrink-0" />
          {showLabels && <span>Settings</span>}
        </Link>
      </div>
    </div>
  )
}
