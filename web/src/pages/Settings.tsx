import { useState } from 'react'
import { api, type Instrument } from '../api'
import { Field, Notice, Panel, useApp } from '../ui'

const ZONES = ['UTC', 'Europe/London', 'Europe/Paris', 'Africa/Kinshasa', 'Africa/Lubumbashi', 'America/New_York', 'America/Chicago', 'Asia/Tokyo', 'Asia/Dubai', 'Australia/Sydney']

export function Settings() {
  const { settings, updateSettings, instruments, reloadInstruments, notify } = useApp()
  const [zone, setZone] = useState(settings.timeZone)
  const validZone = (() => { try { new Intl.DateTimeFormat('en', { timeZone: zone }); return true } catch { return false } })()

  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1000px] mx-auto flex flex-col gap-3">
        <Panel title="Display">
          <div className="p-2.5 grid grid-cols-3 gap-3 items-end">
            <Field label="Display time zone" hint="Data is always stored in UTC. This only changes how times are shown and entered.">
              <input className="field" list="zones" value={zone} onChange={e => setZone(e.target.value)} />
              <datalist id="zones">{ZONES.map(z => <option key={z} value={z} />)}</datalist>
            </Field>
            <div><button className="btn btn-primary" disabled={!validZone || zone === settings.timeZone} onClick={() => updateSettings({ timeZone: zone })}>Apply time zone</button>{!validZone && <span className="down ml-2">Unknown time zone</span>}</div>
            <Field label="Theme">
              <select className="field" value={settings.theme} onChange={e => updateSettings({ theme: e.target.value as 'light' | 'dark' })}>
                <option value="dark">Dark</option><option value="light">Light</option>
              </select>
            </Field>
          </div>
        </Panel>
        <Panel title="Instrument specifications">
          <div className="p-2.5 flex flex-col gap-3">
            <Notice kind="warn">These values drive position sizing, margin and P&L. Match them to your broker's contract specifications. Changes apply to new calculations and new replay sessions or backtests.</Notice>
            {instruments.map(i => <InstrumentEditor key={i.symbol} instrument={i} onSaved={() => { reloadInstruments(); notify(`${i.displayName} saved`) }} />)}
          </div>
        </Panel>
        <Panel title="About">
          <div className="p-2.5 leading-relaxed flex flex-col gap-1.5">
            <div>YvEdge is a local research and simulation tool. It does not place real orders and does not promise profitable results.</div>
            <div>Charts are rendered with TradingView Lightweight Charts™, Copyright © TradingView, Inc. <a className="text-accent underline" href="https://www.tradingview.com/" target="_blank" rel="noreferrer">https://www.tradingview.com/</a></div>
            <div className="text-muted">Third-party licenses are listed in doc/DEPENDENCIES.md.</div>
          </div>
        </Panel>
        <Panel title="Keyboard shortcuts">
          <div className="p-2.5 grid grid-cols-2 gap-x-8 gap-y-1">
            {[['Space', 'Play / pause replay'], ['Right arrow', 'Next candle (replay)'], ['Shift + Right arrow', 'Next minute (replay)'], ['Esc', 'Crosshair (cancel drawing)'],
              ['H / V / T', 'Horizontal, vertical, trend line'], ['R / Z / F', 'Rectangle, zone, Fibonacci'], ['L / S', 'Long / short measurement'], ['N', 'Text annotation'], ['Delete', 'Remove drawing tool'], ['1 - 7', 'Switch page']]
              .map(([k, v]) => <div key={k} className="flex justify-between border-b border-line py-1"><span className="num">{k}</span><span className="text-muted">{v}</span></div>)}
          </div>
        </Panel>
      </div>
    </div>
  )
}

function InstrumentEditor({ instrument, onSaved }: { instrument: Instrument; onSaved: () => void }) {
  const [v, setV] = useState(instrument)
  const [error, setError] = useState<string | null>(null)
  const dirty = JSON.stringify(v) !== JSON.stringify(instrument)
  const text = (k: keyof Instrument, label: string) => (
    <Field label={label}><input className="field num" value={String(v[k])} onChange={e => setV({ ...v, [k]: k === 'pricePrecision' ? Number(e.target.value) : e.target.value })} /></Field>
  )
  return (
    <div className="border border-line rounded-[3px] p-2.5">
      <div className="font-medium mb-2">{instrument.displayName}</div>
      <div className="grid grid-cols-6 gap-2">
        {text('pricePrecision', 'Price decimals')}
        {text('tickSize', 'Tick size')}
        {text('pipSize', 'Pip size')}
        {text('contractSize', 'Contract size')}
        {text('minQuantity', 'Min lots')}
        {text('quantityStep', 'Lot step')}
        {text('baseCurrency', 'Base ccy')}
        {text('quoteCurrency', 'Quote ccy')}
        <Field label="Volume type">
          <select className="field" value={v.volumeKind} onChange={e => setV({ ...v, volumeKind: e.target.value as Instrument['volumeKind'] })}>
            <option value="TICK">Tick / provider</option><option value="TRADED">Traded</option><option value="NONE">None</option>
          </select>
        </Field>
        <div className="col-span-3">{text('tradingHours', 'Trading hours (note)')}</div>
      </div>
      {error && <div className="down mt-2">{error}</div>}
      <div className="mt-2 flex gap-2">
        <button className="btn btn-primary" disabled={!dirty} onClick={async () => { try { await api.saveInstrument(v); setError(null); onSaved() } catch (e) { setError((e as Error).message) } }}>Save</button>
        <button className="btn" disabled={!dirty} onClick={() => setV(instrument)}>Revert</button>
      </div>
    </div>
  )
}
