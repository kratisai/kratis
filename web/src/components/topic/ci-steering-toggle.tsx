import { Bot, BotOff } from 'lucide-react'
import { toast } from 'sonner'

import { Button } from '@/components/ui/button'
import { useChatCiSteering, useUpdateChatCiSteering } from '@/hooks/use-chats'
import { cn } from '@/lib/utils'
import { useAuthStore } from '@/store/auth-store'

interface CiSteeringToggleProps {
  chatId: string
  disabled?: boolean
}

/**
 * Topic-scoped switch that wakes the sandbox and steers the agent automatically when CI
 * checks fail on the topic's open pull request.
 */
export function CiSteeringToggle({ chatId, disabled }: CiSteeringToggleProps) {
  const teamId = useAuthStore((state) => state.currentTeamId)
  const autoSteerCiFailures = useChatCiSteering(chatId)
  const updateCiSteering = useUpdateChatCiSteering(teamId)

  const handleToggle = () => {
    updateCiSteering.mutate(
      { autoSteerCiFailures: !autoSteerCiFailures, chatId },
      { onError: () => toast.error('Failed to update CI steering mode') },
    )
  }

  return (
    <Button
      aria-label="Automatically investigate CI failures in this topic"
      aria-pressed={autoSteerCiFailures}
      className={cn(
        'h-7 gap-1.5 text-xs',
        autoSteerCiFailures
          ? 'border-sky-500/60 bg-sky-50 text-sky-700 dark:bg-sky-950/30 dark:text-sky-300'
          : 'text-muted-foreground hover:text-foreground',
      )}
      disabled={disabled || updateCiSteering.isPending}
      onClick={handleToggle}
      size="sm"
      title="Automatically investigate CI failures in this topic"
      type="button"
      variant="outline"
    >
      {autoSteerCiFailures ? <Bot className="h-3.5 w-3.5" /> : <BotOff className="h-3.5 w-3.5" />}
      Auto CI
    </Button>
  )
}
