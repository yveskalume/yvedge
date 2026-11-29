import { useEffect, useMemo, useState } from 'react'
import {
  BarChart3, CandlestickChart, Crosshair, Eraser, LineChart, Minus, MoveDiagonal, RectangleHorizontal, Ruler,
  SeparatorVertical, Square, Type, TrendingDown, TrendingUp, Plus, X, Trash2, Settings2,
} from 'lucide-react'
import { api, type ChartBar, type Drawing, type IndicatorRequest, type IndicatorSeries, type Timeframe, TIMEFRAMES } from '../api'
import { formatDateTime, formatPrice } from '../format'
import { Modal, useApp, usePersistentState, Field } from '../ui'
import { Chart, type CrosshairInfo, type PriceLevel, type Tool, type TradeMarker } from './Chart'

export interface IndicatorConfig extends IndicatorRequest { key: string; colors?: Record<string, string> }

export function indicatorKey(id: string, params: Record<string, number>) {
  return `${id}(${Object.values(params).join(',')})`
}

export const DEFAULT_INDICATORS: IndicatorConfig[] = [
  { id: 'ema', params: { period: 50 }, key: 'ema(50)' },
]

const TOOLS: { id: Tool; label: string; icon: React.ReactNode; shortcut?: string }[] = [
  { id: 'cursor', label: 'Crosshair', icon: <Crosshair size={15} />, shortcut: 'Esc' },
  { id: 'hline', label: 'Horizontal line', icon: <Minus size={15} />, shortcut: 'H' },
  { id: 'vline', label: 'Vertical line', icon: <SeparatorVertical size={15} />, shortcut: 'V' },
  { id: 'trend', label: 'Trend line', icon: <MoveDiagonal size={15} />, shortcut: 'T' },
  { id: 'rect', label: 'Rectangle', icon: <Square size={15} />, shortcut: 'R' },
  { id: 'zone', label: 'Support / resistance zone', icon: <RectangleHorizontal size={15} />, shortcut: 'Z' },
  { id: 'fib', label: 'Fibonacci retracement', icon: <Ruler size={15} />, shortcut: 'F' },
  { id: 'long', label: 'Long position measurement (entry, then stop; target at 2R)', icon: <TrendingUp size={15} />, shortcut: 'L' },
  { id: 'short', label: 'Short position measurement (entry, then stop; target at 2R)', icon: <TrendingDown size={15} />, shortcut: 'S' },
  { id: 'text', label: 'Text annotation', icon: <Type size={15} />, shortcut: 'N' },
  { id: 'remove', label: 'Remove drawing (click it)', icon: <Eraser size={15} />, shortcut: 'Del' },
]

export function TimeframeSelect({ value, onChange }: { value: Timeframe; onChange: (t: Timeframe) => void }) {
  return (
    <div className="flex border border-line rounded-[3px] overflow-hidden" role="group" aria-label="Timeframe">
      {TIMEFRAMES.map(tf => (
        <button key={tf} onClick={() => onChange(tf)} className={`px-2 h-[24px] text-[11.5px] ${tf === value ? 'bg-accent text-white' : 'hover:bg-panel-2'}`}>{tf}</button>
      ))}
    </div>
  )
}

export function InstrumentSelect({ value, onChange }: { value: string; onChange: (s: string) => void }) {
  const { instruments } = useApp()
  return (
    <select className="field font-medium" value={value} onChange={e => onChange(e.target.value)} aria-label="Instrument">
      {instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}
    </select>
  )
}

/** Toolbar + drawing tools + chart + legend. Data loading is the caller's job. */
export function ChartArea(props: {
  symbol: string
  timeframe: Timeframe
  bars: ChartBar[]
  indicators: IndicatorSeries[]
  indicatorConfigs: IndicatorConfig[]
  onIndicatorConfigsChange: (c: IndicatorConfig[]) => void
  toolbarLeft?: React.ReactNode
  toolbarRight?: React.ReactNode
  markers?: TradeMarker[]
  levels?: PriceLevel[]
  followLatest?: boolean
  resetKey: string
  overlay?: React.ReactNode
}) {
  const { settings, instruments } = useApp()
  const inst = instruments.find(i => i.symbol === props.symbol)
  const precision = inst?.pricePrecision ?? 5
  const [chartType, setChartType] = usePersistentState<'candles' | 'line'>('chartType', 'candles')
  const [showVolume, setShowVolume] = usePersistentState('showVolume', true)
  const [tool, setTool] = useState<Tool>('cursor')
  const [drawings, setDrawings] = useState<Drawing[]>([])
  const [hover, setHover] = useState<CrosshairInfo>({ bar: null, index: null })
  const [picker, setPicker] = useState(false)

  useEffect(() => {
    let alive = true
    api.drawings(props.symbol).then(d => { if (alive) setDrawings(Array.isArray(d) ? d : []) }, () => setDrawings([]))
    return () => { alive = false }
  }, [props.symbol])

  const saveDrawings = (d: Drawing[]) => { setDrawings(d); api.saveDrawings(props.symbol, d).catch(() => { /* shown as unsaved on next load */ }) }

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement
      if (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || e.metaKey || e.ctrlKey || e.altKey) return
      if (e.key === 'Escape') setTool('cursor')
      if (e.key === 'Delete' || e.key === 'Backspace') setTool('remove')
      const found = TOOLS.find(x => x.shortcut?.toLowerCase() === e.key.toLowerCase())
      if (found && found.shortcut && found.shortcut.length === 1) setTool(found.id)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const colors = useMemo(() => {
    const c: Record<string, string> = {}
    for (const ic of props.indicatorConfigs) for (const [k, v] of Object.entries(ic.colors ?? {})) c[`${ic.key}:${k}`] = v
    return c
  }, [props.indicatorConfigs])

  const shown = hover.bar ?? props.bars[props.bars.length - 1] ?? null
  const shownIndex = hover.bar ? hover.index : props.bars.length - 1

  return (
    <div className="flex flex-col h-full min-h-0">
      <div className="flex items-center gap-x-2 gap-y-1 px-2 py-1 min-h-9 border-b border-line shrink-0 flex-wrap">
        {props.toolbarLeft}
        <div className="flex items-center gap-1">
          <button className={`btn btn-icon ${chartType === 'candles' ? 'active' : ''}`} title="Candlesticks" onClick={() => setChartType('candles')}><CandlestickChart size={14} /></button>
          <button className={`btn btn-icon ${chartType === 'line' ? 'active' : ''}`} title="Line" onClick={() => setChartType('line')}><LineChart size={14} /></button>
          <button className={`btn btn-icon ${showVolume ? 'active' : ''}`} title={`Volume (${inst?.volumeKind === 'TRADED' ? 'traded volume' : inst?.volumeKind === 'TICK' ? 'provider tick volume, not traded volume' : 'no volume'})`} onClick={() => setShowVolume(!showVolume)}><BarChart3 size={14} /></button>
        </div>
        <button className="btn" onClick={() => setPicker(true)}><Settings2 size={13} />Indicators</button>
        <div className="flex-1" />
        {props.toolbarRight}
      </div>
      <div className="flex flex-1 min-h-0">
        <div className="flex flex-col gap-0.5 p-1 border-r border-line shrink-0" role="toolbar" aria-label="Drawing tools">
          {TOOLS.map(t => (
            <button key={t.id} className={`btn btn-ghost btn-icon ${tool === t.id ? 'active' : ''}`} title={`${t.label}${t.shortcut ? ` (${t.shortcut})` : ''}`} onClick={() => setTool(t.id)} aria-label={t.label}>{t.icon}</button>
          ))}
          <div className="h-px bg-line my-1" />
          <button className="btn btn-ghost btn-icon" title="Remove all drawings" aria-label="Remove all drawings" disabled={drawings.length === 0}
            onClick={() => { if (window.confirm(`Remove all ${drawings.length} drawings on ${props.symbol}?`)) saveDrawings([]) }}><Trash2 size={15} /></button>
        </div>
        <div className="relative flex-1 min-w-0">
          <Chart
            key={chartType}
            bars={props.bars}
            timeframe={props.timeframe}
            precision={precision}
            pipSize={Number(inst?.pipSize ?? 0.0001)}
            timeZone={settings.timeZone}
            theme={settings.theme}
            chartType={chartType}
            showVolume={showVolume}
            indicators={props.indicators}
            indicatorColors={colors}
            markers={props.markers}
            levels={props.levels}
            drawings={drawings}
            tool={tool}
            onDrawingsChange={saveDrawings}
            onToolDone={() => setTool('cursor')}
            onCrosshair={setHover}
            resetKey={props.resetKey + chartType}
            followLatest={props.followLatest}
          />
          <div className="absolute left-2 top-1.5 pointer-events-none text-[11.5px] leading-[18px] z-10" data-testid="legend">
            {shown && (
              <div className="num flex gap-2.5 flex-wrap">
                <span className="text-fg font-medium font-sans">{inst?.displayName} · {props.timeframe}</span>
                <span className="text-muted">{formatDateTime(shown.time, settings.timeZone)}</span>
                <span>O <span className={shown.close >= shown.open ? 'up' : 'down'}>{formatPrice(shown.open, precision)}</span></span>
                <span>H <span className={shown.close >= shown.open ? 'up' : 'down'}>{formatPrice(shown.high, precision)}</span></span>
                <span>L <span className={shown.close >= shown.open ? 'up' : 'down'}>{formatPrice(shown.low, precision)}</span></span>
                <span>C <span className={shown.close >= shown.open ? 'up' : 'down'}>{formatPrice(shown.close, precision)}</span></span>
                {!shown.complete && <span className="warn font-sans">forming</span>}
              </div>
            )}
            {props.indicators.map(ind => (
              <div key={ind.key} className="num flex gap-2">
                <span className="text-muted font-sans">{ind.key}</span>
                {ind.metadata.outputs.map(o => {
                  const v = shownIndex !== null ? ind.outputs[o.key]?.[shownIndex] : null
                  return <span key={o.key} style={{ color: colors[`${ind.key}:${o.key}`] ?? o.defaultColor }}>{v === null || v === undefined ? '-' : v.toFixed(ind.metadata.placement === 'OVERLAY' ? precision : 2)}</span>
                })}
              </div>
            ))}
          </div>
          {props.overlay}
        </div>
      </div>
      {picker && <IndicatorPicker configs={props.indicatorConfigs} onChange={props.onIndicatorConfigsChange} onClose={() => setPicker(false)} />}
    </div>
  )

}

function IndicatorPicker({ configs, onChange, onClose }: { configs: IndicatorConfig[]; onChange: (c: IndicatorConfig[]) => void; onClose: () => void }) {
  const { indicators } = useApp()
  const [selected, setSelected] = useState(indicators[0]?.id ?? 'ema')
  const meta = indicators.find(i => i.id === selected)
  const [params, setParams] = useState<Record<string, number>>({})
  useEffect(() => { setParams(Object.fromEntries((meta?.parameters ?? []).map(p => [p.key, p.default]))) }, [meta])

  const add = () => {
    if (!meta) return
    const key = indicatorKey(meta.id, params)
    if (configs.some(c => c.key === key)) return
    onChange([...configs, { id: meta.id, params, key }])
  }
  return (
    <Modal title="Indicators" onClose={onClose} width={560}>
      <div className="flex flex-col gap-3">
        <div className="flex flex-col gap-1">
          <div className="section-title">Active</div>
          {configs.length === 0 && <div className="text-muted">No indicators on the chart.</div>}
          {configs.map(c => {
            const m = indicators.find(i => i.id === c.id)
            return (
              <div key={c.key} className="flex items-center gap-2 py-1 border-b border-line">
                <span className="flex-1">{m?.name ?? c.id} <span className="text-muted num">{c.key}</span></span>
                {m?.outputs.map(o => (
                  <input key={o.key} type="color" title={`${o.label} color`} className="w-6 h-5 border-0 bg-transparent cursor-pointer"
                    value={c.colors?.[o.key] ?? o.defaultColor}
                    onChange={e => onChange(configs.map(x => x.key === c.key ? { ...x, colors: { ...x.colors, [o.key]: e.target.value } } : x))} />
                ))}
                <button className="btn btn-ghost btn-icon" aria-label={`Remove ${c.key}`} onClick={() => onChange(configs.filter(x => x.key !== c.key))}><X size={13} /></button>
              </div>
            )
          })}
        </div>
        <div className="flex flex-col gap-2">
          <div className="section-title">Add</div>
          <select className="field" value={selected} onChange={e => setSelected(e.target.value)} aria-label="Indicator">
            {indicators.map(i => <option key={i.id} value={i.id}>{i.name}</option>)}
          </select>
          {meta && <div className="text-muted">{meta.description}</div>}
          <div className="grid grid-cols-3 gap-2">
            {meta?.parameters.map(p => (
              <Field key={p.key} label={p.label}>
                <input className="field num" type="number" min={p.min} max={p.max} step={p.integer ? 1 : 0.1}
                  value={params[p.key] ?? p.default} onChange={e => setParams({ ...params, [p.key]: Number(e.target.value) })} />
              </Field>
            ))}
          </div>
          <div><button className="btn btn-primary" onClick={add}><Plus size={13} />Add to chart</button></div>
        </div>
      </div>
    </Modal>
  )
}
