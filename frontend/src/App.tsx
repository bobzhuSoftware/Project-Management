import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { extractError, extractErrorCode, gitApi, launchesApi, projectsApi } from './api'
import type { GitStatusDto, LaunchDto, ProjectCommandDto, ProjectDto } from './types'
import { ProjectTable } from './components/ProjectTable'
import { ProjectFormModal } from './components/ProjectFormModal'
import { LogsDrawer, type LogSource } from './components/LogsDrawer'
import { GitSyncModal } from './components/GitSyncModal'
import { BuildHistoryModal } from './components/BuildHistoryModal'
import { SettingsModal } from './components/SettingsModal'
import { PushControlModal } from './components/PushControlModal'
import { ShareControlModal } from './components/ShareControlModal'
import { WifiShareModal } from './components/WifiShareModal'
import { ShareModal } from './components/ShareModal'
import { MessageDialog, type DialogState } from './components/MessageDialog'
import { Sidebar, categoryTitle, type CategoryFilter, type SidebarMode } from './components/Sidebar'

const VALID_CATEGORIES: CategoryFilter[] = ['ALL', 'APPLICATION', 'DATABASE', 'SCRIPT', 'OTHER']
const SIDEBAR_MODE_KEY = 'pm.sidebarMode'

function readHashCategory(): CategoryFilter {
  const h = window.location.hash.replace(/^#\/?/, '').toUpperCase()
  return (VALID_CATEGORIES as string[]).includes(h) ? (h as CategoryFilter) : 'ALL'
}

function readSidebarMode(): SidebarMode {
  const v = localStorage.getItem(SIDEBAR_MODE_KEY)
  return v === 'rail' ? 'rail' : 'expanded'
}

export function App() {
  const [projects, setProjects] = useState<ProjectDto[]>([])
  const [error, setError] = useState<string | null>(null)
  const [busyId, setBusyId] = useState<string | null>(null)
  const [editing, setEditing] = useState<ProjectDto | null>(null)
  const [showForm, setShowForm] = useState(false)
  const [logsFor, setLogsFor] = useState<{ source: LogSource; projectName: string } | null>(null)
  const [gitModal, setGitModal] = useState<{ project: ProjectDto; mode: 'sync' | 'changes' | 'pull' } | null>(null)
  const [gitStatus, setGitStatus] = useState<Record<string, GitStatusDto | undefined>>({})
  const [gitLoading, setGitLoading] = useState<Record<string, boolean>>({})
  const [activeCategory, setActiveCategory] = useState<CategoryFilter>(readHashCategory())
  const [sidebarMode, setSidebarMode] = useState<SidebarMode>(readSidebarMode())
  const [sidebarFloating, setSidebarFloating] = useState(false)
  const [showSettings, setShowSettings] = useState(false)
  const [showPushControl, setShowPushControl] = useState(false)
  const [showShareControl, setShowShareControl] = useState(false)
  const [wifiShare, setWifiShare] = useState<LaunchDto | null>(null)
  const [shareLaunch, setShareLaunch] = useState<LaunchDto | null>(null)
  const [dialog, setDialog] = useState<DialogState | null>(null)
  const [buildHistory, setBuildHistory] = useState<{ projectId: string; launchId: string } | null>(null)

  const showError = (title: string, e: unknown) =>
    setDialog({ variant: 'error', title, message: extractError(e) })

  const refreshInFlight = useRef(false)
  const refresh = useCallback(async () => {
    // Skip if a previous poll is still pending so slow backends don't stack requests.
    if (refreshInFlight.current) return undefined
    refreshInFlight.current = true
    try {
      const data = await projectsApi.list()
      setProjects(data)
      setError(null)
      return data
    } catch (e) {
      setError(extractError(e))
      return undefined
    } finally {
      refreshInFlight.current = false
    }
  }, [])

  const fetchGitStatus = useCallback(async (id: string, refresh = false, checkRemote = true) => {
    setGitLoading(s => ({ ...s, [id]: true }))
    try {
      const s = await gitApi.status(id, refresh, checkRemote)
      setGitStatus(prev => ({ ...prev, [id]: s }))
    } catch (e) {
      setGitStatus(prev => ({
        ...prev,
        [id]: {
          repo: false, hasUpstream: false, ahead: 0, behind: 0,
          staged: 0, modified: 0, untracked: 0, conflicting: 0,
          clean: false, inSync: false, remoteChecked: false,
          checkedAt: new Date().toISOString(),
          error: extractError(e),
          files: [],
        },
      }))
    } finally {
      setGitLoading(s => ({ ...s, [id]: false }))
    }
  }, [])

  const refreshAllGit = useCallback((ids: string[], force = false) => {
    ids.forEach(id => { fetchGitStatus(id, force) })
  }, [fetchGitStatus])

  useEffect(() => {
    refresh()
    // Poll only while the tab is visible; catch up immediately when it becomes visible again.
    const t = setInterval(() => { if (!document.hidden) refresh() }, 3000)
    const onVisible = () => { if (!document.hidden) refresh() }
    document.addEventListener('visibilitychange', onVisible)
    return () => { clearInterval(t); document.removeEventListener('visibilitychange', onVisible) }
  }, [refresh])

  // Fetch git status once whenever the set of projects changes (initial load,
  // create, delete). No background polling — refresh is user-driven.
  const projectIdsKey = projects.map(p => p.id).sort().join(',')
  useEffect(() => {
    const ids = projectIdsKey ? projectIdsKey.split(',') : []
    if (ids.length === 0) return
    refreshAllGit(ids, true)
  }, [projectIdsKey, refreshAllGit])

  const handleStart = async (launch: LaunchDto) => {
    setBusyId(launch.id)
    try { await launchesApi.start(launch.id); await refresh(); fetchGitStatus(launch.projectId, true) }
    catch (e) { showError(`Failed to start: ${launch.name}`, e) }
    finally { setBusyId(null) }
  }
  const handleStop = async (launch: LaunchDto) => {
    setBusyId(launch.id)
    try { await launchesApi.stop(launch.id); await refresh(); fetchGitStatus(launch.projectId, true) }
    catch (e) { showError(`Failed to stop: ${launch.name}`, e) }
    finally { setBusyId(null) }
  }
  const handleShareCreate = async (launch: LaunchDto, ttlMinutes: number | null) => {
    await launchesApi.setReach(launch.id, 'INTERNET', ttlMinutes)
    const data = await refresh()
    const updated = data?.flatMap(p => p.launches ?? []).find(l => l.id === launch.id)
    if (updated) setShareLaunch(updated)
  }
  const handleShareStop = async (launch: LaunchDto) => {
    await launchesApi.setReach(launch.id, 'LOCAL')
    await refresh()
    setShareLaunch(null)
  }
  const handleRunCommand = async (p: ProjectDto, command: ProjectCommandDto) => {
    if (command.script) {
      // Long-running script: fire off in the background and open the logs drawer to watch it.
      setBusyId(p.id)
      try {
        await projectsApi.runCommand(p.id, command.id)
        setLogsFor({ source: { id: command.id, name: command.name, kind: 'command' }, projectName: p.name })
      }
      catch (e) { showError(`${command.name} failed to start: ${p.name}`, e) }
      finally { setBusyId(null) }
      return
    }
    setBusyId(p.id)
    try {
      const output = await projectsApi.runCommand(p.id, command.id)
      await refresh(); fetchGitStatus(p.id, true)
      setDialog({ variant: 'success', title: `${command.name} complete: ${p.name}`, message: `Command "${command.name}" finished.`, detail: output || '(no output)' })
    }
    catch (e) {
      // A run the user stopped themselves is not an error worth a dialog.
      if (extractErrorCode(e) === 'COMMAND_CANCELLED') { await refresh() }
      else showError(`${command.name} failed: ${p.name}`, e)
    }
    finally { setBusyId(null) }
  }
  const handleStopCommand = async (projectId: string, command: ProjectCommandDto) => {
    if (!confirm(`Stop "${command.name}"? Its process and all child processes will be killed.`)) return
    try { await projectsApi.stopCommand(projectId, command.id); await refresh() }
    catch (e) { showError(`Failed to stop: ${command.name}`, e) }
  }
  const handleDelete = async (p: ProjectDto) => {
    if (!confirm(`Delete "${p.name}"?`)) return
    setBusyId(p.id)
    try { await projectsApi.remove(p.id); await refresh() }
    catch (e) { showError(`Failed to delete: ${p.name}`, e) }
    finally { setBusyId(null) }
  }
  const handleEdit = (p: ProjectDto) => { setEditing(p); setShowForm(true) }
  const handleNew = () => { setEditing(null); setShowForm(true) }
  const handleFormClose = (changed: boolean) => {
    setShowForm(false); setEditing(null)
    if (changed) refresh()
  }

  const handleReorder = async (orderedIds: string[]) => {
    try {
      await projectsApi.reorder(orderedIds)
      await refresh()
    } catch (e) {
      showError('Failed to reorder', e)
    }
  }

  const handleOpenFolder = async (p: ProjectDto) => {
    try { await projectsApi.openFolder(p.id) }
    catch (e) { showError(`Failed to open folder: ${p.name}`, e) }
  }

  // Keep URL hash in sync with active category so refresh preserves the view.
  useEffect(() => {
    const desired = activeCategory === 'ALL' ? '' : `#/${activeCategory.toLowerCase()}`
    if (window.location.hash !== desired) {
      window.history.replaceState(null, '', desired || window.location.pathname + window.location.search)
    }
  }, [activeCategory])

  useEffect(() => {
    const onHashChange = () => setActiveCategory(readHashCategory())
    window.addEventListener('hashchange', onHashChange)
    return () => window.removeEventListener('hashchange', onHashChange)
  }, [])

  const visibleProjects = useMemo(
    () => activeCategory === 'ALL' ? projects : projects.filter(p => p.category === activeCategory),
    [projects, activeCategory],
  )

  useEffect(() => { localStorage.setItem(SIDEBAR_MODE_KEY, sidebarMode) }, [sidebarMode])

  // Live copy of the project open in the pull dialog: the dialog's own snapshot never updates,
  // but the refreshed list tells us which launches the pull just made stale.
  const livePullProject = gitModal ? projects.find(p => p.id === gitModal.project.id) : undefined
  const staleBuilds = (livePullProject?.launches ?? [])
    .filter(l => l.build?.state === 'STALE')
    .map(l => ({
      launch: l,
      commands: (livePullProject?.commands ?? []).filter(c => c.buildForLaunchId === l.id),
    }))
  const historyProject = buildHistory ? projects.find(p => p.id === buildHistory.projectId) : undefined
  const historyLaunch = historyProject?.launches.find(l => l.id === buildHistory?.launchId)

  return (
    <div className="app">
      <Sidebar
        active={activeCategory}
        onSelect={setActiveCategory}
        projects={projects}
        mode={sidebarMode}
        floating={sidebarFloating}
        onCollapse={() => setSidebarMode('rail')}
        onExpandPinned={() => { setSidebarMode('expanded'); setSidebarFloating(false) }}
        onOpenFloating={() => setSidebarFloating(true)}
        onCloseFloating={() => setSidebarFloating(false)}
        onOpenSettings={() => setShowSettings(true)}
        onOpenPushControl={() => setShowPushControl(true)}
        onOpenShareControl={() => setShowShareControl(true)}
      />
      <div className="app-main">
        <div className="header">
          <h1>{categoryTitle(activeCategory)}</h1>
          <button className="primary" onClick={handleNew}>+ New {activeCategory === 'ALL' ? 'Project' : categoryTitle(activeCategory).replace(/s$/, '')}</button>
        </div>
        <div className="main">
          {error && <div className="error-banner">{error}</div>}
          {visibleProjects.length === 0 ? (
            <div className="empty">
              {projects.length === 0
                ? 'No projects yet. Click "New Project" to register one.'
                : `No ${categoryTitle(activeCategory).toLowerCase()} yet.`}
            </div>
          ) : (
            <ProjectTable
              projects={visibleProjects}
              busyId={busyId}
              gitStatus={gitStatus}
              gitLoading={gitLoading}
              onStart={handleStart}
              onStop={handleStop}
              onShowWifi={(l) => setWifiShare(l)}
              onShowShare={(l) => setShareLaunch(l)}
              onShowBuilds={(p, l) => setBuildHistory({ projectId: p.id, launchId: l.id })}
              onRunCommand={handleRunCommand}
              onStopCommand={(p, cmd) => handleStopCommand(p.id, cmd)}
              onOpenCommandLogs={(p, cmd) => setLogsFor({ source: { id: cmd.id, name: cmd.name, kind: 'command' }, projectName: p.name })}
              onEdit={handleEdit}
              onDelete={handleDelete}
              onLogs={(launch, projectName) => setLogsFor({ source: { id: launch.id, name: launch.name, pid: launch.pid, kind: 'launch' }, projectName })}
              onSync={(p) => setGitModal({ project: p, mode: 'sync' })}
              onShowPull={(p) => setGitModal({ project: p, mode: 'pull' })}
              onShowChanges={(p) => setGitModal({ project: p, mode: 'changes' })}
              onGitRefresh={(p) => fetchGitStatus(p.id, true)}
              onReorder={handleReorder}
              onOpenFolder={handleOpenFolder}
            />
          )}
        </div>
      </div>
      {showForm && (
        <ProjectFormModal
          project={editing}
          projects={projects}
          defaultCategory={activeCategory === 'ALL' ? 'APPLICATION' : activeCategory}
          onClose={handleFormClose}
        />
      )}
      {logsFor && (
        <LogsDrawer
          source={logsFor.source}
          projectName={logsFor.projectName}
          command={logsFor.source.kind === 'command'
            ? projects.flatMap(p => p.commands ?? []).find(c => c.id === logsFor.source.id) ?? null
            : null}
          onStopCommand={(cmd) => handleStopCommand(cmd.projectId, cmd)}
          onClose={() => setLogsFor(null)}
        />
      )}
      {gitModal && (
        <GitSyncModal
          project={gitModal.project}
          status={gitStatus[gitModal.project.id] ?? null}
          mode={gitModal.mode}
          onGoSync={() => setGitModal({ project: gitModal.project, mode: 'sync' })}
          onRefresh={() => fetchGitStatus(gitModal.project.id, true)}
          onPulled={() => { refresh() }}
          staleBuilds={staleBuilds}
          buildsBusy={busyId === gitModal.project.id}
          onRunBuild={(cmd) => {
            const target = livePullProject ?? gitModal.project
            setGitModal(null)
            handleRunCommand(target, cmd)
          }}
          onClose={(changed) => {
            const id = gitModal.project.id
            setGitModal(null)
            if (changed) fetchGitStatus(id, true)
          }}
        />
      )}
      {showSettings && (
        <SettingsModal onClose={() => setShowSettings(false)} />
      )}
      {showPushControl && (
        <PushControlModal
          projects={projects}
          onClose={(changed) => {
            setShowPushControl(false)
            if (changed) { refresh(); refreshAllGit(projects.map(p => p.id), true) }
          }}
        />
      )}
      {showShareControl && (
        <ShareControlModal
          projects={projects}
          onClose={(changed) => {
            setShowShareControl(false)
            if (changed) refresh()
          }}
        />
      )}
      {wifiShare && (
        <WifiShareModal launch={wifiShare} onClose={() => setWifiShare(null)} />
      )}
      {shareLaunch && (
        <ShareModal
          launch={shareLaunch}
          onCreate={(ttl) => handleShareCreate(shareLaunch, ttl)}
          onStop={() => handleShareStop(shareLaunch)}
          onClose={() => setShareLaunch(null)}
        />
      )}
      {historyProject && historyLaunch && (
        <BuildHistoryModal
          project={historyProject}
          launch={historyLaunch}
          busy={busyId === historyProject.id}
          onRunCommand={handleRunCommand}
          onStopCommand={(p, cmd) => handleStopCommand(p.id, cmd)}
          onClose={() => setBuildHistory(null)}
        />
      )}
      {dialog && (
        <MessageDialog {...dialog} onClose={() => setDialog(null)} />
      )}
    </div>
  )
}
