import { useNavigate } from '@tanstack/react-router'
import { toast } from 'sonner'

import { useCreateChat } from '@/hooks/use-chats'
import { useAuthStore } from '@/store/auth-store'
import { useChatStore } from '@/store/chat-store'
import { useUIStore } from '@/store/ui-store'

export function useStartChat() {
  const navigate = useNavigate()
  const createChat = useCreateChat()
  const currentTeamId = useAuthStore((state) => state.currentTeamId)
  const selectedProviderId = useUIStore((state) => state.selectedProviderId)
  const selectedModelName = useUIStore((state) => state.selectedModelName)

  const startChat = async (message: string): Promise<boolean> => {
    if (!message.trim()) return false

    if (!currentTeamId) {
      toast.error('No team selected')
      return false
    }
    if (!selectedProviderId) {
      toast.error('No model provider selected')
      return false
    }
    if (!selectedModelName) {
      toast.error('No model selected')
      return false
    }

    try {
      const data = await createChat.mutateAsync({
        message: message.trim(),
        modelName: selectedModelName,
        providerId: selectedProviderId,
        teamId: currentTeamId,
      })
      useChatStore.getState().markSending(data.id)
      void navigate({ params: { id: data.id } as never, to: '/chats/$id' })
      return true
    } catch (err) {
      toast.error((err instanceof Error && err.message) || 'Failed to start chat')
      return false
    }
  }

  return {
    isCreating: createChat.isPending,
    startChat,
  }
}
