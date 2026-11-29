import { describe, expect, it } from 'vitest'

import { routerBasepath } from '@/lib/router-basepath'

describe('routerBasepath', () => {
  it('keeps the origin root', () => {
    expect(routerBasepath('/')).toBe('/')
    expect(routerBasepath('')).toBe('/')
  })

  it('strips the trailing slash from a preview base', () => {
    expect(routerBasepath('/preview/env-1/4173/')).toBe('/preview/env-1/4173')
    expect(routerBasepath('/preview/env-1/4173///')).toBe('/preview/env-1/4173')
  })

  it('accepts a base without a trailing slash', () => {
    expect(routerBasepath('/preview/env-1/4173')).toBe('/preview/env-1/4173')
  })

  it('falls back to the origin root for a non-path base', () => {
    expect(routerBasepath('https://cdn.example.com/app/')).toBe('/')
  })
})
