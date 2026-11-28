import { useEffect, useMemo, useState } from 'react'
import { Copy, Download, Plus, Trash2, Upload } from 'lucide-react'
import { strategyApi, type StrategyDef, type StrategyParam } from '../api'
import { formatDateTime } from '../format'
import { Empty, ErrorBox, Field, Loading, Notice, Panel, useApp, useAsync } from '../ui'

export function ParamInput({ spec, value, onChange }: { spec: StrategyParam; value: number; onChange: (v: number) => void }) {
  if (spec.choices.length > 0) {
    return (
      <select className="field" value={value} onChange={e => onChange(Number(e.target.value))} title={spec.description}>
        {spec.choices.map((c, i) => <option key={c} value={i}>{c}</option>)}
      </select>
    )
  }
  return <input className="field num" type="number" step={spec.integer ? 1 : 0.05} min={spec.min} max={spec.max} value={value} title={spec.description}
    onChange={e => onChange(Number(e.target.value))} />
}

export function defaults(def: StrategyDef): Record<string, number> {
  return Object.fromEntries(def.parameters.map(p => [p.key, p.default]))
}

interface Draft { id: string; name: string; strategyId: string; params: Record<string, number>; notes: string }

export function Strategies({ navigate }: { navigate: (p: string) => void }) {
  const { settings, notify } = useApp()
  const defs = useAsync(() => strategyApi.strategies(), [])
  const configs = useAsync(() => strategyApi.configs(), [])
  const [draft, setDraft] = useState<Draft | null>(null)
  const [error, setError] = useState<string | null>(null)

  const def = useMemo(() => defs.data?.find(d => d.id === draft?.strategyId), [defs.data, draft?.strategyId])
  useEffect(() => { setError(null) }, [draft?.id])

  const startNew = (d: StrategyDef) => setDraft({ id: '', name: `${d.name} (custom)`, strategyId: d.id, params: defaults(d), notes: '' })
  const save = async (copy = false) => {
    if (!draft) return
    try {
      const saved = await strategyApi.saveConfig({ ...draft, id: copy ? '' : draft.id, name: copy ? `${draft.name} (copy)` : draft.name })
      setDraft({ id: saved.id, name: saved.name, strategyId: saved.strategyId, params: saved.params, notes: saved.notes })
      configs.reload(); notify(copy ? 'Configuration duplicated' : 'Configuration saved'); setError(null)
    } catch (e) { setError((e as Error).message) }
  }
  const exportJson = () => {
    if (!draft) return
    const blob = new Blob([JSON.stringify({ format: 'yvedge-strategy-config', version: 1, name: draft.name, strategyId: draft.strategyId, strategyVersion: def?.version, params: draft.params, notes: draft.notes }, null, 2)], { type: 'application/json' })
    const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = `${draft.name.replace(/[^\w-]+/g, '_')}.json`; a.click()
  }
  const importJson = async (f: File | undefined) => {
    if (!f) return
    try {
      const j = JSON.parse(await f.text())
      if (j.format !== 'yvedge-strategy-config' || typeof j.strategyId !== 'string' || typeof j.params !== 'object') throw new Error('Not a YvEdge strategy configuration file')
      const d = defs.data?.find(x => x.id === j.strategyId)
      if (!d) throw new Error(`Unknown strategy ${j.strategyId}`)
      const params: Record<string, number> = { ...defaults(d) }
      for (const p of d.parameters) if (typeof j.params[p.key] === 'number') params[p.key] = j.params[p.key]
      setDraft({ id: '', name: String(j.name ?? 'Imported'), strategyId: d.id, params, notes: String(j.notes ?? '') })
      if (j.strategyVersion && j.strategyVersion !== d.version) notify(`File was made for version ${j.strategyVersion} of this strategy; current version is ${d.version}`, 'error')
    } catch (e) { setError((e as Error).message) }
  }

  if (defs.loading && !defs.data) return <Loading />
  if (defs.error) return <div className="p-3"><ErrorBox message={defs.error} onRetry={defs.reload} /></div>

  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1200px] mx-auto grid grid-cols-[360px_1fr] gap-3">
        <div className="flex flex-col gap-3">
          <Panel title="Reference strategies">
            <div className="flex flex-col">
              {defs.data!.map(d => (
                <div key={d.id} className="p-2.5 border-b border-line last:border-0">
                  <div className="flex items-center gap-2"><span className="font-medium flex-1">{d.name}</span><span className="label">v{d.version}</span>
                    <button className="btn" onClick={() => startNew(d)}><Plus size={12} />Configure</button></div>
                  <div className="text-muted mt-1 leading-snug">{d.description}</div>
                </div>
              ))}
            </div>
          </Panel>
          <Panel title="Saved configurations" actions={<label className="btn btn-ghost cursor-pointer" title="Import JSON"><Upload size={13} /><input type="file" accept="application/json" className="hidden" onChange={e => importJson(e.target.files?.[0])} /></label>}>
            {(configs.data ?? []).length === 0 ? <div className="h-24"><Empty title="No saved configurations" /></div> : (
              <table className="data-table">
                <tbody>
                  {configs.data!.map(c => (
                    <tr key={c.id} className={`cursor-pointer ${draft?.id === c.id ? 'selected' : ''}`} onClick={() => setDraft({ id: c.id, name: c.name, strategyId: c.strategyId, params: c.params, notes: c.notes })}>
                      <td><div className="font-medium">{c.name}</div><div className="label">{defs.data!.find(d => d.id === c.strategyId)?.name} · {formatDateTime(c.updatedAt, settings.timeZone)}</div></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </Panel>
        </div>
        <Panel title={draft ? (draft.id ? 'Edit configuration' : 'New configuration') : 'Configuration'}>
          {!draft || !def ? <div className="h-64"><Empty title="Select a strategy to configure">All parameters are editable and saved locally. Defaults are the reference values from the product specification, not optimised values.</Empty></div> : (
            <div className="p-3 flex flex-col gap-3">
              <div className="grid grid-cols-2 gap-3">
                <Field label="Name"><input className="field" value={draft.name} onChange={e => setDraft({ ...draft, name: e.target.value })} /></Field>
                <Field label="Strategy"><input className="field" value={`${def.name} (v${def.version})`} readOnly /></Field>
              </div>
              <div className="grid grid-cols-3 gap-x-3 gap-y-2">
                {def.parameters.map(p => (
                  <Field key={p.key} label={p.label} hint={p.description || undefined}>
                    <ParamInput spec={p} value={draft.params[p.key] ?? p.default} onChange={v => setDraft({ ...draft, params: { ...draft.params, [p.key]: v } })} />
                  </Field>
                ))}
              </div>
              <Field label="Notes"><textarea className="field" rows={3} value={draft.notes} onChange={e => setDraft({ ...draft, notes: e.target.value })} /></Field>
              {error && <ErrorBox message={error} />}
              <div className="flex gap-2 flex-wrap">
                <button className="btn btn-primary" onClick={() => save(false)}>Save</button>
                {draft.id && <button className="btn" onClick={() => save(true)}><Copy size={12} />Duplicate</button>}
                <button className="btn" onClick={() => setDraft({ ...draft, params: defaults(def) })}>Reset to defaults</button>
                <button className="btn" onClick={exportJson}><Download size={12} />Export JSON</button>
                <button className="btn" onClick={() => navigate('backtest')}>Go to Backtesting</button>
                <div className="flex-1" />
                {draft.id && <button className="btn" onClick={async () => { if (window.confirm(`Delete "${draft.name}"?`)) { await strategyApi.deleteConfig(draft.id); setDraft(null); configs.reload() } }}><Trash2 size={12} />Delete</button>}
              </div>
              <Notice>Tune parameters on an in-sample period only, and judge them on an out-of-sample period you have not looked at. Backtesting offers both splits.</Notice>
              <Notice kind="warn">The visual (no-code) strategy builder is not implemented yet. It is planned for Phase 4; see doc/KNOWN_LIMITATIONS.md.</Notice>
            </div>
          )}
        </Panel>
      </div>
    </div>
  )
}
