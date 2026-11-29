import { Trash2 } from 'lucide-react'
import { type CompareOp, type Cond, type IndicatorMetadata, type Operand, type RuleSide, type RuleStrategySpec, type StopRule, type Timeframe, SESSION_CHOICES, TIMEFRAMES } from '../api'
import { Field, useApp } from '../ui'

export function emptySpec(name = 'My visual strategy'): RuleStrategySpec {
  const ema = (period: number): Operand => ({ kind: 'indicator', id: 'ema', params: { period }, output: 'value', timeframe: null, barsAgo: 0 })
  return {
    formatVersion: 1, name, entryTimeframe: 'M15',
    long: { condition: { kind: 'all', conditions: [{ kind: 'crossAbove', left: ema(20), right: ema(50) }] }, stop: { kind: 'atr', multiple: 2, period: 14 }, rewardRisk: 2, riskPercent: null },
    short: null, exitLong: null, exitShort: null,
  }
}

function defaultSide(): RuleSide {
  return { condition: { kind: 'all', conditions: [] }, stop: { kind: 'atr', multiple: 2, period: 14 }, rewardRisk: 2, riskPercent: null }
}

const OPS: { op: CompareOp; label: string }[] = [{ op: 'GT', label: '>' }, { op: 'GTE', label: '>=' }, { op: 'LT', label: '<' }, { op: 'LTE', label: '<=' }]

const LEAF_TEMPLATES: { label: string; make: (ind: IndicatorMetadata[]) => Cond }[] = [
  { label: 'Comparison', make: () => ({ kind: 'compare', left: { kind: 'price', field: 'CLOSE', timeframe: null, barsAgo: 0 }, op: 'GT', right: { kind: 'indicator', id: 'ema', params: { period: 50 }, output: 'value', timeframe: null, barsAgo: 0 } }) },
  { label: 'Crosses above', make: () => ({ kind: 'crossAbove', left: { kind: 'price', field: 'CLOSE', timeframe: null, barsAgo: 0 }, right: { kind: 'indicator', id: 'ema', params: { period: 50 }, output: 'value', timeframe: null, barsAgo: 0 } }) },
  { label: 'Crosses below', make: () => ({ kind: 'crossBelow', left: { kind: 'price', field: 'CLOSE', timeframe: null, barsAgo: 0 }, right: { kind: 'indicator', id: 'ema', params: { period: 50 }, output: 'value', timeframe: null, barsAgo: 0 } }) },
  { label: 'Session', make: () => ({ kind: 'session', choice: 3 }) },
  { label: 'Market structure', make: () => ({ kind: 'structure', bullish: true, timeframe: null, left: 5, right: 3 }) },
  { label: 'AND group', make: () => ({ kind: 'all', conditions: [] }) },
  { label: 'OR group', make: () => ({ kind: 'any', conditions: [] }) },
]

function TfSelect({ value, onChange, allowEntry = true }: { value: Timeframe | null; onChange: (t: Timeframe | null) => void; allowEntry?: boolean }) {
  return (
    <select className="field" value={value ?? ''} onChange={e => onChange(e.target.value ? e.target.value as Timeframe : null)} aria-label="Timeframe">
      {allowEntry && <option value="">entry tf</option>}
      {TIMEFRAMES.map(t => <option key={t} value={t}>{t}</option>)}
    </select>
  )
}

function OperandEditor({ value, onChange }: { value: Operand; onChange: (o: Operand) => void }) {
  const { indicators } = useApp()
  const numeric = indicators.filter(i => i.outputs.length > 0)
  const setKind = (k: Operand['kind']) => onChange(
    k === 'price' ? { kind: 'price', field: 'CLOSE', timeframe: null, barsAgo: 0 }
      : k === 'const' ? { kind: 'const', value: 50 }
      : { kind: 'indicator', id: 'ema', params: { period: 50 }, output: 'value', timeframe: null, barsAgo: 0 })
  return (
    <div className="flex items-center gap-1 flex-wrap">
      <select className="field" value={value.kind} onChange={e => setKind(e.target.value as Operand['kind'])} aria-label="Operand type">
        <option value="price">Price</option><option value="indicator">Indicator</option><option value="const">Number</option>
      </select>
      {value.kind === 'const' && <input className="field num w-24" type="number" step="any" value={value.value} onChange={e => onChange({ ...value, value: Number(e.target.value) })} aria-label="Number" />}
      {value.kind === 'price' && <>
        <select className="field" value={value.field} onChange={e => onChange({ ...value, field: e.target.value as typeof value.field })} aria-label="Price field">
          {['OPEN', 'HIGH', 'LOW', 'CLOSE'].map(f => <option key={f} value={f}>{f.toLowerCase()}</option>)}
        </select>
        <TfSelect value={value.timeframe} onChange={t => onChange({ ...value, timeframe: t })} />
      </>}
      {value.kind === 'indicator' && (() => {
        const meta = numeric.find(i => i.id === value.id)
        return <>
          <select className="field" value={value.id} aria-label="Indicator" onChange={e => {
            const m = numeric.find(i => i.id === e.target.value)!
            onChange({ ...value, id: m.id, params: Object.fromEntries(m.parameters.map(p => [p.key, p.default])), output: m.outputs[0].key })
          }}>
            {numeric.map(i => <option key={i.id} value={i.id}>{i.id.toUpperCase()}</option>)}
          </select>
          {meta?.parameters.map(p => (
            <input key={p.key} className="field num w-16" type="number" title={p.label} aria-label={p.label} step={p.integer ? 1 : 0.1} min={p.min} max={p.max}
              value={value.params[p.key] ?? p.default} onChange={e => onChange({ ...value, params: { ...value.params, [p.key]: Number(e.target.value) } })} />
          ))}
          {meta && meta.outputs.length > 1 && (
            <select className="field" value={value.output} onChange={e => onChange({ ...value, output: e.target.value })} aria-label="Output">
              {meta.outputs.map(o => <option key={o.key} value={o.key}>{o.label}</option>)}
            </select>
          )}
          <TfSelect value={value.timeframe} onChange={t => onChange({ ...value, timeframe: t })} />
        </>
      })()}
      {value.kind !== 'const' && (
        <label className="flex items-center gap-1 label" title="Use the value from this many closed bars earlier">
          <input className="field num w-12" type="number" min={0} max={500} value={value.barsAgo} onChange={e => onChange({ ...value, barsAgo: Math.max(0, Number(e.target.value)) })} aria-label="Bars ago" />bars ago
        </label>
      )}
    </div>
  )
}

export function CondEditor({ value, onChange, onRemove, depth = 0 }: { value: Cond; onChange: (c: Cond) => void; onRemove?: () => void; depth?: number }) {
  const { indicators } = useApp()
  const remove = onRemove && <button className="btn btn-ghost btn-icon shrink-0" aria-label="Remove condition" title="Remove" onClick={onRemove}><Trash2 size={12} /></button>
  if (value.kind === 'all' || value.kind === 'any') {
    return (
      <div className={`border rounded-[3px] p-2 flex flex-col gap-1.5 ${depth % 2 ? 'border-line bg-panel' : 'border-line bg-panel-2/40'}`}>
        <div className="flex items-center gap-2">
          <select className="field font-medium" value={value.kind} onChange={e => onChange({ kind: e.target.value as 'all' | 'any', conditions: value.conditions })} aria-label="Group type">
            <option value="all">ALL of (AND)</option><option value="any">ANY of (OR)</option>
          </select>
          <span className="label flex-1">{value.conditions.length === 0 ? 'empty group' : `${value.conditions.length} condition(s)`}</span>
          <select className="field" value="" aria-label="Add condition" onChange={e => {
            const t = LEAF_TEMPLATES[Number(e.target.value)]
            if (t) onChange({ ...value, conditions: [...value.conditions, t.make(indicators)] })
          }}>
            <option value="">+ Add condition</option>
            {LEAF_TEMPLATES.map((t, i) => <option key={t.label} value={i}>{t.label}</option>)}
          </select>
          {remove}
        </div>
        {value.conditions.map((c, i) => (
          <CondEditor key={i} value={c} depth={depth + 1}
            onChange={n => onChange({ ...value, conditions: value.conditions.map((x, k) => k === i ? n : x) })}
            onRemove={() => onChange({ ...value, conditions: value.conditions.filter((_, k) => k !== i) })} />
        ))}
      </div>
    )
  }
  if (value.kind === 'not') {
    return (
      <div className="flex items-start gap-2">
        <span className="font-medium pt-1">NOT</span>
        <div className="flex-1"><CondEditor value={value.condition} depth={depth} onChange={c => onChange({ kind: 'not', condition: c })} /></div>
        <button className="btn" onClick={() => onChange(value.condition)} title="Remove the NOT">Un-negate</button>
        {remove}
      </div>
    )
  }
  const negate = <button className="btn shrink-0" title="Negate this condition" onClick={() => onChange({ kind: 'not', condition: value })}>NOT</button>
  return (
    <div className="flex items-center gap-1.5 flex-wrap border border-line rounded-[3px] p-1.5 bg-panel">
      {(value.kind === 'compare' || value.kind === 'crossAbove' || value.kind === 'crossBelow') && <>
        <OperandEditor value={value.left} onChange={o => onChange({ ...value, left: o })} />
        {value.kind === 'compare'
          ? <select className="field font-medium" value={value.op} onChange={e => onChange({ ...value, op: e.target.value as CompareOp })} aria-label="Operator">{OPS.map(o => <option key={o.op} value={o.op}>{o.label}</option>)}</select>
          : <select className="field font-medium" value={value.kind} onChange={e => onChange({ kind: e.target.value as 'crossAbove' | 'crossBelow', left: value.left, right: value.right })} aria-label="Cross direction">
              <option value="crossAbove">crosses above</option><option value="crossBelow">crosses below</option>
            </select>}
        <OperandEditor value={value.right} onChange={o => onChange({ ...value, right: o })} />
      </>}
      {value.kind === 'session' && <>
        <span>Session open:</span>
        <select className="field" value={value.choice} onChange={e => onChange({ ...value, choice: Number(e.target.value) })} aria-label="Session">
          {SESSION_CHOICES.map((s, i) => <option key={s} value={i}>{s}</option>)}
        </select>
      </>}
      {value.kind === 'structure' && <>
        <span>Latest BOS/CHoCH on</span>
        <TfSelect value={value.timeframe} onChange={t => onChange({ ...value, timeframe: t })} />
        <span>is</span>
        <select className="field" value={value.bullish ? 'bull' : 'bear'} onChange={e => onChange({ ...value, bullish: e.target.value === 'bull' })} aria-label="Structure direction">
          <option value="bull">bullish</option><option value="bear">bearish</option>
        </select>
        <span className="label">swings</span>
        <input className="field num w-12" type="number" min={1} max={50} value={value.left} onChange={e => onChange({ ...value, left: Number(e.target.value) })} aria-label="Swing bars left" title="Swing bars left" />
        <input className="field num w-12" type="number" min={1} max={50} value={value.right} onChange={e => onChange({ ...value, right: Number(e.target.value) })} aria-label="Swing confirmation bars" title="Swing confirmation bars" />
      </>}
      <div className="flex-1" />
      {negate}
      {remove}
    </div>
  )
}

function StopEditor({ value, onChange }: { value: StopRule; onChange: (s: StopRule) => void }) {
  return (
    <div className="flex items-center gap-1.5 flex-wrap">
      <select className="field" value={value.kind} onChange={e => onChange(e.target.value === 'atr' ? { kind: 'atr', multiple: 2, period: 14 } : { kind: 'swing', left: 5, right: 3, bufferAtr: 0.2 })} aria-label="Stop type">
        <option value="atr">ATR multiple</option><option value="swing">Beyond last confirmed swing</option>
      </select>
      {value.kind === 'atr' ? <>
        <input className="field num w-16" type="number" step={0.1} value={value.multiple} onChange={e => onChange({ ...value, multiple: Number(e.target.value) })} aria-label="ATR multiple" title="ATR multiple" />
        <span className="label">x ATR</span>
        <input className="field num w-14" type="number" value={value.period} onChange={e => onChange({ ...value, period: Number(e.target.value) })} aria-label="ATR period" title="ATR period" />
      </> : <>
        <span className="label">swing</span>
        <input className="field num w-12" type="number" value={value.left} onChange={e => onChange({ ...value, left: Number(e.target.value) })} aria-label="Swing left" title="Swing bars left" />
        <input className="field num w-12" type="number" value={value.right} onChange={e => onChange({ ...value, right: Number(e.target.value) })} aria-label="Swing right" title="Swing confirmation bars" />
        <span className="label">buffer</span>
        <input className="field num w-16" type="number" step={0.05} value={value.bufferAtr} onChange={e => onChange({ ...value, bufferAtr: Number(e.target.value) })} aria-label="Buffer ATR" title="Buffer in ATR" />
        <span className="label">ATR</span>
      </>}
    </div>
  )
}

function SideEditor({ title, value, onChange }: { title: string; value: RuleSide | null; onChange: (s: RuleSide | null) => void }) {
  return (
    <div className="border border-line rounded-[3px]">
      <div className="flex items-center gap-2 px-2.5 h-8 border-b border-line">
        <label className="flex items-center gap-2 font-medium flex-1"><input type="checkbox" checked={value !== null} onChange={e => onChange(e.target.checked ? defaultSide() : null)} />{title}</label>
      </div>
      {value && (
        <div className="p-2.5 flex flex-col gap-2">
          <CondEditor value={value.condition} onChange={c => onChange({ ...value, condition: c })} />
          <div className="grid grid-cols-[1fr_120px_120px] gap-2 items-end">
            <Field label="Stop loss"><StopEditor value={value.stop} onChange={s => onChange({ ...value, stop: s })} /></Field>
            <Field label="Reward : risk"><input className="field num" type="number" step={0.1} value={value.rewardRisk} onChange={e => onChange({ ...value, rewardRisk: Number(e.target.value) })} /></Field>
            <Field label="Risk % (blank = backtest)"><input className="field num" type="number" step={0.1} value={value.riskPercent ?? ''} onChange={e => onChange({ ...value, riskPercent: e.target.value === '' ? null : Number(e.target.value) })} /></Field>
          </div>
        </div>
      )}
    </div>
  )
}

function ExitEditor({ title, value, onChange }: { title: string; value: Cond | null; onChange: (c: Cond | null) => void }) {
  return (
    <div className="border border-line rounded-[3px]">
      <div className="flex items-center gap-2 px-2.5 h-8 border-b border-line">
        <label className="flex items-center gap-2 flex-1"><input type="checkbox" checked={value !== null} onChange={e => onChange(e.target.checked ? { kind: 'all', conditions: [] } : null)} />{title}</label>
      </div>
      {value && <div className="p-2.5"><CondEditor value={value} onChange={onChange} /></div>}
    </div>
  )
}

export function RuleBuilder({ value, onChange }: { value: RuleStrategySpec; onChange: (s: RuleStrategySpec) => void }) {
  return (
    <div className="flex flex-col gap-2.5">
      <div className="grid grid-cols-[1fr_160px] gap-2">
        <div className="label leading-snug self-end">Rules are evaluated on each CLOSED candle of the entry timeframe. Indicators and prices on other timeframes use their latest closed candle. Entries fill at the next bar's open.</div>
        <Field label="Entry timeframe"><TfSelect value={value.entryTimeframe} allowEntry={false} onChange={t => onChange({ ...value, entryTimeframe: t ?? 'M15' })} /></Field>
      </div>
      <SideEditor title="Long entries" value={value.long} onChange={s => onChange({ ...value, long: s })} />
      <SideEditor title="Short entries" value={value.short} onChange={s => onChange({ ...value, short: s })} />
      <ExitEditor title="Exit long early when..." value={value.exitLong} onChange={c => onChange({ ...value, exitLong: c })} />
      <ExitEditor title="Exit short early when..." value={value.exitShort} onChange={c => onChange({ ...value, exitShort: c })} />
      <div className="label">Stops and targets always apply. The same execution engine runs coded and visual strategies.</div>
    </div>
  )
}
