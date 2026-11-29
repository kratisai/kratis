'use client'

import { useNavigate } from '@tanstack/react-router'
import { ArrowDown, ArrowUp, GitBranch, Loader2, Plus, Search, X } from 'lucide-react'
import { useCallback, useMemo, useState } from 'react'

import type { RepositorySubmitPayload } from '@/components/repos/repository-form-types'
import type { RepositoryStatusFilter } from '@/lib/repo-list'
import type { RepositoryDto } from '@/types/auth-types'

import { DeleteConfirmDialog } from '@/components/repos/delete-confirm-dialog'
import { RepositoryCard } from '@/components/repos/repository-card'
import { RepositoryFormDialog } from '@/components/repos/repository-form-dialog'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import {
  useCreateRepository,
  useDeleteRepository,
  useRepositories,
  useUpdateRepository,
} from '@/hooks/use-repositories'
import {
  filterRepositories,
  isFilterActive,
  SORT_FIELD_OPTIONS,
  sortRepositories,
  STATUS_FILTER_OPTIONS,
} from '@/lib/repo-list'
import { useReposViewStore } from '@/store/repos-view-store'

export function ReposView() {
  const navigate = useNavigate()
  const { data: repositories, isLoading } = useRepositories()

  const {
    clearFilters,
    search,
    setSearch,
    setSortDirection,
    setSortField,
    setStatusFilter,
    sortDirection,
    sortField,
    statusFilter,
  } = useReposViewStore()

  const visibleRepositories = useMemo(() => {
    const filtered = filterRepositories(repositories ?? [], { search, statusFilter })
    return sortRepositories(filtered, { sortDirection, sortField })
  }, [repositories, search, sortDirection, sortField, statusFilter])

  const totalRepositories = repositories?.length ?? 0
  const filtersActive = isFilterActive({ search, statusFilter })

  const createMutation = useCreateRepository()
  const updateMutation = useUpdateRepository()
  const deleteMutation = useDeleteRepository()

  const [editingRepo, setEditingRepo] = useState<null | RepositoryDto>(null)
  const [deletingRepo, setDeletingRepo] = useState<null | RepositoryDto>(null)
  const [showFormDialog, setShowFormDialog] = useState(false)

  const handleOpenForm = useCallback((repo?: RepositoryDto) => {
    setEditingRepo(repo ?? null)
    setShowFormDialog(true)
  }, [])

  const handleCloseForm = useCallback(() => {
    setShowFormDialog(false)
    setEditingRepo(null)
  }, [])

  const handleFormSubmit = useCallback(
    (data: RepositorySubmitPayload) => {
      if (editingRepo) {
        updateMutation.mutate({
          branch: data.branch,
          credentialId: data.credentialId || undefined,
          name: data.name,
          repoId: editingRepo.id,
          repositoryType: data.repositoryType,
        })
      } else {
        createMutation.mutate(data)
      }
      handleCloseForm()
    },
    [createMutation, editingRepo, handleCloseForm, updateMutation],
  )

  const handleDelete = useCallback(
    (repo: RepositoryDto) => {
      deleteMutation.mutate(repo.id, {
        onSuccess: () => setDeletingRepo(null),
      })
    },
    [deleteMutation],
  )

  const handleNavigate = useCallback(
    (repo: RepositoryDto) => {
      void navigate({ params: { repoId: repo.id }, to: '/repos/$repoId' })
    },
    [navigate],
  )

  const isPending = createMutation.isPending || updateMutation.isPending || deleteMutation.isPending

  return (
    <div className="min-h-full overflow-visible p-6 md:h-full md:overflow-auto">
      <div className="mx-auto max-w-4xl space-y-6">
        <div className="flex items-center justify-between">
          <div>
            <h1 className="text-2xl font-semibold">Repositories</h1>
            <p className="text-muted-foreground">Connect and manage your code repositories</p>
          </div>
          <Button onClick={() => handleOpenForm()}>
            <Plus className="mr-2 h-4 w-4" />
            Add Repository
          </Button>
        </div>

        {isLoading && (
          <div className="flex items-center justify-center py-12">
            <Loader2 className="text-muted-foreground h-8 w-8 animate-spin" />
          </div>
        )}

        {!isLoading && totalRepositories === 0 && (
          <div className="text-muted-foreground rounded-lg border border-dashed p-12 text-center">
            <GitBranch className="mx-auto mb-4 h-12 w-12 opacity-50" />
            <p className="text-lg font-medium">No repositories yet</p>
            <p className="mt-1 text-sm">Add a repository to get started</p>
          </div>
        )}

        {!isLoading && totalRepositories > 0 && (
          <div className="space-y-3">
            <div className="relative">
              <Search className="text-muted-foreground absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2" />
              <Input
                aria-label="Search repositories"
                className="pl-9"
                onChange={(e) => setSearch(e.target.value)}
                placeholder="Search repositories..."
                value={search}
              />
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <Select
                onValueChange={(value) => setStatusFilter(value as typeof statusFilter)}
                value={statusFilter}
              >
                <SelectTrigger aria-label="Filter by ingestion status" className="w-[170px]">
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {STATUS_FILTER_OPTIONS.map((option) => (
                    <SelectItem key={option.value} value={option.value}>
                      {option.label}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>

              <Select
                onValueChange={(value) => setSortField(value as typeof sortField)}
                value={sortField}
              >
                <SelectTrigger aria-label="Sort repositories by" className="w-[160px]">
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {SORT_FIELD_OPTIONS.map((option) => (
                    <SelectItem key={option.value} value={option.value}>
                      {option.label}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>

              <Button
                aria-label={
                  sortDirection === 'asc'
                    ? 'Sort ascending, switch to descending'
                    : 'Sort descending, switch to ascending'
                }
                onClick={() => setSortDirection(sortDirection === 'asc' ? 'desc' : 'asc')}
                size="icon"
                title={sortDirection === 'asc' ? 'Ascending' : 'Descending'}
                variant="outline"
              >
                {sortDirection === 'asc' ? (
                  <ArrowUp className="h-4 w-4" />
                ) : (
                  <ArrowDown className="h-4 w-4" />
                )}
              </Button>

              <Button
                aria-label="Clear filters"
                disabled={!filtersActive}
                onClick={clearFilters}
                title="Clear search and status filter"
                variant="outline"
              >
                <X className="mr-2 h-4 w-4" />
                Clear
              </Button>

              <span aria-live="polite" className="text-muted-foreground ml-auto text-sm">
                Showing {visibleRepositories.length} of {totalRepositories} repositories
              </span>
            </div>
          </div>
        )}

        {!isLoading && totalRepositories > 0 && visibleRepositories.length === 0 && (
          <div className="text-muted-foreground rounded-lg border border-dashed p-12 text-center">
            <p className="text-lg font-medium">{buildEmptyTitle(search, statusFilter)}</p>
            <p className="mt-1 text-sm">
              {filtersActive
                ? 'Try a different search term or status filter, or clear the filters.'
                : 'Add a repository to get started.'}
            </p>
            {filtersActive && (
              <Button className="mt-4" onClick={clearFilters} variant="outline">
                Clear filters
              </Button>
            )}
          </div>
        )}

        <div className="grid gap-4">
          {visibleRepositories.map((repo) => (
            <RepositoryCard
              key={repo.id}
              onEdit={handleOpenForm}
              onNavigate={handleNavigate}
              onRequestDelete={setDeletingRepo}
              repo={repo}
            />
          ))}
        </div>
      </div>

      <RepositoryFormDialog
        isOpen={showFormDialog}
        isPending={isPending}
        onClose={handleCloseForm}
        onSubmit={handleFormSubmit}
        repo={editingRepo}
      />

      <DeleteConfirmDialog
        isPending={deleteMutation.isPending}
        onCancel={() => setDeletingRepo(null)}
        onConfirm={() => deletingRepo && handleDelete(deletingRepo)}
        repoName={deletingRepo?.name ?? ''}
      />
    </div>
  )
}

function buildEmptyTitle(search: string, statusFilter: RepositoryStatusFilter): string {
  const query = search.trim()
  const statusLabel =
    STATUS_FILTER_OPTIONS.find((option) => option.value === statusFilter)?.label ?? statusFilter

  if (query && statusFilter !== 'ALL') {
    return `No repositories match "${query}" with status "${statusLabel}"`
  }
  if (query) {
    return `No repositories match "${query}"`
  }
  return `No repositories match status "${statusLabel}"`
}
