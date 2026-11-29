import type { IngestionStatus, RepositoryDto } from '@/types/auth-types'

export interface RepositoryFilterState {
  search: string
  statusFilter: RepositoryStatusFilter
}
export type RepositorySortDirection = 'asc' | 'desc'
export type RepositorySortField = 'lastIngested' | 'name' | 'status'

export interface RepositorySortState {
  sortDirection: RepositorySortDirection
  sortField: RepositorySortField
}

export type RepositoryStatusFilter = 'ALL' | 'NOT_INGESTED' | IngestionStatus

export const STATUS_FILTER_OPTIONS: Array<{
  label: string
  value: RepositoryStatusFilter
}> = [
  { label: 'All statuses', value: 'ALL' },
  { label: 'Processing', value: 'PROCESSING' },
  { label: 'Queued', value: 'QUEUED' },
  { label: 'Failed', value: 'FAILED' },
  { label: 'Success', value: 'SUCCESS' },
  { label: 'Not ingested', value: 'NOT_INGESTED' },
]

export const SORT_FIELD_OPTIONS: Array<{ label: string; value: RepositorySortField }> = [
  { label: 'Name', value: 'name' },
  { label: 'Status', value: 'status' },
  { label: 'Last ingestion', value: 'lastIngested' },
]

const STATUS_URGENCY: Record<IngestionStatus, number> = {
  FAILED: 2,
  PROCESSING: 0,
  QUEUED: 1,
  SUCCESS: 3,
}

const NOT_INGESTED_URGENCY = 4

export function filterRepositories(
  repositories: RepositoryDto[],
  { search, statusFilter }: RepositoryFilterState,
): RepositoryDto[] {
  const query = search.trim().toLowerCase()

  return repositories.filter((repo) => {
    if (!matchesStatus(repo, statusFilter)) return false
    if (!query) return true
    return repo.name.toLowerCase().includes(query) || repo.url.toLowerCase().includes(query)
  })
}

export function isFilterActive({ search, statusFilter }: RepositoryFilterState): boolean {
  return search.trim() !== '' || statusFilter !== 'ALL'
}

export function sortRepositories(
  repositories: RepositoryDto[],
  { sortDirection, sortField }: RepositorySortState,
): RepositoryDto[] {
  const direction = sortDirection === 'asc' ? 1 : -1

  return [...repositories].sort((a, b) => {
    if (sortField === 'lastIngested') {
      const missingOrder = compareMissingLastIngested(a, b)
      if (missingOrder !== null) return missingOrder
    }

    const comparison = compareRepositories(a, b, sortField)
    if (comparison !== 0) return comparison * direction
    return compareNames(a, b)
  })
}

function compareLastIngested(a?: null | string, b?: null | string): number {
  return new Date(a ?? 0).getTime() - new Date(b ?? 0).getTime()
}

// A repository that has never been ingested has no date to compare, so keep it
// at the bottom of the list for either sort direction.
function compareMissingLastIngested(a: RepositoryDto, b: RepositoryDto): null | number {
  const aMissing = !a.lastIngestedAt
  const bMissing = !b.lastIngestedAt
  if (!aMissing && !bMissing) return null
  if (aMissing && bMissing) return compareNames(a, b)
  return aMissing ? 1 : -1
}

function compareNames(a: RepositoryDto, b: RepositoryDto): number {
  return a.name.toLowerCase().localeCompare(b.name.toLowerCase()) || a.id.localeCompare(b.id)
}

function compareRepositories(
  a: RepositoryDto,
  b: RepositoryDto,
  sortField: RepositorySortField,
): number {
  switch (sortField) {
    case 'lastIngested':
      return compareLastIngested(a.lastIngestedAt, b.lastIngestedAt)
    case 'name':
      return a.name.toLowerCase().localeCompare(b.name.toLowerCase())
    case 'status':
      return statusUrgency(a) - statusUrgency(b)
  }
}

function matchesStatus(repo: RepositoryDto, statusFilter: RepositoryStatusFilter): boolean {
  if (statusFilter === 'ALL') return true
  if (statusFilter === 'NOT_INGESTED') return !repo.ingestionStatus
  return repo.ingestionStatus === statusFilter
}

function statusUrgency(repo: RepositoryDto): number {
  return repo.ingestionStatus ? STATUS_URGENCY[repo.ingestionStatus] : NOT_INGESTED_URGENCY
}
