import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import type { ElicitationActivity } from '@/types/execution-activity-types'

import { ActivityElicitation } from '@/components/session/activities/activity-elicitation'
import { useActivityStore } from '@/store/activity-store'
import '@/index.css'

const activity: ElicitationActivity = {
  actionId: 'visual-1',
  collapsed: false,
  executionId: 'exec-visual',
  form: {
    properties: {
      decision: {
        oneOf: [
          { const: 'post', title: 'Post the reply' },
          { const: 'fix', title: 'Apply the fix locally' },
          { const: 'stop', title: 'Do nothing' },
        ],
        title: 'How should the agent proceed?',
        type: 'string',
      },
      evidence: {
        description: 'File, line, and test evidence',
        title: 'Evidence reviewed',
        type: 'string',
      },
      guidance: { title: 'Additional guidance', type: 'string' },
    },
    required: ['decision', 'evidence'],
    type: 'object',
  },
  id: 'activity-visual',
  message: 'PR feedback: The reviewer asked for a null check.',
  questions: [
    {
      id: 'decision',
      options: [
        { id: 'post', kind: 'decision', label: 'Post the reply' },
        { id: 'fix', kind: 'decision', label: 'Apply the fix locally' },
        { id: 'stop', kind: 'decision', label: 'Do nothing' },
      ],
      required: true,
      title: 'How should the agent proceed?',
    },
    {
      id: 'evidence',
      options: [
        { id: 'tests', kind: 'decision', label: 'Tests confirm it' },
        { id: 'stale', kind: 'decision', label: 'The feedback is stale' },
      ],
      required: true,
      title: 'Evidence reviewed',
    },
  ],
  startedAt: '2026-01-01T00:00:00Z',
  state: 'pending_approval',
  type: 'elicitation',
}

useActivityStore.setState({ resolveHitl: async () => undefined })
const client = new QueryClient()
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={client}>
      <ActivityElicitation activity={activity} executionId="exec-visual" />
    </QueryClientProvider>
  </StrictMode>,
)
