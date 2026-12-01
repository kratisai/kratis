import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { extendPreview, stopPreview } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'

describe('activity-store preview lifecycle', () => {
  const fetchMock = vi.fn()
  let capturedRequests: Array<{ init: RequestInit; url: string }> = []

  beforeEach(() => {
    useAuthStore.setState({ accessToken: 'preview-token' })
    capturedRequests = []
    fetchMock.mockReset()
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      capturedRequests.push({ init: init ?? {}, url })
      return Promise.resolve(new Response(null, { status: 204 }))
    })
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('extends a preview through the execution preview endpoint', async () => {
    await extendPreview('exec-1', 3000)

    expect(capturedRequests).toHaveLength(1)
    expect(capturedRequests[0].url).toBe('/api/v1/executions/exec-1/previews/3000/extend')
    expect(capturedRequests[0].init.method).toBe('POST')
    expect(capturedRequests[0].init.headers).toMatchObject({ Authorization: 'Bearer preview-token' })
  })

  it('stops a preview through the execution preview endpoint', async () => {
    await stopPreview('exec-1', 4173)

    expect(capturedRequests).toHaveLength(1)
    expect(capturedRequests[0].url).toBe('/api/v1/executions/exec-1/previews/4173/stop')
    expect(capturedRequests[0].init.method).toBe('POST')
  })
})
