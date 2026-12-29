import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import { TeamSkillsPanel } from '@/components/settings/team-skills-panel'
import { useAuthStore } from '@/store/auth-store'
import '@/index.css'

const TEAM_ID = 'team-e2e'
const USER = { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' }

useAuthStore.getState().login(USER, 'e2e-access-token', 'e2e-refresh-token', 3600)
useAuthStore.getState().setCurrentTeamId(TEAM_ID)

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false },
  },
})

function Fixture() {
  return (
    <QueryClientProvider client={queryClient}>
      <TeamSkillsPanel />
    </QueryClientProvider>
  )
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <Fixture />
  </StrictMode>,
)
