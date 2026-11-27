import { useCallback, useEffect, useRef, useState } from 'react'
import { extractError, projectsApi } from '../api'
import type { ProjectDto } from '../types'

/**
 * The project list, polled while the tab is visible and caught up as soon as it becomes visible again.
 * Background polls are skipped while one is still pending, so a slow backend never stacks requests;
 * `refresh()` always fetches, so callers that just changed something get the fresh list back.
 */
export function useProjects(intervalMs = 3000) {
  const [projects, setProjects] = useState<ProjectDto[]>([])
  const [error, setError] = useState<string | null>(null)
  const pollInFlight = useRef(false)

  const refresh = useCallback(async (): Promise<ProjectDto[] | undefined> => {
    try {
      const data = await projectsApi.list()
      setProjects(data)
      setError(null)
      return data
    } catch (e) {
      setError(extractError(e))
      return undefined
    }
  }, [])

  const poll = useCallback(async () => {
    if (pollInFlight.current || document.hidden) return
    pollInFlight.current = true
    try { await refresh() } finally { pollInFlight.current = false }
  }, [refresh])

  useEffect(() => {
    // The first load always runs (even in a background tab); only the periodic poll pauses while hidden.
    refresh()
    const t = setInterval(poll, intervalMs)
    document.addEventListener('visibilitychange', poll)
    return () => { clearInterval(t); document.removeEventListener('visibilitychange', poll) }
  }, [refresh, poll, intervalMs])

  return { projects, error, refresh }
}
