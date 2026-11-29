import { create } from 'zustand'

import type {
  RepositorySortDirection,
  RepositorySortField,
  RepositoryStatusFilter,
} from '@/lib/repo-list'

interface ReposViewState {
  clearFilters: () => void
  resetFilters: () => void
  search: string
  setSearch: (search: string) => void
  setSortDirection: (sortDirection: RepositorySortDirection) => void
  setSortField: (sortField: RepositorySortField) => void
  setStatusFilter: (statusFilter: RepositoryStatusFilter) => void
  sortDirection: RepositorySortDirection
  sortField: RepositorySortField
  statusFilter: RepositoryStatusFilter
}

const REPOS_VIEW_DEFAULTS = {
  search: '',
  sortDirection: 'asc',
  sortField: 'name',
  statusFilter: 'ALL',
} satisfies Pick<ReposViewState, 'search' | 'sortDirection' | 'sortField' | 'statusFilter'>

export const useReposViewStore = create<ReposViewState>()((set) => ({
  ...REPOS_VIEW_DEFAULTS,
  clearFilters: () => set({ search: '', statusFilter: 'ALL' }),
  resetFilters: () => set({ ...REPOS_VIEW_DEFAULTS }),
  setSearch: (search) => set({ search }),
  setSortDirection: (sortDirection) => set({ sortDirection }),
  setSortField: (sortField) => set({ sortField }),
  setStatusFilter: (statusFilter) => set({ statusFilter }),
}))
