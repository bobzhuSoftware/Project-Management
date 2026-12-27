import { useEffect, useRef, useState } from 'react'
import { logSourceApi, type LogFileEntry, type LogKind } from '../api'
import type { ProjectCommandDto } from '../types'

export interface LogSource {
  id: string
  name: string
  pid?: number | null
  kind: LogKind
}

interface Props {
  source: LogSource
  projectName: string
  /** Live state of the command being viewed (kind === 'command'); drives the status line and Stop button. */
  command?: ProjectCommandDto | null
  /** Identifies the current run (e.g. its start time) while one is alive; a new value reconnects the live stream. */
  runKey?: string | null
  onStopCommand?: (command: ProjectCommandDto) => void
  onClose: () => void
}

type Tab = 'live' | 'history'

/** Without output for this long a running command is flagged as possibly stuck. */
const IDLE_WARN_MS = 2 * 60 * 1000
/** History files are shown from their end, this many lines at a time. */
const HISTORY_PAGE = 2000

const ERROR_LINE = /\b(ERROR|FATAL|SEVERE|FAILED|FAILURE)\b|Exception\b|\bError:/
const WARN_LINE = /\bWARN(ING)?\b/

function lineLevel(line: string): '' | 'error' | 'warn' {
  if (ERROR_LINE.test(line)) return 'error'
  if (WARN_LINE.test(line)) return 'warn'
  return ''
}

/** Log lines with ERROR / WARN lines highlighted, narrowed to those containing {@code filter}. */
function LogLines({ lines, filter }: { lines: string[]; filter: string }) {
  const needle = filter.trim().toLowerCase()
  const shown = needle ? lines.filter(l => l.toLowerCase().includes(needle)) : lines
  if (needle && shown.length === 0) return <pre className="muted">No lines match "{filter.trim()}".</pre>
  return (
    <pre>
      {shown.map((l, i) => {
        const level = lineLevel(l)
        return <div key={i} className={level ? `log-line ${level}` : 'log-line'}>{l || ' '}</div>
      })}
    </pre>
  )
}

function formatSize(n: number): string {
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(1)} MB`
}

function formatSpan(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000))
  if (s < 60) return `${s}s`
  const m = Math.floor(s / 60)
  if (m < 60) return `${m}m ${s % 60}s`
  return `${Math.floor(m / 60)}h ${m % 60}m`
}

export function LogsDrawer({ source, projectName, command, runKey, onStopCommand, onClose }: Props) {
  const [tab, setTab] = useState<Tab>('live')
  const [lines, setLines] = useState<string[]>([])
  const [paused, setPaused] = useState(false)
  const [menu, setMenu] = useState<'copy' | 'download' | null>(null)
  const [copyStatus, setCopyStatus] = useState<string | null>(null)
  const [history, setHistory] = useState<LogFileEntry[]>([])
  const [selectedFile, setSelectedFile] = useState<string | null>(null)
  const [historyContent, setHistoryContent] = useState<string>('')
  const [historyLoading, setHistoryLoading] = useState(false)
  const [historyTail, setHistoryTail] = useState(HISTORY_PAGE)
  const [filter, setFilter] = useState('')
  const [now, setNow] = useState(() => Date.now())
  const paneRef = useRef<HTMLDivElement>(null)
  const pausedRef = useRef(false)

  const running = !!command?.running

  // The run the live stream is connected to. Follows runKey only to a new run, so a run that
  // stops keeps its output on screen instead of being swapped for the archived tail.
  const [streamRun, setStreamRun] = useState(runKey ?? null)
  useEffect(() => {
    if (runKey) setStreamRun(runKey)
  }, [runKey])
  useEffect(() => { pausedRef.current = paused }, [paused])

  // Tick once a second while a command runs so elapsed / idle times stay current.
  useEffect(() => {
    if (!running) return
    const t = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(t)
  }, [running])

  // Live SSE — only active on 'live' tab. Reconnects when a new run starts (streamRun changes).
  useEffect(() => {
    if (tab !== 'live') return
    setLines([])
    const es = new EventSource(logSourceApi.streamUrl(source.kind, source.id))
    // Every connection replays the whole buffer, so start over rather than append duplicates.
    es.onopen = () => setLines([])
    es.addEventListener('log', (ev: MessageEvent) => {
      setLines(prev => {
        const next = prev.length > 5000 ? prev.slice(prev.length - 5000) : prev.slice()
        next.push(ev.data as string)
        return next
      })
    })
    // The server ends the stream on purpose (process exited / archived tail sent); without closing,
    // EventSource would reconnect every few seconds and replay the same lines forever.
    es.addEventListener('end', () => es.close())
    es.onerror = () => { /* network hiccup: EventSource retries, onopen resets the lines */ }
    return () => es.close()
  }, [source.id, source.kind, tab, streamRun])

  // Load history file list when entering history tab.
  useEffect(() => {
    if (tab !== 'history') return
    logSourceApi.history(source.kind, source.id).then(setHistory).catch(() => setHistory([]))
  }, [source.id, source.kind, tab])

  // Load the tail of the selected file; "Load earlier lines" grows historyTail.
  useEffect(() => {
    if (tab !== 'history' || !selectedFile) { setHistoryContent(''); return }
    setHistoryLoading(true)
    logSourceApi.historyContent(source.kind, source.id, selectedFile, historyTail)
      .then(text => setHistoryContent(text))
      .catch(e => setHistoryContent(`Failed to load: ${e}`))
      .finally(() => setHistoryLoading(false))
  }, [source.id, source.kind, selectedFile, tab, historyTail])

  useEffect(() => {
    if (tab === 'live' && !pausedRef.current && paneRef.current) {
      paneRef.current.scrollTop = paneRef.current.scrollHeight
    }
  }, [lines, tab, filter])

  const historyLines = historyContent ? historyContent.split('\n') : []
  // Fewer lines than requested means the whole file is shown.
  const moreHistory = historyLines.length >= historyTail
  const shownTotal = tab === 'live' ? lines.length : historyLines.length
  const needle = filter.trim().toLowerCase()
  const shownCount = needle
    ? (tab === 'live' ? lines : historyLines).filter(l => l.toLowerCase().includes(needle)).length
    : shownTotal

  const flashCopyStatus = (msg: string) => {
    setCopyStatus(msg)
    setTimeout(() => setCopyStatus(null), 1500)
  }

  const copyAll = () => {
    const text = tab === 'live' ? lines.join('\n') : historyContent
    navigator.clipboard.writeText(text).catch(() => {})
  }

  const copyFull = async () => {
    setCopyStatus('Copying…')
    try {
      const text = await logSourceApi.latestContent(source.kind, source.id)
      await navigator.clipboard.writeText(text)
      flashCopyStatus('Copied')
    } catch {
      flashCopyStatus('Copy failed')
    }
  }

  const downloadVisible = () => {
    const stamp = new Date().toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15)
    const base = `${projectName}-${source.name}-${stamp}`.replace(/[\\/:*?"<>|\s]+/g, '_')
    const url = URL.createObjectURL(new Blob([lines.join('\n')], { type: 'text/plain;charset=utf-8' }))
    const a = document.createElement('a')
    a.href = url
    a.download = `${base}.log`
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
  }

  const idleMs = running && command?.lastOutputAt ? now - new Date(command.lastOutputAt).getTime() : 0
  const maybeStuck = idleMs >= IDLE_WARN_MS

  return (
    <>
      <div className="drawer-backdrop" onClick={onClose} />
      <div className="drawer">
        <div className="drawer-header">
          <h3>Logs — {projectName} / {source.name} {source.pid ? `(pid ${source.pid})` : ''}</h3>
          <div className="actions">
            {running && command && onStopCommand && (
              <button className="danger" onClick={() => onStopCommand(command)}
                title="Kill this command and all of its child processes">■ Stop</button>
            )}
            {tab === 'live' && (
              <>
                <button onClick={() => setPaused(p => !p)} title="Freeze / resume auto-scroll of the log pane">
                  {paused ? 'Resume scroll' : 'Pause scroll'}
                </button>
                <button onClick={() => setLines([])}>Clear</button>
                <div className="dl-menu">
                  <button className={menu === 'download' ? 'open' : ''}
                    onClick={() => setMenu(m => m === 'download' ? null : 'download')}>Download ▾</button>
                  {menu === 'download' && (
                    <>
                      <div className="dl-menu-backdrop" onClick={() => setMenu(null)} />
                      <div className="action-menu dl-menu-list">
                        <button disabled={lines.length === 0}
                          title="Save the log lines currently shown (last 5000)"
                          onClick={() => { downloadVisible(); setMenu(null) }}>Visible lines</button>
                        <a href={logSourceApi.downloadLatestUrl(source.kind, source.id)}
                          title="Download the complete on-disk log of this run"
                          onClick={() => setMenu(null)}>Full log file</a>
                      </div>
                    </>
                  )}
                </div>
                <div className="dl-menu">
                  <button className={menu === 'copy' ? 'open' : ''}
                    onClick={() => setMenu(m => m === 'copy' ? null : 'copy')}>{copyStatus ?? 'Copy ▾'}</button>
                  {menu === 'copy' && (
                    <>
                      <div className="dl-menu-backdrop" onClick={() => setMenu(null)} />
                      <div className="action-menu dl-menu-list">
                        <button disabled={lines.length === 0}
                          title="Copy the log lines currently shown (last 5000)"
                          onClick={() => { copyAll(); flashCopyStatus('Copied'); setMenu(null) }}>Visible lines</button>
                        <button
                          title="Copy the complete on-disk log of this run"
                          onClick={() => { void copyFull(); setMenu(null) }}>Full log file</button>
                      </div>
                    </>
                  )}
                </div>
              </>
            )}
            {tab === 'history' && selectedFile && (
              <a className="btn-link" href={logSourceApi.historyDownloadUrl(source.kind, source.id, selectedFile)}>Download</a>
            )}
            {tab === 'history' && <button onClick={copyAll}>Copy</button>}
            <button onClick={onClose}>Close</button>
          </div>
        </div>
        {source.kind === 'command' && command && (
          <div className={`drawer-status${maybeStuck ? ' warn' : ''}`}>
            {running
              ? <>
                  <span className="cmd-running-dot" /> Running
                  {command.startedAt && ` · ${formatSpan(now - new Date(command.startedAt).getTime())}`}
                  {command.lastOutputAt && ` · last output ${formatSpan(idleMs)} ago`}
                  {maybeStuck && ' — no output for a while, it may be stuck. Use Stop to kill it.'}
                </>
              : 'Not running'}
          </div>
        )}
        <div className="drawer-tabs">
          <button
            className={tab === 'live' ? 'tab active' : 'tab'}
            onClick={() => setTab('live')}>Live</button>
          <button
            className={tab === 'history' ? 'tab active' : 'tab'}
            onClick={() => { setTab('history'); setSelectedFile(null) }}>History</button>
        </div>
        <div className="log-filter">
          <input
            type="search"
            placeholder="Filter lines…"
            value={filter}
            onChange={e => setFilter(e.target.value)}
          />
          {needle && <span className="muted">{shownCount} of {shownTotal} lines</span>}
          <span className="log-legend"><span className="log-line error">error</span> <span className="log-line warn">warn</span></span>
        </div>
        {tab === 'live' && (
          <div className="log-pane" ref={paneRef}>
            {lines.length === 0
              ? <pre className="muted">Waiting for logs… (connecting to stream — if the project isn't running, the most recent log file will be shown)</pre>
              : <LogLines lines={lines} filter={filter} />}
          </div>
        )}
        {tab === 'history' && (
          <div className="log-history">
            <div className="log-history-list">
              {history.length === 0
                ? <div className="muted">No archived logs yet.</div>
                : history.map(f => (
                    <div
                      key={f.filename}
                      className={selectedFile === f.filename ? 'log-history-item selected' : 'log-history-item'}
                      onClick={() => { setSelectedFile(f.filename); setHistoryTail(HISTORY_PAGE) }}>
                      <div className="filename">{f.filename}</div>
                      <div className="meta">{formatSize(f.size)} · {new Date(f.modifiedAt).toLocaleString()}</div>
                    </div>
                  ))}
            </div>
            <div className="log-pane log-history-content">
              {!selectedFile
                ? <pre className="muted">Pick a file on the left to view its contents.</pre>
                : historyLoading && !historyContent
                  ? <pre className="muted">Loading…</pre>
                  : <>
                      {moreHistory && (
                        <button className="log-load-more" disabled={historyLoading}
                          onClick={() => setHistoryTail(t => t + HISTORY_PAGE)}>
                          {historyLoading ? 'Loading…' : `Showing the last ${historyLines.length} lines — load earlier lines`}
                        </button>
                      )}
                      <LogLines lines={historyLines} filter={filter} />
                    </>}
            </div>
          </div>
        )}
      </div>
    </>
  )
}
