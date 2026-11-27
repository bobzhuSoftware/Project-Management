import { useCallback, useEffect, useState } from 'react'
import { extractError, gitApi } from '../api'
import type { GitStatusDto, ProjectDto } from '../types'

const errorStatus = (message: string): GitStatusDto => ({
  repo: false, hasUpstream: false, ahead: 0, behind: 0,
  staged: 0, modified: 0, untracked: 0, conflicting: 0,
  clean: false, inSync: false, remoteChecked: false,
  checkedAt: new Date().toISOString(),
  error: message,
  files: [],
})

/**
 * Git status per project id. Fetched once whenever the set of projects changes (initial load,
 * create, delete); otherwise refreshes are user-driven — there is no background polling.
 */
export function useGitStatus(projects: ProjectDto[]) {
  const [gitStatus, setGitStatus] = useState<Record<string, GitStatusDto | undefined>>({})
  const [gitLoading, setGitLoading] = useState<Record<string, boolean>>({})

  const fetchGitStatus = useCallback(async (id: string, refresh = false, checkRemote = true) => {
    setGitLoading(s => ({ ...s, [id]: true }))
    try {
      const s = await gitApi.status(id, refresh, checkRemote)
      setGitStatus(prev => ({ ...prev, [id]: s }))
    } catch (e) {
      setGitStatus(prev => ({ ...prev, [id]: errorStatus(extractError(e)) }))
    } finally {
      setGitLoading(s => ({ ...s, [id]: false }))
    }
  }, [])

  const refreshAllGit = useCallback((ids: string[], force = false) => {
    ids.forEach(id => { fetchGitStatus(id, force) })
  }, [fetchGitStatus])

  const projectIdsKey = projects.map(p => p.id).sort().join(',')
  useEffect(() => {
    if (projectIdsKey) refreshAllGit(projectIdsKey.split(','), true)
  }, [projectIdsKey, refreshAllGit])

  return { gitStatus, gitLoading, fetchGitStatus, refreshAllGit }
}
