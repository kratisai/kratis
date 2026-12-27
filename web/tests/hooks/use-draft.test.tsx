import { act, renderHook } from '@testing-library/react'
import { beforeEach, describe, expect, it } from 'vitest'

import { useDraft } from '@/hooks/use-draft'
import { draftKeys, useDraftStore } from '@/store/draft-store'

const key = draftKeys.chatComposer('test')

describe('useDraft', () => {
  beforeEach(() => {
    useDraftStore.setState({ drafts: {} })
  })

  it('returns an empty string for an unset key', () => {
    const { result } = renderHook(() => useDraft(key))

    expect(result.current[0]).toBe('')
  })

  it('shows a set value to another useDraft call with the same key', () => {
    const { result } = renderHook(() => ({
      first: useDraft(key),
      second: useDraft(key),
    }))

    act(() => {
      result.current.first[1]('hello')
    })

    expect(result.current.first[0]).toBe('hello')
    expect(result.current.second[0]).toBe('hello')
  })

  it('removes the key when set to an empty string', () => {
    const { result } = renderHook(() => useDraft(key))

    act(() => {
      result.current[1]('hello')
    })
    act(() => {
      result.current[1]('')
    })

    expect(result.current[0]).toBe('')
    expect(useDraftStore.getState().drafts).not.toHaveProperty(key)
  })

  it('keeps a value set before a remount', () => {
    const first = renderHook(() => useDraft(key))

    act(() => {
      first.result.current[1]('persisted in memory')
    })
    first.unmount()

    const second = renderHook(() => useDraft(key))
    expect(second.result.current[0]).toBe('persisted in memory')
  })
})
