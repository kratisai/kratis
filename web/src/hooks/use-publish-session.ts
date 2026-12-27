import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useCallback, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'

import type {
  PublishPrRequest,
  PullRequestResult,
  PushBranchResponse,
  RepositoryVisibility,
} from '@/types/diff-types'
import type { EnvironmentStatus } from '@/types/websocket-types'

import { useCredentials } from '@/hooks/use-credentials'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { ApiError } from '@/lib/auth-api'
import {
  downloadPatchFile,
  fetchPublishCapabilities,
  publishErrorCode,
  publishPullRequest,
  pushBranch,
  rebaseExecution,
  requestRebaseAndRetest,
} from '@/lib/publish-api'
import { sanitizeBranchName } from '@/lib/publish-branch'

export type RebaseGateMeans = 'AGENT' | 'MECHANICAL'

export interface UsePublishSessionParams {
  chatId: string
  environmentId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  onWake?: () => void
  open: boolean
}

type PublishView = 'BLOCKED' | 'FORM' | 'NO_CHANGES' | 'PUBLISHED' | 'REBASE_GATE' | 'UNREADABLE'

export function usePublishSession({
  chatId,
  environmentId,
  environmentStatus,
  executionId,
  onWake,
  open,
}: UsePublishSessionParams) {
  const [branchName, setBranchNameState] = useState('')
  const [commitMessage, setCommitMessage] = useState('')
  const [body, setBody] = useState('')
  const [isSquash, setIsSquash] = useState(true)
  const [repositoryName, setRepositoryName] = useState('')
  const [visibility, setVisibility] = useState<RepositoryVisibility>('PRIVATE')
  const [credentialId, setCredentialId] = useState('')

  const [actionError, setActionError] = useState<null | string>(null)
  const [gateError, setGateError] = useState<null | string>(null)
  const [mechanicalConflict, setMechanicalConflict] = useState(false)
  const [prResult, setPrResult] = useState<null | PullRequestResult>(null)
  const [pushResult, setPushResult] = useState<null | PushBranchResponse>(null)
  const [updatingExistingAtPublish, setUpdatingExistingAtPublish] = useState(false)
  const [isRefreshingAfterRebase, setIsRefreshingAfterRebase] = useState(false)

  const queryClient = useQueryClient()
  const capabilitiesQueryKey = ['publish-capabilities', chatId, executionId] as const

  const revalidateCapabilities = () => {
    void queryClient.invalidateQueries({ queryKey: [...capabilitiesQueryKey] })
    void queryClient.invalidateQueries({ queryKey: ['chat-executions', chatId] })
  }

  const { isError: wakeFailed, mutate: resumeMutation } = useResumeEnvironment()
  const hasRequestedWakeRef = useRef(false)

  const wakeEnvironment = useCallback(() => {
    if (!environmentId) return
    hasRequestedWakeRef.current = true
    if (onWake) {
      onWake()
    } else {
      resumeMutation(environmentId)
    }
  }, [environmentId, onWake, resumeMutation])

  const isEnvironmentAlive = !environmentStatus || environmentStatus === 'CONNECTED'
  const isEnvironmentWaking =
    environmentStatus === 'SLEEPING' || environmentStatus === 'PENDING_CONNECT'

  useEffect(() => {
    if (wakeFailed) {
      hasRequestedWakeRef.current = false
    }
  }, [wakeFailed])

  useEffect(() => {
    if (!open) {
      hasRequestedWakeRef.current = false
      return
    }
    if (environmentStatus !== 'SLEEPING' || !environmentId || hasRequestedWakeRef.current) return
    wakeEnvironment()
  }, [open, environmentStatus, environmentId, wakeEnvironment])

  const capabilitiesQuery = useQuery({
    enabled: open && isEnvironmentAlive,
    queryFn: () => fetchPublishCapabilities(chatId, executionId),
    queryKey: capabilitiesQueryKey,
    staleTime: 0,
  })
  const { data: credentials } = useCredentials()

  const capabilities = capabilitiesQuery.data
  const stats = capabilities?.stats
  const supportsPr = capabilities?.supportsPullRequests ?? false
  const target = capabilities?.target
  const commitCount = capabilities?.commitCount ?? 0
  const hasUncommittedChanges = capabilities?.hasUncommittedChanges ?? false
  const changeSet = capabilities?.changeSet
  const defaultBaseBranch = capabilities?.defaultBaseBranch || 'main'
  const hasChanges = stats?.hasChanges ?? true
  const isNewRepo = capabilities?.newRepo ?? false
  const canCreateRemote = capabilities?.canCreateRepository ?? false
  const visibilityOptions = capabilities?.visibilityOptions ?? []
  const patchOnlyNewRepo = isNewRepo && !canCreateRemote
  const showSquashCheckbox = commitCount > 1 || hasUncommittedChanges

  const updatingExisting = target?.kind === 'UPDATE_PR'
  const creatingPr = supportsPr && !updatingExisting

  const rebaseVerdict = capabilities?.rebaseVerdict ?? 'NOT_NEEDED'
  const conflictPaths = capabilities?.rebaseConflictPaths ?? []
  const canEscalateToAgent = capabilities?.canEscalateToAgent ?? false
  const incomingCommits = capabilities?.incomingCommits ?? 0
  const gateMeans: RebaseGateMeans =
    rebaseVerdict === 'AGENT' || mechanicalConflict ? 'AGENT' : 'MECHANICAL'

  const rebaseMutation = useMutation({
    mutationFn: () => rebaseExecution(chatId, executionId),
    onError: (err: Error) => {
      if (publishErrorCode(err) === 'REBASE_CONFLICT') {
        setMechanicalConflict(true)
        setGateError(null)
        void capabilitiesQuery.refetch()
        return
      }
      setGateError(err.message || 'Failed to rebase workspace onto default branch')
      toast.error('Rebase failed')
    },
    onSuccess: async () => {
      setMechanicalConflict(false)
      setGateError(null)
      setIsRefreshingAfterRebase(true)
      try {
        const result = await capabilitiesQuery.refetch()
        if (result.error) {
          toast.error('Rebased, but failed to refresh the repository status')
          return
        }
        toast.success(`Successfully rebased workspace onto ${defaultBaseBranch}`)
      } finally {
        setIsRefreshingAfterRebase(false)
      }
    },
  })

  const escalateMutation = useMutation({
    mutationFn: () => requestRebaseAndRetest(chatId, executionId),
    onError: (err: Error) => {
      if (err instanceof ApiError && err.status === 503) {
        setGateError(
          'The environment could not be woken; the prompt is queued and will run when it resumes.',
        )
      } else if (err instanceof ApiError && err.status === 409) {
        setGateError(err.message || 'This execution cannot accept a rebase request.')
      } else {
        setGateError(err.message || 'Failed to dispatch rebase & retest to the agent')
      }
    },
    onSuccess: () => {
      setGateError(null)
      toast.success('Rebase & retest dispatched to the agent')
    },
  })

  const pushMutation = useMutation({
    mutationFn: () =>
      pushBranch(chatId, executionId, {
        branchName: sanitizeBranchName(branchName),
        commitMessage: commitMessage.trim() || undefined,
        credentialId: isNewRepo && credentialId.trim() ? credentialId.trim() : undefined,
        squash: isSquash,
      }),
    onError: (err: Error) => {
      setActionError(err.message || 'Failed to push branch to remote repository')
      toast.error('Failed to push branch')
    },
    onSuccess: (data) => {
      revalidateCapabilities()
      setPushResult(data)
      setActionError(null)
      toast.success(`Successfully pushed to branch ${data.branchName}`)
    },
  })

  const publishPrMutation = useMutation({
    mutationFn: () => {
      const request: PublishPrRequest = {
        branchName: sanitizeBranchName(branchName),
        digest: capabilities?.digest,
        squash: isSquash,
        title: commitMessage.trim(),
      }
      if (isNewRepo) {
        request.repositoryName = repositoryName.trim()
        request.visibility = visibility
        if (credentialId.trim()) {
          request.credentialId = credentialId.trim()
        }
      }
      if (creatingPr) {
        request.body = body.trim()
        request.draft = false
      }
      return publishPullRequest(chatId, executionId, request)
    },
    onError: (err: Error) => {
      const code = publishErrorCode(err)
      if (code === 'REBASE_REQUIRED' || code === 'PLAN_CHANGED') {
        setActionError(null)
        void capabilitiesQuery.refetch()
        return
      }
      setActionError(err.message || 'Failed to publish changes to remote repository')
      toast.error(updatingExisting ? 'Failed to push changes' : 'Failed to create Pull Request')
    },
    onSuccess: (data) => {
      setUpdatingExistingAtPublish(updatingExisting)
      revalidateCapabilities()
      setPrResult(data)
      setActionError(null)
      toast.success(
        updatingExisting
          ? `Pushed changes to Pull Request #${data.prNumber}`
          : `Pull Request #${data.prNumber} created successfully!`,
      )
    },
  })

  useEffect(() => {
    if (open) {
      setPrResult(null)
      setPushResult(null)
      setUpdatingExistingAtPublish(false)
      setActionError(null)
      setGateError(null)
      setMechanicalConflict(false)
      setIsSquash(true)
      setCredentialId('')
      setIsRefreshingAfterRebase(false)
    }
  }, [open, executionId])

  const seedKeyRef = useRef<null | string>(null)
  useEffect(() => {
    if (!open) {
      seedKeyRef.current = null
      return
    }
    const data = capabilitiesQuery.data
    if (!data) return
    const key = `${executionId}:${data.digest ?? ''}`
    if (seedKeyRef.current === key) return
    seedKeyRef.current = key
    setBranchNameState(
      sanitizeBranchName(
        data.target?.branchName ||
          data.publishedBranch ||
          `kratis/feature-${executionId.slice(0, 8)}`,
      ),
    )
    setCommitMessage(data.suggestedTitle)
    setBody(data.suggestedBody)
    setRepositoryName(data.suggestedRepositoryName || '')
    setVisibility(data.visibilityOptions[0] ?? 'PRIVATE')
    if (data.commitCount && data.commitCount > 1) {
      setIsSquash(true)
    }
  }, [open, capabilitiesQuery.data, executionId])

  useEffect(() => {
    if (!open) return
    const first = credentials?.[0]?.id
    if (first) setCredentialId((current) => (current ? current : first))
  }, [open, credentials])

  const isPublished = Boolean(prResult || pushResult)
  const queryErrorWithoutData = capabilitiesQuery.isError && !capabilitiesQuery.data

  let view: PublishView
  if (isPublished) {
    view = 'PUBLISHED'
  } else if (!isEnvironmentAlive) {
    view = 'BLOCKED'
  } else if (queryErrorWithoutData) {
    view = 'UNREADABLE'
  } else if (!hasChanges) {
    view = 'NO_CHANGES'
  } else if (rebaseVerdict !== 'NOT_NEEDED') {
    view = 'REBASE_GATE'
  } else {
    view = 'FORM'
  }

  const isLoading = capabilitiesQuery.isLoading && !isPublished

  const handleBranchNameChange = (value: string) => {
    setBranchNameState(sanitizeBranchName(value, true))
  }

  const handleExportPatch = async () => {
    try {
      await downloadPatchFile(chatId, executionId)
      toast.success('Patch file downloaded')
    } catch {
      toast.error('Failed to export patch file')
    }
  }

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault()
    if (patchOnlyNewRepo) {
      return
    }
    const sanitizedBranch = sanitizeBranchName(branchName)
    if (!sanitizedBranch) {
      toast.error('Branch name is required')
      return
    }
    if (sanitizedBranch !== branchName) {
      setBranchNameState(sanitizedBranch)
    }
    if (!commitMessage.trim()) {
      toast.error('Commit message is required')
      return
    }
    if (isNewRepo && canCreateRemote && !repositoryName.trim()) {
      toast.error('Repository name is required')
      return
    }
    if (supportsPr) {
      publishPrMutation.mutate()
    } else {
      pushMutation.mutate()
    }
  }

  const retryWake = () => {
    hasRequestedWakeRef.current = false
    wakeEnvironment()
  }

  const isSubmitting = pushMutation.isPending || publishPrMutation.isPending
  const isRebasing = rebaseMutation.isPending || isRefreshingAfterRebase

  return {
    actionError,
    body,
    branchName,
    canCreateRemote,
    canEscalateToAgent,
    changeSet,
    commitMessage,
    conflictPaths,
    creatingPr,
    credentialId,
    credentials,
    defaultBaseBranch,
    gateError,
    gateMeans,
    handleBranchNameChange,
    handleCredentialIdChange: setCredentialId,
    handleExportPatch,
    handleRepositoryNameChange: setRepositoryName,
    handleSubmit,
    handleVisibilityChange: setVisibility,
    hasChanges,
    incomingCommits,
    isCapabilitiesFetching: capabilitiesQuery.isFetching,
    isEnvironmentAlive,
    isEnvironmentWaking,
    isEscalating: escalateMutation.isPending,
    isLoading,
    isNewRepo,
    isPublished,
    isRebasing,
    isRefreshingAfterRebase,
    isSquash,
    isSubmitting,
    isUpdatingExisting: updatingExisting,
    mechanicalConflict,
    onAgentRebase: () => escalateMutation.mutate(),
    onBodyChange: setBody,
    onCommitMessageChange: setCommitMessage,
    onMechanicalRebase: () => rebaseMutation.mutate(),
    onSquashChange: setIsSquash,
    patchOnlyNewRepo,
    prResult,
    pushResult,
    refetchCapabilities: () => {
      void capabilitiesQuery.refetch()
    },
    repositoryName,
    retryWake,
    showSquashCheckbox,
    supportsPr,
    target,
    updatingExistingAtPublish,
    view,
    visibility,
    visibilityOptions,
    wakeError: capabilitiesQuery.error,
    wakeFailed,
  } as const
}
