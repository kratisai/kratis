import { describe, expect, it } from 'vitest'

import type { RepositoryDto } from '@/types/auth-types'

import {
  filterRepositories,
  isFilterActive,
  sortRepositories,
  STATUS_FILTER_OPTIONS,
} from '@/lib/repo-list'

import { createMockRepository } from '../support/test-factories'

const processing = createMockRepository({
  id: 'repo-processing',
  ingestionStatus: 'PROCESSING',
  lastIngestedAt: '2024-01-04T00:00:00Z',
  name: 'Zeta',
  url: 'https://github.com/user/zeta.git',
})
const queued = createMockRepository({
  id: 'repo-queued',
  ingestionStatus: 'QUEUED',
  lastIngestedAt: '2024-01-03T00:00:00Z',
  name: 'alpha',
  url: 'https://github.com/user/alpha.git',
})
const failed = createMockRepository({
  id: 'repo-failed',
  ingestionStatus: 'FAILED',
  lastIngestedAt: '2024-01-02T00:00:00Z',
  name: 'Beta',
  url: 'https://github.com/user/beta.git',
})
const success = createMockRepository({
  id: 'repo-success',
  ingestionStatus: 'SUCCESS',
  lastIngestedAt: '2024-01-01T00:00:00Z',
  name: 'gamma',
  url: 'https://github.com/user/gamma.git',
})
const neverIngested = createMockRepository({
  id: 'repo-never',
  ingestionStatus: null,
  name: 'Delta',
  url: 'https://github.com/user/delta.git',
})
const undefinedStatus = createMockRepository({
  id: 'repo-undefined',
  name: 'epsilon',
  url: 'https://github.com/user/epsilon.git',
})

const repositories: RepositoryDto[] = [
  processing,
  queued,
  failed,
  success,
  neverIngested,
  undefinedStatus,
]

function names(repos: RepositoryDto[]): string[] {
  return repos.map((repo) => repo.name)
}

describe('filterRepositories', () => {
  it.each([
    ['PROCESSING', ['Zeta']],
    ['QUEUED', ['alpha']],
    ['FAILED', ['Beta']],
    ['SUCCESS', ['gamma']],
  ] as const)('keeps only %s repositories', (statusFilter, expected) => {
    expect(names(filterRepositories(repositories, { search: '', statusFilter }))).toEqual(expected)
  })

  it('matches both null and omitted ingestion status for NOT_INGESTED', () => {
    expect(
      names(filterRepositories(repositories, { search: '', statusFilter: 'NOT_INGESTED' })),
    ).toEqual(['Delta', 'epsilon'])
  })

  it('returns every repository for ALL', () => {
    expect(filterRepositories(repositories, { search: '', statusFilter: 'ALL' })).toHaveLength(
      repositories.length,
    )
  })

  it('matches a case-insensitive, trimmed search across name and URL', () => {
    expect(
      names(filterRepositories(repositories, { search: '  GAMMA ', statusFilter: 'ALL' })),
    ).toEqual(['gamma'])
    expect(
      names(filterRepositories(repositories, { search: 'user/beta.git', statusFilter: 'ALL' })),
    ).toEqual(['Beta'])
  })

  it('combines the search and status filter', () => {
    expect(
      names(filterRepositories(repositories, { search: 'user/zeta', statusFilter: 'PROCESSING' })),
    ).toEqual(['Zeta'])
    expect(
      filterRepositories(repositories, { search: 'user/zeta', statusFilter: 'FAILED' }),
    ).toEqual([])
  })

  it('exposes every status option plus all and not-ingested', () => {
    expect(STATUS_FILTER_OPTIONS.map((option) => option.value)).toEqual([
      'ALL',
      'PROCESSING',
      'QUEUED',
      'FAILED',
      'SUCCESS',
      'NOT_INGESTED',
    ])
  })
})

describe('isFilterActive', () => {
  it('is inactive for empty search and ALL status', () => {
    expect(isFilterActive({ search: '   ', statusFilter: 'ALL' })).toBe(false)
  })

  it('is active when search or status differs from the defaults', () => {
    expect(isFilterActive({ search: 'api', statusFilter: 'ALL' })).toBe(true)
    expect(isFilterActive({ search: '', statusFilter: 'FAILED' })).toBe(true)
  })
})

describe('sortRepositories', () => {
  it('sorts by name ascending and descending case-insensitively', () => {
    expect(
      names(sortRepositories(repositories, { sortDirection: 'asc', sortField: 'name' })),
    ).toEqual(['alpha', 'Beta', 'Delta', 'epsilon', 'gamma', 'Zeta'])
    expect(
      names(sortRepositories(repositories, { sortDirection: 'desc', sortField: 'name' })),
    ).toEqual(['Zeta', 'gamma', 'epsilon', 'Delta', 'Beta', 'alpha'])
  })

  it('sorts by status urgency, with active work first', () => {
    expect(
      names(sortRepositories(repositories, { sortDirection: 'asc', sortField: 'status' })),
    ).toEqual(['Zeta', 'alpha', 'Beta', 'gamma', 'Delta', 'epsilon'])
  })

  it('reverses the status urgency order when descending', () => {
    expect(
      names(sortRepositories(repositories, { sortDirection: 'desc', sortField: 'status' })),
    ).toEqual(['Delta', 'epsilon', 'gamma', 'Beta', 'alpha', 'Zeta'])
  })

  it('sorts by last ingestion date and keeps never-ingested repos last in both directions', () => {
    expect(
      names(sortRepositories(repositories, { sortDirection: 'asc', sortField: 'lastIngested' })),
    ).toEqual(['gamma', 'Beta', 'alpha', 'Zeta', 'Delta', 'epsilon'])
    expect(
      names(sortRepositories(repositories, { sortDirection: 'desc', sortField: 'lastIngested' })),
    ).toEqual(['Zeta', 'alpha', 'Beta', 'gamma', 'Delta', 'epsilon'])
  })

  it('does not mutate the input array', () => {
    const original = [...repositories]
    sortRepositories(repositories, { sortDirection: 'desc', sortField: 'name' })
    expect(repositories).toEqual(original)
  })
})
