import { beforeEach, describe, expect, it } from 'vitest'

import type { RepositoryDto } from '@/types/auth-types'

import { useReposViewStore } from '@/store/repos-view-store'

import {
  addFetchHandler,
  jsonResponse,
  mockListRepositories,
  mockListTeams,
  setupFetchMock,
} from '../support/test-fetch-mocks'
import {
  renderWithRouter,
  screen,
  setAuthenticated,
  setUnauthenticated,
  waitFor,
} from '../support/test-render'

const repositories: RepositoryDto[] = [
  {
    branch: 'main',
    createdAt: '2024-01-01T00:00:00Z',
    id: 'repo-alpha',
    ingestionStatus: 'PROCESSING',
    lastIngestedAt: '2024-01-03T00:00:00Z',
    name: 'Alpha',
    repositoryType: 'GENERIC',
    teamId: 'team-1',
    updatedAt: '2024-01-01T00:00:00Z',
    url: 'https://github.com/user/alpha.git',
  },
  {
    branch: 'main',
    createdAt: '2024-01-01T00:00:00Z',
    id: 'repo-beta',
    ingestionStatus: 'FAILED',
    lastIngestedAt: '2024-01-01T00:00:00Z',
    name: 'Beta',
    repositoryType: 'GENERIC',
    teamId: 'team-1',
    updatedAt: '2024-01-01T00:00:00Z',
    url: 'https://github.com/user/beta.git',
  },
  {
    branch: 'main',
    createdAt: '2024-01-01T00:00:00Z',
    id: 'repo-gamma',
    ingestionStatus: 'PROCESSING',
    lastIngestedAt: '2024-01-02T00:00:00Z',
    name: 'Gamma',
    repositoryType: 'GENERIC',
    teamId: 'team-1',
    updatedAt: '2024-01-01T00:00:00Z',
    url: 'https://github.com/user/gamma.git',
  },
  {
    branch: 'main',
    createdAt: '2024-01-01T00:00:00Z',
    id: 'repo-delta',
    ingestionStatus: 'PROCESSING',
    lastIngestedAt: '2024-01-01T00:00:00Z',
    name: 'Delta',
    repositoryType: 'GENERIC',
    teamId: 'team-1',
    updatedAt: '2024-01-01T00:00:00Z',
    url: 'https://github.com/user/delta.git',
  },
]

describe('Repos view filter, sort, and session state', () => {
  setupFetchMock()

  beforeEach(() => {
    setUnauthenticated()
    useReposViewStore.getState().resetFilters()
  })

  function setupMocks() {
    mockListTeams([
      {
        createdAt: '2024-01-01T00:00:00Z',
        id: 'team-1',
        isDefault: true,
        name: 'Test Team',
        role: 'owner',
        tavilyApiKeyConfigured: false,
      },
    ])
    mockListRepositories(repositories)
    addFetchHandler((url) => {
      if (url.includes('/batches/') && url.includes('/logs')) return jsonResponse([])
      if (url.includes('/batches/') && url.includes('/stats')) return jsonResponse(null, 404)
      if (url.includes('/batches')) return jsonResponse([])
      return null
    })
  }

  function repositoryOrder(container: HTMLElement): string[] {
    return Array.from(container.querySelectorAll('[data-slot="card-title"]')).map(
      (element) => element.textContent,
    )
  }

  it('applies search, status filter, and sort together and restores them after Back', async () => {
    setupMocks()
    setAuthenticated({ teamId: 'team-1' })
    const { container, user } = renderWithRouter(['/repos'])

    await waitFor(() => {
      expect(screen.getByText('Beta')).toBeInTheDocument()
    })

    await user.type(screen.getByRole('textbox', { name: /search repositories/i }), 'a')

    await user.click(screen.getByRole('combobox', { name: 'Filter by ingestion status' }))
    await user.click(screen.getByRole('option', { name: 'Processing' }))

    await user.click(screen.getByRole('combobox', { name: 'Sort repositories by' }))
    await user.click(screen.getByRole('option', { name: 'Name' }))

    await user.click(screen.getByRole('button', { name: /sort ascending/i }))

    await waitFor(() => {
      expect(repositoryOrder(container)).toEqual(['Gamma', 'Delta', 'Alpha'])
    })
    expect(screen.getByText('Showing 3 of 4 repositories')).toBeInTheDocument()

    await user.click(screen.getByText('Gamma'))

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Gamma' })).toBeInTheDocument()
    })

    const backButton = screen.getByRole('button', { name: 'Back to repositories' })
    await user.click(backButton)

    await waitFor(() => {
      expect(screen.getByText('Repositories')).toBeInTheDocument()
    })

    expect(screen.getByRole('textbox', { name: /search repositories/i })).toHaveValue('a')
    expect(screen.getByRole('combobox', { name: 'Filter by ingestion status' })).toHaveTextContent(
      'Processing',
    )
    expect(screen.getByRole('combobox', { name: 'Sort repositories by' })).toHaveTextContent('Name')
    expect(screen.getByRole('button', { name: /sort descending/i })).toBeInTheDocument()
    expect(repositoryOrder(container)).toEqual(['Gamma', 'Delta', 'Alpha'])
    expect(screen.getByText('Showing 3 of 4 repositories')).toBeInTheDocument()
  })

  it('clears the search and status filter while keeping the sort choice', async () => {
    setupMocks()
    setAuthenticated({ teamId: 'team-1' })
    const { container, user } = renderWithRouter(['/repos'])

    await waitFor(() => {
      expect(screen.getByText('Beta')).toBeInTheDocument()
    })

    const clearButton = screen.getByRole('button', { name: 'Clear filters' })
    expect(clearButton).toBeDisabled()

    await user.type(screen.getByRole('textbox', { name: /search repositories/i }), 'a')
    await user.click(screen.getByRole('combobox', { name: 'Filter by ingestion status' }))
    await user.click(screen.getByRole('option', { name: 'Processing' }))
    await user.click(screen.getByRole('combobox', { name: 'Sort repositories by' }))
    await user.click(screen.getByRole('option', { name: 'Last ingestion' }))
    await user.click(screen.getByRole('button', { name: /sort ascending/i }))

    await waitFor(() => {
      expect(repositoryOrder(container)).toEqual(['Alpha', 'Gamma', 'Delta'])
    })
    expect(clearButton).toBeEnabled()

    await user.click(clearButton)

    expect(screen.getByRole('textbox', { name: /search repositories/i })).toHaveValue('')
    expect(screen.getByRole('combobox', { name: 'Filter by ingestion status' })).toHaveTextContent(
      'All statuses',
    )
    expect(screen.getByRole('combobox', { name: 'Sort repositories by' })).toHaveTextContent(
      'Last ingestion',
    )
    expect(screen.getByRole('button', { name: /sort descending/i })).toBeInTheDocument()
    expect(repositoryOrder(container)).toEqual(['Alpha', 'Gamma', 'Beta', 'Delta'])
    expect(screen.getByText('Showing 4 of 4 repositories')).toBeInTheDocument()
    expect(clearButton).toBeDisabled()
  })

  it('starts a fresh session at the defaults', async () => {
    setupMocks()
    setAuthenticated({ teamId: 'team-1' })
    const { container } = renderWithRouter(['/repos'])

    await waitFor(() => {
      expect(screen.getByText('Beta')).toBeInTheDocument()
    })

    expect(screen.getByRole('textbox', { name: /search repositories/i })).toHaveValue('')
    expect(screen.getByRole('combobox', { name: 'Filter by ingestion status' })).toHaveTextContent(
      'All statuses',
    )
    expect(screen.getByRole('combobox', { name: 'Sort repositories by' })).toHaveTextContent('Name')
    expect(screen.getByRole('button', { name: /sort ascending/i })).toBeInTheDocument()
    expect(repositoryOrder(container)).toEqual(['Alpha', 'Beta', 'Delta', 'Gamma'])
  })
})
