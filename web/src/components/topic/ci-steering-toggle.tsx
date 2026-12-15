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

const AUTO_CI_LABEL =
  'Auto CI: publish the pull request when a turn settles, rebase when needed, and steer the agent until the checks pass'

/**
 * Topic-scoped switch for Auto CI: publishes or updates the topic's pull request when an agent
 * turn settles, rebases onto the target branch when required, and steers the agent when the
 * pull request checks fail.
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
      aria-label={AUTO_CI_LABEL}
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
      title={AUTO_CI_LABEL}
      type="button"
      variant="outline"
    >
      {autoSteerCiFailures ? <Bot className="h-3.5 w-3.5" /> : <BotOff className="h-3.5 w-3.5" />}
      Auto CI
    </Button>
  )
}
