import { useState } from 'react'
import { extractError, scaffoldApi } from '../api'
import type { ProjectDto, ScaffoldDraft, ScaffoldSource } from '../types'

export const normalizeCommand = (s?: string | null) => (s ?? '').trim().replace(/\s+/g, ' ').toLowerCase()

interface Props {
  rootDirectory: string
  projects: ProjectDto[]
  /** The project being edited, excluded from the copy-from list. */
  currentProjectId?: string
  /** Normalized start commands / commands already in the form; matching suggestions are skipped. */
  existingLaunchCommands: string[]
  existingCommands: string[]
  onApply: (draft: ScaffoldDraft, launchIdx: number[], commandIdx: number[]) => void
}

const SOURCE_LABEL: Record<ScaffoldSource, string> = {
  COPY: 'copied',
  SCRIPT: 'script',
  RULE: 'rule',
}

export function ScaffoldPanel({ rootDirectory, projects, currentProjectId, existingLaunchCommands, existingCommands, onApply }: Props) {
  const [copyFrom, setCopyFrom] = useState('')
  const [draft, setDraft] = useState<ScaffoldDraft | null>(null)
  const [selLaunches, setSelLaunches] = useState<Set<number>>(new Set())
  const [selCommands, setSelCommands] = useState<Set<number>>(new Set())
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const launchExists = (cmd: string) => existingLaunchCommands.includes(normalizeCommand(cmd))
  const commandExists = (cmd: string) => existingCommands.includes(normalizeCommand(cmd))

  const detect = async () => {
    setBusy(true); setError(null)
    try {
      const d = await scaffoldApi.preview(rootDirectory.trim(), copyFrom || null)
      setDraft(d)
      setSelLaunches(new Set(d.launches.map((l, i) => (launchExists(l.startCommand) ? -1 : i)).filter(i => i >= 0)))
      setSelCommands(new Set(d.commands.map((c, i) => (commandExists(c.command) ? -1 : i)).filter(i => i >= 0)))
    } catch (e) {
      setError(extractError(e))
      setDraft(null)
    } finally {
      setBusy(false)
    }
  }

  const toggle = (set: Set<number>, setter: (s: Set<number>) => void, i: number) => {
    const next = new Set(set)
    if (next.has(i)) next.delete(i); else next.add(i)
    setter(next)
  }

  const apply = () => {
    if (!draft) return
    onApply(draft, [...selLaunches].sort((a, b) => a - b), [...selCommands].sort((a, b) => a - b))
    setDraft(null)
  }

  const launchName = (key?: string | null) => draft?.launches.find(l => l.key === key)?.name
  const copyOptions = projects.filter(p => p.id !== currentProjectId)

  return (
    <div className="scaffold-panel">
      <div className="launches-editor-head">
        <div className="launches-editor-title">
          <span className="launches-editor-label">Quick setup</span>
        </div>
        <div className="scaffold-controls">
          <select value={copyFrom} onChange={e => setCopyFrom(e.target.value)} title="Also copy launches and commands from another project">
            <option value="">Don't copy from a project</option>
            {copyOptions.map(p => <option key={p.id} value={p.id}>Copy from: {p.name}</option>)}
          </select>
          <button type="button" className="primary" onClick={detect} disabled={busy || !rootDirectory.trim()}>
            {busy ? 'Detecting…' : 'Detect'}
          </button>
        </div>
      </div>
      <div className="launches-editor-hint muted">
        Suggests launches from start-/stop-/build- scripts in the root folder, commands from Maven/npm folders
        (rules are editable in ⚙ Settings), and optionally copies another project's launches and commands with paths re-pointed.
      </div>
      {error && <div className="error-banner">{error}</div>}
      {draft && (
        <div className="scaffold-draft">
          {draft.stacks.length > 0 && (
            <div className="muted">
              Detected: {draft.stacks.map(s => `${s.stack === 'MAVEN' ? 'Maven' : 'npm'} (${s.dir === '.' ? 'root' : s.dir})`).join(', ')}
            </div>
          )}
          {draft.warnings.map((w, i) => <div key={i} className="scaffold-warning">{w}</div>)}

          {draft.launches.length > 0 && <div className="launch-field-label">Launches</div>}
          {draft.launches.map((l, i) => {
            const exists = launchExists(l.startCommand)
            return (
              <label key={l.key} className={`scaffold-item${exists ? ' exists' : ''}`}>
                <input type="checkbox" disabled={exists} checked={selLaunches.has(i)}
                       onChange={() => toggle(selLaunches, setSelLaunches, i)} />
                <span className={`scaffold-source ${l.source}`}>{SOURCE_LABEL[l.source]}</span>
                <span className="scaffold-name">{l.name}</span>
                <span className="scaffold-cmd mono">
                  {l.startCommand}
                  {l.stopCommand ? ` · stop: ${l.stopCommand}` : ''}
                  {l.ports.length > 0 ? ` · ports: ${l.ports.join(', ')}` : ''}
                </span>
                {exists && <span className="muted">already added</span>}
              </label>
            )
          })}

          {draft.commands.length > 0 && <div className="launch-field-label">Commands</div>}
          {draft.commands.map((c, i) => {
            const exists = commandExists(c.command)
            const flags = [
              c.script ? 'script' : null,
              c.requireStopped ? 'needs stopped' : null,
              c.buildForLaunchKey ? `builds ${launchName(c.buildForLaunchKey) ?? 'launch'}` : null,
            ].filter(Boolean).join(' · ')
            return (
              <label key={i} className={`scaffold-item${exists ? ' exists' : ''}`}>
                <input type="checkbox" disabled={exists} checked={selCommands.has(i)}
                       onChange={() => toggle(selCommands, setSelCommands, i)} />
                <span className={`scaffold-source ${c.source}`}>{SOURCE_LABEL[c.source]}</span>
                <span className="scaffold-name">{c.name}</span>
                <span className="scaffold-cmd mono">{c.command}{flags ? ` · ${flags}` : ''}</span>
                {exists && <span className="muted">already added</span>}
              </label>
            )
          })}

          {draft.launches.length === 0 && draft.commands.length === 0 && (
            <div className="muted">Nothing to suggest for this folder.</div>
          )}
          <div className="scaffold-actions">
            <button type="button" onClick={() => setDraft(null)}>Dismiss</button>
            <button type="button" className="primary" onClick={apply}
                    disabled={selLaunches.size + selCommands.size === 0}>
              Add selected ({selLaunches.size + selCommands.size})
            </button>
          </div>
        </div>
      )}
    </div>
  )
}
