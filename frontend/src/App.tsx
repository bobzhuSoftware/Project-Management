import { useEffect, useMemo, useState } from 'react'
import { extractError, extractErrorCode, launchesApi, projectsApi } from './api'
import type { LaunchDto, ProjectCommandDto, ProjectDto } from './types'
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
import { useProjects } from './hooks/useProjects'
import { useGitStatus } from './hooks/useGitStatus'
import { useBusy } from './hooks/useBusy'
import { useConfirm } from './hooks/useConfirm'

const VALID_CATEGORIES: CategoryFilter[] = ['ALL', 'APPLICATION', 'DATABASE', 'SCRIPT', 'OTHER']
const SIDEBAR_MODE_KEY = 'pm.sidebarMode'

/** At most one modal is open at a time; the logs drawer and message dialog may sit on top of it. */
type Modal =
  | { kind: 'form'; project: ProjectDto | null }
  | { kind: 'git'; project: ProjectDto; mode: 'sync' | 'changes' | 'pull' }
  | { kind: 'settings' }
  | { kind: 'pushControl' }
  | { kind: 'shareControl' }
  | { kind: 'wifi'; launch: LaunchDto }
  | { kind: 'share'; launch: LaunchDto }
  | { kind: 'builds'; projectId: string; launchId: string }

function readHashCategory(): CategoryFilter {
  const h = window.location.hash.replace(/^#\/?/, '').toUpperCase()
  return (VALID_CATEGORIES as string[]).includes(h) ? (h as CategoryFilter) : 'ALL'
}

function readSidebarMode(): SidebarMode {
  const v = localStorage.getItem(SIDEBAR_MODE_KEY)
  return v === 'rail' ? 'rail' : 'expanded'
}

export function App() {
  const { projects, error, refresh } = useProjects()
  const { gitStatus, gitLoading, fetchGitStatus, refreshAllGit } = useGitStatus(projects)
  const { busy, runBusy } = useBusy()
  const confirm = useConfirm()
  const [modal, setModal] = useState<Modal | null>(null)
  const [logsFor, setLogsFor] = useState<{ source: LogSource; projectName: string } | null>(null)
  const [dialog, setDialog] = useState<DialogState | null>(null)
  const [activeCategory, setActiveCategory] = useState<CategoryFilter>(readHashCategory())
  const [sidebarMode, setSidebarMode] = useState<SidebarMode>(readSidebarMode())
  const [sidebarFloating, setSidebarFloating] = useState(false)

  const closeModal = () => setModal(null)
  const showError = (title: string, e: unknown) =>
    setDialog({ variant: 'error', title, message: extractError(e) })

  const handleStart = (launch: LaunchDto) => runBusy(launch.id, async () => {
    try { await launchesApi.start(launch.id); await refresh(); fetchGitStatus(launch.projectId, true) }
    catch (e) { showError(`Failed to start: ${launch.name}`, e) }
  })
  const handleStop = (launch: LaunchDto) => runBusy(launch.id, async () => {
    try { await launchesApi.stop(launch.id); await refresh(); fetchGitStatus(launch.projectId, true) }
    catch (e) { showError(`Failed to stop: ${launch.name}`, e) }
  })
  const handleShareCreate = async (launch: LaunchDto, ttlMinutes: number | null) => {
    await launchesApi.setReach(launch.id, 'INTERNET', ttlMinutes)
    const data = await refresh()
    const updated = data?.flatMap(p => p.launches ?? []).find(l => l.id === launch.id)
    // Show the new link, unless the user closed the dialog meanwhile.
    if (updated) setModal(m => m?.kind === 'share' && m.launch.id === launch.id ? { kind: 'share', launch: updated } : m)
  }
  const handleShareStop = async (launch: LaunchDto) => {
    await launchesApi.setReach(launch.id, 'LOCAL')
    await refresh()
    closeModal()
  }
  const openCommandLogs = (p: ProjectDto, command: ProjectCommandDto) =>
    setLogsFor({ source: { id: command.id, name: command.name, kind: 'command' }, projectName: p.name })
  const handleRunCommand = (p: ProjectDto, command: ProjectCommandDto) => runBusy(p.id, async () => {
    if (command.script) {
      // Long-running script: fire off in the background and open the logs drawer to watch it.
      try { await projectsApi.runCommand(p.id, command.id); openCommandLogs(p, command) }
      catch (e) { showError(`${command.name} failed to start: ${p.name}`, e) }
      return
    }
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
  })
  const handleStopCommand = async (projectId: string, command: ProjectCommandDto) => {
    const ok = await confirm({
      title: `Stop "${command.name}"?`,
      message: 'Its process and all child processes will be killed.',
      confirmLabel: 'Stop', danger: true,
    })
    if (!ok) return
    try { await projectsApi.stopCommand(projectId, command.id); await refresh() }
    catch (e) { showError(`Failed to stop: ${command.name}`, e) }
  }
  const handleDelete = async (p: ProjectDto) => {
    const ok = await confirm({
      title: `Delete "${p.name}"?`,
      message: 'The project, its launches, commands and build history are removed from PM. Files on disk are not touched.',
      confirmLabel: 'Delete', danger: true,
    })
    if (!ok) return
    await runBusy(p.id, async () => {
      try { await projectsApi.remove(p.id); await refresh() }
      catch (e) { showError(`Failed to delete: ${p.name}`, e) }
    })
  }
  const handleReorder = async (orderedIds: string[]) => {
    try { await projectsApi.reorder(orderedIds); await refresh() }
    catch (e) { showError('Failed to reorder', e) }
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

  useEffect(() => { localStorage.setItem(SIDEBAR_MODE_KEY, sidebarMode) }, [sidebarMode])

  const visibleProjects = useMemo(
    () => activeCategory === 'ALL' ? projects : projects.filter(p => p.category === activeCategory),
    [projects, activeCategory],
  )

  // Live copy of the project open in the git dialog: the dialog's own snapshot never updates,
  // but the refreshed list tells us which launches a pull just made stale.
  const gitModal = modal?.kind === 'git' ? modal : null
  const livePullProject = gitModal ? projects.find(p => p.id === gitModal.project.id) : undefined
  const staleBuilds = (livePullProject?.launches ?? [])
    .filter(l => l.build?.state === 'STALE')
    .map(l => ({
      launch: l,
      commands: (livePullProject?.commands ?? []).filter(c => c.buildForLaunchId === l.id),
    }))
  const buildsModal = modal?.kind === 'builds' ? modal : null
  const historyProject = buildsModal ? projects.find(p => p.id === buildsModal.projectId) : undefined
  const historyLaunch = historyProject?.launches.find(l => l.id === buildsModal?.launchId)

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
        onOpenSettings={() => setModal({ kind: 'settings' })}
        onOpenPushControl={() => setModal({ kind: 'pushControl' })}
        onOpenShareControl={() => setModal({ kind: 'shareControl' })}
      />
      <div className="app-main">
        <div className="header">
          <h1>{categoryTitle(activeCategory)}</h1>
          <button className="primary" onClick={() => setModal({ kind: 'form', project: null })}>+ New {activeCategory === 'ALL' ? 'Project' : categoryTitle(activeCategory).replace(/s$/, '')}</button>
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
              busy={busy}
              gitStatus={gitStatus}
              gitLoading={gitLoading}
              onStart={handleStart}
              onStop={handleStop}
              onShowWifi={(l) => setModal({ kind: 'wifi', launch: l })}
              onShowShare={(l) => setModal({ kind: 'share', launch: l })}
              onShowBuilds={(p, l) => setModal({ kind: 'builds', projectId: p.id, launchId: l.id })}
              onRunCommand={handleRunCommand}
              onStopCommand={(p, cmd) => handleStopCommand(p.id, cmd)}
              onOpenCommandLogs={openCommandLogs}
              onEdit={(p) => setModal({ kind: 'form', project: p })}
              onDelete={handleDelete}
              onLogs={(launch, projectName) => setLogsFor({ source: { id: launch.id, name: launch.name, pid: launch.pid, kind: 'launch' }, projectName })}
              onSync={(p) => setModal({ kind: 'git', project: p, mode: 'sync' })}
              onShowPull={(p) => setModal({ kind: 'git', project: p, mode: 'pull' })}
              onShowChanges={(p) => setModal({ kind: 'git', project: p, mode: 'changes' })}
              onGitRefresh={(p) => fetchGitStatus(p.id, true)}
              onReorder={handleReorder}
              onOpenFolder={handleOpenFolder}
            />
          )}
        </div>
      </div>
      {modal?.kind === 'form' && (
        <ProjectFormModal
          project={modal.project}
          projects={projects}
          defaultCategory={activeCategory === 'ALL' ? 'APPLICATION' : activeCategory}
          onClose={(changed) => { closeModal(); if (changed) refresh() }}
        />
      )}
      {logsFor && (
        <LogsDrawer
          source={logsFor.source}
          projectName={logsFor.projectName}
          command={logsFor.source.kind === 'command'
            ? projects.flatMap(p => p.commands ?? []).find(c => c.id === logsFor.source.id) ?? null
            : null}
          runKey={(() => {
            if (logsFor.source.kind === 'command') {
              const c = projects.flatMap(p => p.commands ?? []).find(x => x.id === logsFor.source.id)
              return c?.running ? c.startedAt ?? null : null
            }
            return projects.flatMap(p => p.launches).find(l => l.id === logsFor.source.id)?.startedAt ?? null
          })()}
          onStopCommand={(cmd) => handleStopCommand(cmd.projectId, cmd)}
          onClose={() => setLogsFor(null)}
        />
      )}
      {gitModal && (
        <GitSyncModal
          project={gitModal.project}
          status={gitStatus[gitModal.project.id] ?? null}
          mode={gitModal.mode}
          onGoSync={() => setModal({ kind: 'git', project: gitModal.project, mode: 'sync' })}
          onRefresh={() => fetchGitStatus(gitModal.project.id, true)}
          onPulled={() => { refresh() }}
          staleBuilds={staleBuilds}
          buildsBusy={busy.has(gitModal.project.id)}
          onRunBuild={(cmd) => {
            const target = livePullProject ?? gitModal.project
            closeModal()
            handleRunCommand(target, cmd)
          }}
          onClose={(changed) => {
            closeModal()
            if (changed) fetchGitStatus(gitModal.project.id, true)
          }}
        />
      )}
      {modal?.kind === 'settings' && <SettingsModal onClose={closeModal} />}
      {modal?.kind === 'pushControl' && (
        <PushControlModal
          projects={projects}
          onClose={(changed) => {
            closeModal()
            if (changed) { refresh(); refreshAllGit(projects.map(p => p.id), true) }
          }}
        />
      )}
      {modal?.kind === 'shareControl' && (
        <ShareControlModal projects={projects} onClose={(changed) => { closeModal(); if (changed) refresh() }} />
      )}
      {modal?.kind === 'wifi' && <WifiShareModal launch={modal.launch} onClose={closeModal} />}
      {modal?.kind === 'share' && (
        <ShareModal
          launch={modal.launch}
          onCreate={(ttl) => handleShareCreate(modal.launch, ttl)}
          onStop={() => handleShareStop(modal.launch)}
          onClose={closeModal}
        />
      )}
      {historyProject && historyLaunch && (
        <BuildHistoryModal
          project={historyProject}
          launch={historyLaunch}
          busy={busy.has(historyProject.id)}
          onRunCommand={handleRunCommand}
          onStopCommand={(p, cmd) => handleStopCommand(p.id, cmd)}
          onClose={closeModal}
        />
      )}
      {dialog && (
        <MessageDialog {...dialog} onClose={() => setDialog(null)} />
      )}
    </div>
  )
}
