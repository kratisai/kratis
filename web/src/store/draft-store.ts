import { create } from 'zustand'

interface DraftState {
  clearAll: () => void
  drafts: Record<string, string>
  setDraft: (key: string, value: string) => void
}

export const useDraftStore = create<DraftState>()((set) => ({
  clearAll: () => set({ drafts: {} }),
  drafts: {},
  setDraft: (key, value) =>
    set((state) => {
      if (value === '') {
        if (!(key in state.drafts)) return state
        const drafts = { ...state.drafts }
        delete drafts[key]
        return { drafts }
      }
      if (state.drafts[key] === value) return state
      return { drafts: { ...state.drafts, [key]: value } }
    }),
}))

export const draftKeys = {
  askComposer: 'ask:composer',
  askFluent: (templateId: string) => `ask:fluent:${templateId}`,
  askTemplate: 'ask:template',
  chatComposer: (chatId: string) => `chat:composer:${chatId}`,
  diffComment: (executionId: string, path: string, line: number, side?: 'new' | 'old') =>
    `diff:comment:${executionId}:${path}:${line}:${side ?? 'new'}`,
  diffCommentEdit: (executionId: string, commentId: string) =>
    `diff:comment-edit:${executionId}:${commentId}`,
  hitlFeedback: (executionId: string, actionId: string) =>
    `hitl:feedback:${executionId}:${actionId}`,
  steering: (executionId: string) => `steering:${executionId}`,
}
