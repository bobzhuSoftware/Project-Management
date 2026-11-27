import { useEffect, useState } from 'react'
import { extractError, scaffoldApi } from '../api'
import type { ScaffoldRuleDto, ScaffoldStack } from '../types'
import { normalizeCommand } from './ScaffoldPanel'

interface Props {
  onClose: () => void
}

interface RuleForm extends Omit<ScaffoldRuleDto, 'timeoutSeconds' | 'scriptNames'> {
  uid: string
  scriptNames: string
  timeoutSeconds: string
}

const STACKS: { value: ScaffoldStack; label: string }[] = [
  { value: 'MAVEN', label: 'Maven (pom.xml)' },
  { value: 'NPM', label: 'npm (package.json)' },
]

let uidSeq = 0
const toForm = (r: ScaffoldRuleDto): RuleForm => ({
  ...r,
  uid: `r-${++uidSeq}`,
  scriptNames: r.scriptNames ?? '',
  timeoutSeconds: r.timeoutSeconds != null ? String(r.timeoutSeconds) : '',
})

const ruleKey = (r: { stack: ScaffoldStack; command: string }) => `${r.stack}|${normalizeCommand(r.command)}`

export function ScaffoldRulesModal({ onClose }: Props) {
  const [rules, setRules] = useState<RuleForm[]>([])
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [info, setInfo] = useState<string | null>(null)

  useEffect(() => {
    scaffoldApi.rules()
      .then(rs => setRules(rs.map(toForm)))
      .catch(e => setError(extractError(e)))
      .finally(() => setLoading(false))
  }, [])

  const update = (idx: number, patch: Partial<RuleForm>) =>
    setRules(rs => rs.map((r, i) => (i === idx ? { ...r, ...patch } : r)))

  const addBlank = () => setRules(rs => [...rs, toForm({
    stack: 'NPM', name: '', command: '', requireStopped: false, script: true, enabled: true,
  })])

  /** Appends rules whose stack+command isn't in the list yet; reports how many were added. */
  const appendMissing = async (load: () => Promise<ScaffoldRuleDto[]>, what: string) => {
    setBusy(true); setError(null); setInfo(null)
    try {
      const incoming = await load()
      const have = new Set(rules.map(ruleKey))
      const fresh = incoming.filter(r => !have.has(ruleKey(r))).map(r => toForm({ ...r, id: null }))
      setRules(rs => [...rs, ...fresh])
      setInfo(fresh.length > 0
        ? `Added ${fresh.length} ${what} rule(s) — review them, then Save.`
        : `No new ${what} rules to add.`)
    } catch (e) {
      setError(extractError(e))
    } finally {
      setBusy(false)
    }
  }

  const save = async () => {
    setBusy(true); setError(null)
    try {
      const payload: ScaffoldRuleDto[] = rules.map((r, i) => {
        if (!r.name.trim()) throw new Error(`Rule #${i + 1} is missing a name.`)
        if (!r.command.trim()) throw new Error(`Rule #${i + 1} is missing a command.`)
        let timeoutSeconds: number | null = null
        if (r.timeoutSeconds.trim()) {
          const n = Number(r.timeoutSeconds.trim())
          if (!Number.isInteger(n) || n <= 0) throw new Error(`Rule #${i + 1} has an invalid timeout.`)
          timeoutSeconds = n
        }
        return {
          id: r.id ?? null,
          stack: r.stack,
          name: r.name.trim(),
          command: r.command.trim(),
          scriptNames: r.scriptNames.trim() || null,
          requireStopped: r.requireStopped,
          script: r.script,
          timeoutSeconds,
          enabled: r.enabled,
        }
      })
      await scaffoldApi.saveRules(payload)
      onClose()
    } catch (e) {
      setError(extractError(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="modal-backdrop">
      <div className="modal scaffold-rules-modal" onClick={e => e.stopPropagation()}>
        <h2>Quick setup rules</h2>
        {error && <div className="error-banner">{error}</div>}
        <div className="modal-body">
          <p className="muted" style={{ marginTop: 0, lineHeight: 1.6 }}>
            When a new project's folder is detected, each enabled rule becomes a suggested command for every matching
            Maven / npm folder (the root, or a first-level sub-folder such as <code>backend</code>).
            Variables: <code>{'${dir}'}</code> folder relative to the root (<code>.</code> for the root),
            {' '}<code>{'${label}'}</code> folder name (empty for the root), <code>{'${script}'}</code> npm script name
            (one suggestion per script, limited to the listed names). A command without <code>{'${dir}'}</code> runs inside
            the folder (<code>cd /d &lt;dir&gt; &amp;&amp; …</code>).
          </p>
          <div className="scaffold-controls" style={{ marginBottom: 10 }}>
            <button type="button" onClick={addBlank} disabled={loading || busy}>+ Add rule</button>
            <button type="button" onClick={() => appendMissing(scaffoldApi.defaultRules, 'built-in')} disabled={loading || busy}>
              Add built-in defaults
            </button>
            <button type="button" onClick={() => appendMissing(scaffoldApi.learnRules, 'learned')} disabled={loading || busy}
                    title="Generalise the Maven/npm commands of registered projects into rules">
              Learn from my projects
            </button>
          </div>
          {info && <div className="muted" style={{ marginBottom: 10 }}>{info}</div>}
          {loading && <div className="muted">Loading…</div>}
          {!loading && rules.length === 0 && <div className="muted">No rules. Detection will only use scripts and copying.</div>}
          {rules.map((r, i) => (
            <div className={`launch-editor-card open scaffold-rule${r.enabled ? '' : ' disabled'}`} key={r.uid}>
              <div className="launch-card-head" style={{ cursor: 'default' }}>
                <span className="launch-index">{i + 1}</span>
                <select value={r.stack} onChange={e => update(i, { stack: e.target.value as ScaffoldStack })}>
                  {STACKS.map(s => <option key={s.value} value={s.value}>{s.label}</option>)}
                </select>
                <input className="launch-name-input" value={r.name} placeholder="Name, e.g. Clean ${label}"
                       onChange={e => update(i, { name: e.target.value })} />
                <label className="checkbox-inline" title="Disabled rules are kept but not suggested">
                  <input type="checkbox" checked={r.enabled} style={{ width: 'auto' }}
                         onChange={e => update(i, { enabled: e.target.checked })} /> on
                </label>
                <button type="button" className="launch-remove-btn" title="Remove this rule"
                        onClick={() => setRules(rs => rs.filter((_, j) => j !== i))}>🗑</button>
              </div>
              <div className="launch-card-body">
                <label className="launch-field-label">Command template</label>
                <input className="mono" value={r.command} placeholder="e.g. npm --prefix ${dir} install"
                       onChange={e => update(i, { command: e.target.value })} />
                {r.command.includes('${script}') && (
                  <>
                    <label className="launch-field-label">npm scripts (comma-separated, blank = all)</label>
                    <input className="mono" value={r.scriptNames} placeholder="e.g. build,test,lint"
                           onChange={e => update(i, { scriptNames: e.target.value })} />
                  </>
                )}
                <div className="scaffold-controls" style={{ marginTop: 6 }}>
                  <label className="checkbox-inline">
                    <input type="checkbox" checked={r.requireStopped} style={{ width: 'auto' }}
                           onChange={e => update(i, { requireStopped: e.target.checked })} /> Require launches stopped
                  </label>
                  <label className="checkbox-inline">
                    <input type="checkbox" checked={r.script} style={{ width: 'auto' }}
                           onChange={e => update(i, { script: e.target.checked })} /> Script (background, streams logs)
                  </label>
                  <input className="mono" style={{ width: 120 }} value={r.timeoutSeconds}
                         placeholder={r.script ? 'max run (s)' : 'timeout (s)'}
                         onChange={e => update(i, { timeoutSeconds: e.target.value })} />
                </div>
              </div>
            </div>
          ))}
        </div>
        <div className="form-actions">
          <button onClick={onClose} disabled={busy}>Cancel</button>
          <button className="primary" onClick={save} disabled={busy || loading}>
            {busy ? 'Saving…' : 'Save rules'}
          </button>
        </div>
      </div>
    </div>
  )
}
