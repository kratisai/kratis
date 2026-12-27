import { useCallback } from 'react'

import { useDraftStore } from '@/store/draft-store'

export function useDraft(key: string): readonly [string, (value: string) => void] {
  const value = useDraftStore((state) => state.drafts[key] ?? '')

  const setValue = useCallback(
    (nextValue: string) => useDraftStore.getState().setDraft(key, nextValue),
    [key],
  )

  return [value, setValue] as const
}
