import { useCallback, useEffect, useMemo, useState } from 'react'
import { Copy, Link2, Plug, PlugZap, Play, Send, Trash2, X } from 'lucide-react'
import {
  api, calendarApi, liveApi, paperApi, strategyApi, RULE_BUILDER_ID, type LiveNews, type ChartData, type LiveStatus, type LiveTradeRecord, type ScannerEntry, type ScannerSettings,
  type Side, type Timeframe, type TradeSetup,
} from '../api'
import { ChartArea, DEFAULT_INDICATORS, InstrumentSelect, TimeframeSelect, type IndicatorConfig } from '../chart/ChartArea'
import type { PriceLevel } from '../chart/Chart'
import { durationLabel, formatDateTime, formatMoney, formatPrice, parseDecimal, signClass, zonedLocalToMs } from '../format'
import { NewsFilterFields } from './NewsFilterFields'
import { relativeTime } from '../calendar'
import { Empty, ErrorBox, Field, Loading, Modal, Notice, Panel, Stat, Tabs, useApp, useAsync, usePersistentState, useResizable } from '../ui'

const STATE_LABEL: Record<string, string> = { DISCONNECTED: 'Disconnected', CONNECTING: 'Connecting', CONNECTED: 'Connected', RECONNECTING: 'Reconnecting' }

export function Live() {
  const { settings, notify } = useApp()
  const [status, setStatus] = useState<LiveStatus | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [symbol, setSymbol] = usePersistentState('live.symbol', 'EURUSD')
  const [tf, setTf] = usePersistentState<Timeframe>('live.tf', 'M5')
  const [indicators, setIndicators] = usePersistentState<IndicatorConfig[]>('live.indicators', DEFAULT_INDICATORS)
  const [tab, setTab] = usePersistentState<'setups' | 'watch' | 'trades' | 'broker' | 'events'>('live.tab', 'setups')
  const [selected, setSelected] = useState<string | null>(null)
  const [chart, setChart] = useState<ChartData | null>(null)
  const setups = useAsync(() => liveApi.setups(), [])
  const right = useResizable('live.right', 340, 260, 560, 'x', true)
  const bottom = useResizable('live.bottom', 240, 120, 520, 'y', true)

  // Poll live status every second.
  useEffect(() => {
    let alive = true
    const tick = () => liveApi.status().then(s => { if (alive) { setStatus(s); setError(null) } }, e => { if (alive) setError(e.message) })
    tick()
    const t = setInterval(tick, 1000)
    return () => { alive = false; clearInterval(t) }
  }, [])

  const reloadSetups = setups.reload
  useEffect(() => { const t = setInterval(reloadSetups, 3000); return () => clearInterval(t) }, [reloadSetups])

  const sym = status?.symbols.find(s => s.symbol === symbol)
  const lastBar = sym?.lastBarTime ?? null
  const view = useMemo(() => ({ timeframe: tf, limit: 600, indicators: indicators.map(i => ({ id: i.id, params: i.params, key: i.key })) }), [tf, indicators])
  // Reload the chart when a new minute is completed (or on view changes).
  useEffect(() => {
    if (!status) return
    api.chart(symbol, view, status.now + 60_000).then(setChart, e => setError(e.message))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [symbol, view, lastBar, status?.provider])

  const bars = useMemo(() => {
    const b = chart?.bars ?? []
    const f = sym?.forming
    if (!f || tf !== 'M1') return b
    return b.length && b[b.length - 1].time >= f.time ? b : [...b, f]
  }, [chart, sym?.forming, tf])

  const selectedSetup = setups.data?.find(s => s.id === selected) ?? null
  const levels = useMemo<PriceLevel[]>(() => selectedSetup && selectedSetup.symbol === symbol ? [
    { price: selectedSetup.proposedEntry, color: 'accent', title: `${selectedSetup.side} entry` },
    { price: selectedSetup.stopLoss, color: 'down', title: 'Stop', dashed: true },
    ...(selectedSetup.takeProfit !== null ? [{ price: selectedSetup.takeProfit, color: 'up' as const, title: 'Target', dashed: true }] : []),
  ] : [], [selectedSetup, symbol])

  if (!status) return error ? <div className="p-3"><ErrorBox message={error} /></div> : <Loading label="Loading live status" />
  const connected = status.state === 'CONNECTED'

  return (
    <div className="flex h-full min-h-0">
      <div className="flex-1 min-w-0 flex flex-col">
        <ConnectionBar status={status} onChange={setStatus} notify={notify} />
        <div className="flex-1 min-h-0 bg-panel border-b border-line">
          {chart && chart.bars.length > 0 ? (
            <ChartArea symbol={symbol} timeframe={tf} bars={bars} indicators={chart.indicators} indicatorConfigs={indicators}
              onIndicatorConfigsChange={setIndicators} levels={levels} followLatest resetKey={`live:${symbol}:${tf}`}
              toolbarLeft={<><InstrumentSelect value={symbol} onChange={setSymbol} /><TimeframeSelect value={tf} onChange={setTf} /></>}
              toolbarRight={status.simulated ? <span className="warn font-medium">SIMULATED FEED (replay of stored history, not live prices)</span> : undefined} />
          ) : <Empty title="No bars to show yet">Connect a live feed or import history for {symbol}.</Empty>}
        </div>
        {bottom.handle}
        <div style={{ height: bottom.size }} className="shrink-0 bg-panel flex flex-col min-h-0">
          <Tabs value={tab} onChange={setTab} tabs={[
            { id: 'setups', label: `Setups (${setups.data?.filter(s => s.status === 'CONFIRMED').length ?? 0} active)` },
            { id: 'watch', label: 'Strategy watch' },
            { id: 'trades', label: 'My live trades' },
            { id: 'broker', label: 'Broker account' },
            { id: 'events', label: 'Connection log' },
          ]} />
          <div className="flex-1 min-h-0 overflow-auto">
            {tab === 'setups' && <SetupsTable setups={setups.data ?? []} selected={selected} onSelect={id => { setSelected(id); const s = setups.data?.find(x => x.id === id); if (s) setSymbol(s.symbol) }} />}
            {tab === 'watch' && <WatchTable />}
            {tab === 'trades' && <LiveTradesTable status={status} />}
            {tab === 'broker' && <BrokerTab connected={connected && !status.simulated} />}
            {tab === 'events' && (
              <table className="data-table"><tbody>
                {status.events.map((e, i) => <tr key={i}><td className="num w-[150px]">{formatDateTime(e.time, settings.timeZone, true)}</td><td className={`whitespace-normal ${e.error ? 'down' : ''}`}>{e.message}</td></tr>)}
              </tbody></table>
            )}
          </div>
        </div>
      </div>
      {right.handle}
      <aside style={{ width: right.size }} className="shrink-0 flex flex-col gap-1.5 p-1.5 overflow-y-auto border-l border-l-line">
        {selectedSetup && <SetupDetail setup={selectedSetup} status={status} onClose={() => setSelected(null)} onChanged={setups.reload} />}
        <QuotesPanel status={status} onSelect={setSymbol} />
        <NewsPanel minute={Math.floor(status.now / 60000)} />
        <ScannerPanel />
        <ProviderPanel />
        <NotificationPrefs />
      </aside>
    </div>
  )
}

// ------------------------------------------------------------------------------------ connection

function ConnectionBar({ status, onChange, notify }: { status: LiveStatus; onChange: (s: LiveStatus) => void; notify: (m: string, k?: 'info' | 'error') => void }) {
  const { settings } = useApp()
  const [simFrom, setSimFrom] = usePersistentState('live.simFrom', '')
  const [speed, setSpeed] = usePersistentState('live.simSpeed', 60)
  const act = async (f: () => Promise<LiveStatus>) => { try { onChange(await f()) } catch (e) { notify((e as Error).message, 'error') } }
  const color = status.state === 'CONNECTED' ? 'bg-up' : status.state === 'DISCONNECTED' ? 'bg-muted' : 'bg-warn'
  return (
    <div className="flex items-center gap-2 px-2 py-1 min-h-9 border-b border-line bg-panel flex-wrap">
      <span className={`w-2 h-2 rounded-full ${color}`} aria-hidden />
      <span className="font-medium" data-testid="live-state">{STATE_LABEL[status.state]}</span>
      {status.providerName && <span className="text-muted">{status.providerName}</span>}
      {status.simulated && <span className="px-1.5 border border-warn/50 text-warn rounded-[3px] text-[11px] font-medium">SIMULATED</span>}
      <span className="num text-muted" title="Provider clock">{formatDateTime(status.now, settings.timeZone, true)}</span>
      {status.reconnects > 0 && <span className="text-muted">{status.reconnects} reconnect(s)</span>}
      {status.lastError && status.state !== 'CONNECTED' && <span className="down truncate max-w-[360px]" title={status.lastError}>{status.lastError}</span>}
      <div className="flex-1" />
      {status.state === 'DISCONNECTED' ? <>
        <button className="btn btn-primary" onClick={() => act(liveApi.connect)}><PlugZap size={13} />Connect cTrader</button>
        <span className="text-muted">or simulate from</span>
        <input className="field num w-[150px]" type="datetime-local" value={simFrom} onChange={e => setSimFrom(e.target.value)} aria-label="Simulation start" />
        <select className="field" value={speed} onChange={e => setSpeed(Number(e.target.value))} aria-label="Simulation speed">
          {[1, 10, 60, 300, 600].map(s => <option key={s} value={s}>x{s}</option>)}
        </select>
        <button className="btn" disabled={!simFrom} onClick={() => act(() => liveApi.simulate(zonedLocalToMs(simFrom, settings.timeZone), speed))}><Play size={13} />Simulate</button>
      </> : <button className="btn" onClick={() => act(liveApi.disconnect)}><Plug size={13} />Disconnect</button>}
    </div>
  )
}

function QuotesPanel({ status, onSelect }: { status: LiveStatus; onSelect: (s: string) => void }) {
  const { instruments } = useApp()
  return (
    <Panel className="shrink-0" title="Live quotes">
      {status.symbols.length === 0 ? <div className="p-2.5 text-muted">Not connected.</div> : (
        <table className="data-table">
          <thead><tr><th>Symbol</th><th className="text-right">Bid</th><th className="text-right">Ask</th><th className="text-right">Spread</th><th>State</th></tr></thead>
          <tbody>
            {status.symbols.map(s => {
              const inst = instruments.find(i => i.symbol === s.symbol)
              const prec = inst?.pricePrecision ?? 5
              const pip = Number(inst?.pipSize ?? 0.0001)
              const wide = s.spread !== null && s.typicalSpread !== null && s.spread > 2 * s.typicalSpread
              return (
                <tr key={s.symbol} className="cursor-pointer" onClick={() => onSelect(s.symbol)}>
                  <td className="font-medium">{inst?.displayName ?? s.symbol}</td>
                  <td className="num text-right">{formatPrice(s.bid, prec)}</td>
                  <td className="num text-right">{formatPrice(s.ask, prec)}</td>
                  <td className={`num text-right ${wide ? 'warn' : ''}`} title={s.typicalSpread !== null ? `typical ${(s.typicalSpread / pip).toFixed(1)} pips` : 'typical spread not known yet'}>{s.spread !== null ? (s.spread / pip).toFixed(1) : '-'}</td>
                  <td className="text-[11px]">{!s.marketOpen ? <span className="text-muted">closed</span> : s.stale ? <span className="warn" title={s.quoteAgeMs !== null ? `${Math.round(s.quoteAgeMs / 1000)}s old` : 'no quote'}>stale</span> : <span className="up">live</span>}</td>
                </tr>
              )
            })}
          </tbody>
        </table>
      )}
    </Panel>
  )
}

// ------------------------------------------------------------------------------------ setups

function SetupsTable({ setups, selected, onSelect }: { setups: TradeSetup[]; selected: string | null; onSelect: (id: string) => void }) {
  const { settings, instruments } = useApp()
  if (setups.length === 0) return <Empty title="No setups yet">Enable the scanner and add a strategy. Setups appear when a strategy's entry rules are met on a closed candle.</Empty>
  return (
    <table className="data-table">
      <thead><tr><th>Signal</th><th>Status</th><th>Symbol</th><th>Side</th><th>Strategy</th><th>Entry</th><th>Stop</th><th>Target</th><th>Lots</th><th className="text-right">Risk</th><th>R:R</th><th>Expires</th></tr></thead>
      <tbody>
        {setups.map(s => {
          const prec = instruments.find(i => i.symbol === s.symbol)?.pricePrecision ?? 5
          return (
            <tr key={s.id} className={`cursor-pointer ${s.id === selected ? 'selected' : ''}`} onClick={() => onSelect(s.id)}>
              <td className="num">{formatDateTime(s.detectedAt, settings.timeZone)}</td>
              <td className={s.status === 'CONFIRMED' ? 'up font-medium' : 'text-muted'} title={s.statusReason}>{s.status.toLowerCase()}</td>
              <td>{s.symbol}</td>
              <td className={s.side === 'BUY' ? 'up' : 'down'}>{s.side}</td>
              <td className="max-w-[220px] truncate">{s.strategyName}</td>
              <td className="num">{formatPrice(s.proposedEntry, prec)}</td>
              <td className="num">{formatPrice(s.stopLoss, prec)}</td>
              <td className="num">{formatPrice(s.takeProfit, prec)}</td>
              <td className="num">{s.sizing?.lots ?? '-'}</td>
              <td className="num text-right">{s.sizing ? formatMoney(s.sizing.estimatedLoss) : '-'}</td>
              <td className="num">{s.sizing?.rewardRisk ?? '-'}</td>
              <td className="num">{s.status === 'CONFIRMED' ? formatDateTime(s.expiresAt, settings.timeZone) : '-'}</td>
            </tr>
          )
        })}
      </tbody>
    </table>
  )
}

function SetupDetail({ setup: s, status, onClose, onChanged }: { setup: TradeSetup; status: LiveStatus; onClose: () => void; onChanged: () => void }) {
  const { settings, instruments, notify } = useApp()
  const inst = instruments.find(i => i.symbol === s.symbol)
  const prec = inst?.pricePrecision ?? 5
  const [blockers, setBlockers] = useState<string[]>([])
  const [record, setRecord] = useState(false)
  useEffect(() => {
    if (s.status !== 'CONFIRMED') return
    let alive = true
    const t = () => liveApi.setupCheck(s.id).then(b => { if (alive) setBlockers(b) }, () => undefined)
    t()
    const h = setInterval(t, 2000)
    return () => { alive = false; clearInterval(h) }
  }, [s.id, s.status])
  const params = `${s.side} ${s.symbol} ${s.sizing?.lots ?? '?'} lots | entry ~${formatPrice(s.proposedEntry, prec)} | SL ${formatPrice(s.stopLoss, prec)} | TP ${formatPrice(s.takeProfit, prec)}`
  const actionable = s.status === 'CONFIRMED' && blockers.length === 0
  return (
    <Panel className="shrink-0" title={`Setup: ${s.side} ${s.symbol}`} actions={<button className="btn btn-ghost btn-icon" aria-label="Close setup" onClick={onClose}><X size={13} /></button>}>
      <div className="p-2.5 flex flex-col gap-2">
        {status.simulated && <Notice kind="warn">Produced from the SIMULATED feed. Not a current market opportunity.</Notice>}
        <div className={`font-medium ${actionable ? 'up' : s.status === 'CONFIRMED' ? 'warn' : 'text-muted'}`}>
          {s.status === 'CONFIRMED' ? (actionable ? 'Actionable now' : 'Entry blocked right now') : `${s.status.toLowerCase()}: ${s.statusReason}`}
        </div>
        {blockers.map((b, i) => <div key={i} className="warn leading-snug">{b}</div>)}
        <div>
          <Stat label="Strategy" value={s.strategyName} />
          <Stat label="Signal (candle close)" value={formatDateTime(s.detectedAt, settings.timeZone)} />
          <Stat label="Bid / ask at signal" value={`${formatPrice(s.bidAtDetection, prec)} / ${formatPrice(s.askAtDetection, prec)}`} />
          <Stat label="Proposed entry" value={formatPrice(s.proposedEntry, prec)} />
          <Stat label="Stop / target" value={`${formatPrice(s.stopLoss, prec)} / ${formatPrice(s.takeProfit, prec)}`} />
          <Stat label="Position" value={s.sizing ? `${s.sizing.lots} lots` : 'unknown'} />
          <Stat label="Money at risk (incl. costs)" value={s.sizing ? formatMoney(s.sizing.estimatedLoss) : '-'} className="down" />
          <Stat label="Estimated reward (net)" value={s.sizing?.estimatedProfit ? formatMoney(s.sizing.estimatedProfit) : '-'} className="up" />
          <Stat label="Reward : risk" value={s.sizing?.rewardRisk ?? '-'} />
          <Stat label="Spread at signal" value={`${s.spreadAtDetection.toFixed(prec)}${s.typicalSpread !== null ? ` (typical ${s.typicalSpread.toFixed(prec)})` : ''}`} />
          <Stat label="Estimated costs" value={s.sizing ? formatMoney(s.sizing.estimatedCosts) : '-'} />
          <Stat label="Required margin" value={s.sizing ? formatMoney(s.sizing.requiredMargin) : '-'} />
          <Stat label="Expires" value={s.status === 'CONFIRMED' ? `${formatDateTime(s.expiresAt, settings.timeZone)} (${durationLabel(Math.max(0, s.expiresAt - status.now))})` : '-'} />
        </div>
        <div className="section-title">Why</div>
        <div className="text-[11.5px] leading-snug flex flex-col gap-0.5">
          {s.conditions.map((c, i) => (
            <div key={i}><span className={c.status === 'SATISFIED' ? 'up' : c.status === 'PENDING' ? 'warn' : 'down'}>{c.status === 'SATISFIED' ? 'Yes' : c.status === 'PENDING' ? 'Waiting' : 'No'}</span> {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}</div>
          ))}
        </div>
        <div className="section-title">Invalidated if</div>
        <ul className="text-[11.5px] leading-snug list-disc pl-4">{s.invalidationConditions.map((c, i) => <li key={i}>{c}</li>)}</ul>
        {s.warnings.map((w, i) => <div key={i} className="text-muted text-[11.5px] leading-snug">{w}</div>)}
        <div className="flex gap-1 flex-wrap">
          <button className="btn" onClick={() => { navigator.clipboard?.writeText(params).then(() => notify('Trade parameters copied'), () => notify(params)) }}><Copy size={12} />Copy parameters</button>
          <button className="btn btn-primary" onClick={() => setRecord(true)}>I placed this trade</button>
          {s.status === 'CONFIRMED' && <PaperTradeSetup setup={s} simulated={status.simulated} />}
          {s.status === 'CONFIRMED' && <button className="btn" onClick={async () => { await liveApi.dismiss(s.id); onChanged() }}>Dismiss</button>}
        </div>
        <div className="label leading-snug">YvEdge never sends orders. Place the trade at your broker, then record the price you actually got.</div>
      </div>
      {record && <RecordTrade setup={s} now={status.now} onClose={() => setRecord(false)} />}
    </Panel>
  )
}

/** Sends a confirmed setup to a paper account on the same instrument and feed, as a market order. */
function PaperTradeSetup({ setup: s, simulated }: { setup: TradeSetup; simulated: boolean }) {
  const { notify } = useApp()
  const [open, setOpen] = useState(false)
  const accounts = useAsync(() => open ? paperApi.list() : Promise.resolve([]), [open])
  const [pick, setPick] = useState('')
  const usable = (accounts.data ?? []).filter(a => a.status === 'ACTIVE' && a.meta.symbol === s.symbol && (a.meta.feed === 'simulated') === simulated)
  const inst = useApp().instruments.find(i => i.symbol === s.symbol)
  const send = async () => {
    const id = pick || usable[0]?.meta.id
    if (!id || !s.sizing) return
    const p = inst?.pricePrecision ?? 5
    try {
      await paperApi.submit(id, { side: s.side, type: 'MARKET', lots: s.sizing.lots, stopLoss: s.stopLoss.toFixed(p), takeProfit: s.takeProfit !== null ? s.takeProfit.toFixed(p) : null, reason: `Setup: ${s.strategyName}` })
      notify('Paper order queued: it fills at the next minute open')
      setOpen(false)
    } catch (e) { notify((e as Error).message, 'error') }
  }
  if (!open) return <button className="btn" disabled={!s.sizing} onClick={() => setOpen(true)}>Paper trade this</button>
  return (
    <Modal title={`Paper trade: ${s.side} ${s.symbol}`} onClose={() => setOpen(false)} width={420}>
      <div className="p-3 flex flex-col gap-2">
        {!accounts.data ? <Loading /> : usable.length === 0 ? (
          <Notice kind="warn">No active paper account on {s.symbol} for the {simulated ? 'simulated' : 'live'} feed. Create one on the <a className="underline" href="#/paper">Paper Trading page</a>.</Notice>
        ) : <>
          <Field label="Paper account">
            <select className="field" value={pick || usable[0].meta.id} onChange={e => setPick(e.target.value)} aria-label="Paper account for setup">
              {usable.map(a => <option key={a.meta.id} value={a.meta.id}>{a.meta.name}</option>)}
            </select>
          </Field>
          <div className="label leading-snug">Market order for {s.sizing?.lots} lots (the setup's size) with stop {s.stopLoss} and target {s.takeProfit ?? 'none'}. It fills at the open of the next minute, which can differ from the proposed entry.</div>
          <button className="btn btn-primary justify-center" onClick={send}>Send to paper account</button>
        </>}
      </div>
    </Modal>
  )
}

function RecordTrade({ setup, now, onClose, symbol: sym }: { setup?: TradeSetup; now: number; onClose: () => void; symbol?: string }) {
  const { settings, notify, instruments } = useApp()
  const prec = instruments.find(i => i.symbol === (setup?.symbol ?? sym))?.pricePrecision ?? 5
  const [symbol, setSymbol] = useState(setup?.symbol ?? sym ?? 'EURUSD')
  const [side, setSide] = useState<Side>(setup?.side ?? 'BUY')
  const [lots, setLots] = useState(setup?.sizing?.lots ?? '0.10')
  const [entry, setEntry] = useState(setup ? setup.proposedEntry.toFixed(prec) : '')
  const [sl, setSl] = useState(setup ? setup.stopLoss.toFixed(prec) : '')
  const [tp, setTp] = useState(setup?.takeProfit?.toFixed(prec) ?? '')
  const [time, setTime] = useState(new Date(now).toISOString().slice(0, 16))
  const [error, setError] = useState<string | null>(null)
  const save = async () => {
    const e = parseDecimal(entry), l = parseDecimal(lots)
    if (!e || !l) { setError('Entry price and lots are required'); return }
    try {
      await liveApi.openTrade({ setupId: setup?.id ?? null, symbol, side, lots: l, entryPrice: e, entryTime: zonedLocalToMs(time, settings.timeZone),
        stopLoss: parseDecimal(sl), takeProfit: parseDecimal(tp), strategyName: setup?.strategyName ?? '', entryReason: setup?.conditions.map(c => c.label).join('; ') ?? '' })
      notify('Live trade recorded'); onClose()
    } catch (err) { setError((err as Error).message) }
  }
  return (
    <Modal title="Record a trade placed at your broker" onClose={onClose} width={480}>
      <div className="flex flex-col gap-2">
        <div className="grid grid-cols-2 gap-2">
          <Field label="Instrument"><select className="field" value={symbol} onChange={e => setSymbol(e.target.value)} disabled={!!setup}>{instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}</select></Field>
          <Field label="Side"><select className="field" value={side} onChange={e => setSide(e.target.value as Side)} disabled={!!setup}><option value="BUY">Buy</option><option value="SELL">Sell</option></select></Field>
          <Field label="Lots"><input className="field num" value={lots} onChange={e => setLots(e.target.value)} /></Field>
          <Field label="Actual entry price"><input className="field num" value={entry} onChange={e => setEntry(e.target.value)} aria-label="Actual entry price" /></Field>
          <Field label="Stop loss"><input className="field num" value={sl} onChange={e => setSl(e.target.value)} /></Field>
          <Field label="Take profit"><input className="field num" value={tp} onChange={e => setTp(e.target.value)} /></Field>
          <div className="col-span-2"><Field label={`Entry time (${settings.timeZone})`}><input className="field num" type="datetime-local" value={time} onChange={e => setTime(e.target.value)} /></Field></div>
        </div>
        {error && <ErrorBox message={error} />}
        <button className="btn btn-primary justify-center" onClick={save}>Save</button>
      </div>
    </Modal>
  )
}

function WatchTable() {
  const { settings } = useApp()
  const rows = useAsync(() => liveApi.watch(), [])
  const reload = rows.reload
  useEffect(() => { const t = setInterval(reload, 3000); return () => clearInterval(t) }, [reload])
  if ((rows.data ?? []).length === 0) return <Empty title="Nothing evaluated yet">Each enabled strategy is evaluated when one of its candles closes; its reasoning shows here, including why it is waiting.</Empty>
  return (
    <table className="data-table">
      <thead><tr><th>Strategy</th><th>Symbol</th><th>Evaluated</th><th>State</th><th>Conditions</th></tr></thead>
      <tbody>{rows.data!.map(r => (
        <tr key={r.entryId + r.symbol}>
          <td className="align-top">{r.entryName}</td><td className="align-top">{r.symbol}</td>
          <td className="num align-top">{formatDateTime(r.evaluatedAt, settings.timeZone)}</td>
          <td className="align-top whitespace-normal max-w-[260px]">{r.state}</td>
          <td className="whitespace-normal text-[11.5px] leading-snug">{r.conditions.map((c, i) => <div key={i}><span className={c.status === 'SATISFIED' ? 'up' : c.status === 'PENDING' ? 'warn' : 'down'}>{c.status.toLowerCase()}</span> {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}</div>)}</td>
        </tr>
      ))}</tbody>
    </table>
  )
}

// ------------------------------------------------------------------------------------ live trades

function LiveTradesTable({ status }: { status: LiveStatus }) {
  const { settings, instruments, notify } = useApp()
  const trades = useAsync(() => liveApi.trades(), [])
  const [closing, setClosing] = useState<LiveTradeRecord | null>(null)
  const [adding, setAdding] = useState(false)
  return (
    <div className="flex flex-col">
      <div className="p-1.5 flex items-center gap-2 border-b border-line">
        <span className="label flex-1">Trades you placed manually at your broker. Kept separate from simulated trades; closed ones go to the journal as "live".</span>
        <button className="btn" onClick={() => setAdding(true)}>Record a trade</button>
      </div>
      {(trades.data ?? []).length === 0 ? <div className="h-24"><Empty title="No live trades recorded" /></div> : (
        <table className="data-table">
          <thead><tr><th>Opened</th><th>Symbol</th><th>Side</th><th>Lots</th><th>Entry</th><th>Stop</th><th>Target</th><th>Exit</th><th>Closed</th><th>Strategy</th><th></th></tr></thead>
          <tbody>{trades.data!.map(t => {
            const prec = instruments.find(i => i.symbol === t.symbol)?.pricePrecision ?? 5
            return (
              <tr key={t.id}>
                <td className="num">{formatDateTime(t.entryTime, settings.timeZone)}</td><td>{t.symbol}</td>
                <td className={t.side === 'BUY' ? 'up' : 'down'}>{t.side}</td><td className="num">{t.lots}</td>
                <td className="num">{formatPrice(t.entryPrice, prec)}</td><td className="num">{formatPrice(t.stopLoss, prec)}</td><td className="num">{formatPrice(t.takeProfit, prec)}</td>
                <td className="num">{formatPrice(t.exitPrice, prec)}</td><td className="num">{t.exitTime ? formatDateTime(t.exitTime, settings.timeZone) : 'open'}</td>
                <td className="max-w-[200px] truncate text-muted">{t.strategyName}</td>
                <td>{!t.exitPrice && <button className="btn" onClick={() => setClosing(t)}>Record close</button>}</td>
              </tr>
            )
          })}</tbody>
        </table>
      )}
      {adding && <RecordTrade now={status.now} symbol="EURUSD" onClose={() => { setAdding(false); trades.reload() }} />}
      {closing && <CloseTrade trade={closing} now={status.now} onClose={() => { setClosing(null); trades.reload(); notify('Trade closed and added to the journal') }} onCancel={() => setClosing(null)} />}
    </div>
  )
}

function CloseTrade({ trade, now, onClose, onCancel }: { trade: LiveTradeRecord; now: number; onClose: () => void; onCancel: () => void }) {
  const { settings } = useApp()
  const [exit, setExit] = useState('')
  const [time, setTime] = useState(new Date(now).toISOString().slice(0, 16))
  const [commission, setCommission] = useState('0')
  const [swap, setSwap] = useState('0')
  const [error, setError] = useState<string | null>(null)
  return (
    <Modal title={`Close ${trade.side} ${trade.lots} ${trade.symbol}`} onClose={onCancel} width={420}>
      <div className="flex flex-col gap-2">
        <div className="grid grid-cols-2 gap-2">
          <Field label="Actual exit price"><input className="field num" value={exit} onChange={e => setExit(e.target.value)} aria-label="Actual exit price" /></Field>
          <Field label={`Exit time (${settings.timeZone})`}><input className="field num" type="datetime-local" value={time} onChange={e => setTime(e.target.value)} /></Field>
          <Field label="Commission charged (total)"><input className="field num" value={commission} onChange={e => setCommission(e.target.value)} /></Field>
          <Field label="Swap (negative = paid)"><input className="field num" value={swap} onChange={e => setSwap(e.target.value)} /></Field>
        </div>
        {error && <ErrorBox message={error} />}
        <button className="btn btn-primary justify-center" onClick={async () => {
          const x = parseDecimal(exit)
          if (!x) { setError('Exit price required'); return }
          try { await liveApi.closeTrade(trade.id, { exitPrice: x, exitTime: zonedLocalToMs(time, settings.timeZone), commission: parseDecimal(commission) ?? '0', swap: parseDecimal(swap) ?? '0' }); onClose() }
          catch (e) { setError((e as Error).message) }
        }}>Save and add to journal</button>
      </div>
    </Modal>
  )
}

// ------------------------------------------------------------------------------------ broker

function BrokerTab({ connected }: { connected: boolean }) {
  const { instruments, reloadInstruments, notify } = useApp()
  const view = useAsync(() => liveApi.broker(), [connected])
  if (!connected) return <Empty title="Broker data needs a cTrader connection">Read-only: account balance, open positions, pending orders and contract specifications. The simulated feed has no broker account.</Empty>
  if (view.loading && !view.data) return <Loading />
  const v = view.data!
  if (v.error) return <div className="p-2"><ErrorBox message={v.error} onRetry={view.reload} /></div>
  const applySpec = async (sym: string) => {
    const spec = v.specs.find(s => s.symbol === sym)
    const inst = instruments.find(i => i.symbol === sym)
    if (!spec || !inst) return
    await api.saveInstrument({ ...inst, pricePrecision: spec.digits, tickSize: (1 / 10 ** spec.digits).toFixed(spec.digits), pipSize: spec.pipSize,
      contractSize: spec.contractSize ?? inst.contractSize, minQuantity: spec.minLots ?? inst.minQuantity, quantityStep: spec.lotStep ?? inst.quantityStep })
    reloadInstruments(); notify(`${inst.displayName} now uses the broker's contract specification`)
  }
  return (
    <div className="p-2 grid grid-cols-[300px_1fr] gap-3">
      <div>
        {v.account && <>
          <Stat label="Broker" value={v.account.broker} />
          <Stat label="Account" value={`${v.account.accountId} (${v.account.live ? 'LIVE' : 'demo'})`} className={v.account.live ? 'warn' : ''} />
          <Stat label="Balance" value={`${formatMoney(v.account.balance)} ${v.account.currency}`} />
          <Stat label="Leverage" value={v.account.leverage} />
          <Stat label="Type" value={v.account.accountType.toLowerCase()} />
        </>}
        <div className="label mt-2 leading-snug">Read-only. YvEdge requests no trading permission and never sends orders.</div>
      </div>
      <div className="flex flex-col gap-3">
        <div>
          <div className="section-title mb-1">Open positions</div>
          {v.positions.length === 0 ? <div className="text-muted">None</div> : (
            <table className="data-table"><thead><tr><th>Symbol</th><th>Side</th><th>Lots</th><th>Price</th><th>SL</th><th>TP</th><th className="text-right">Swap</th></tr></thead>
              <tbody>{v.positions.map(p => <tr key={p.id}><td>{p.symbol}</td><td className={p.side === 'BUY' ? 'up' : 'down'}>{p.side}</td><td className="num">{p.lots}</td><td className="num">{p.price ?? '-'}</td><td className="num">{p.stopLoss ?? '-'}</td><td className="num">{p.takeProfit ?? '-'}</td><td className={`num text-right ${signClass(p.swap)}`}>{formatMoney(p.swap)}</td></tr>)}</tbody></table>
          )}
        </div>
        <div>
          <div className="section-title mb-1">Pending orders</div>
          {v.orders.length === 0 ? <div className="text-muted">None</div> : (
            <table className="data-table"><thead><tr><th>Symbol</th><th>Side</th><th>Type</th><th>Lots</th><th>Price</th></tr></thead>
              <tbody>{v.orders.map(o => <tr key={o.id}><td>{o.symbol}</td><td className={o.side === 'BUY' ? 'up' : 'down'}>{o.side}</td><td>{o.type.toLowerCase()}</td><td className="num">{o.lots}</td><td className="num">{o.price ?? '-'}</td></tr>)}</tbody></table>
          )}
        </div>
        <div>
          <div className="section-title mb-1">Contract specifications (broker vs YvEdge)</div>
          <table className="data-table"><thead><tr><th>Symbol</th><th>Broker name</th><th>Digits</th><th>Pip</th><th>Contract</th><th>Min lots</th><th>Step</th><th></th></tr></thead>
            <tbody>{v.specs.map(s => {
              const inst = instruments.find(i => i.symbol === s.symbol)
              const diff = (a: string | number | null, b: string | number | undefined) => a !== null && b !== undefined && Number(a) !== Number(b)
              return (
                <tr key={s.symbol}>
                  <td>{s.symbol}</td><td>{s.brokerSymbol}</td>
                  <td className={`num ${diff(s.digits, inst?.pricePrecision) ? 'warn' : ''}`}>{s.digits}</td>
                  <td className={`num ${diff(s.pipSize, inst?.pipSize) ? 'warn' : ''}`}>{s.pipSize}</td>
                  <td className={`num ${diff(s.contractSize, inst?.contractSize) ? 'warn' : ''}`}>{s.contractSize ?? '-'}</td>
                  <td className={`num ${diff(s.minLots, inst?.minQuantity) ? 'warn' : ''}`}>{s.minLots ?? '-'}</td>
                  <td className={`num ${diff(s.lotStep, inst?.quantityStep) ? 'warn' : ''}`}>{s.lotStep ?? '-'}</td>
                  <td><button className="btn" onClick={() => applySpec(s.symbol)}>Use broker values</button></td>
                </tr>
              )
            })}</tbody></table>
        </div>
      </div>
    </div>
  )
}

// ------------------------------------------------------------------------------------ settings panels

function ProviderPanel() {
  const { notify } = useApp()
  const settings = useAsync(() => liveApi.settings(), [])
  const creds = useAsync(() => liveApi.credentials(), [])
  const [clientId, setClientId] = useState('')
  const [clientSecret, setClientSecret] = useState('')
  const [access, setAccess] = useState('')
  const [refresh, setRefresh] = useState('')
  const [redirect, setRedirect] = useState<string | null>(null)
  useEffect(() => {
    const q = new URLSearchParams(location.hash.split('?')[1] ?? '')
    if (q.get('oauth') === 'ok') notify('cTrader access granted')
    if (q.get('oauth') === 'error') notify(`cTrader sign-in failed: ${q.get('reason') ?? ''}`, 'error')
  }, [notify])
  const c = creds.data
  const saveCreds = async () => {
    try {
      await liveApi.saveCredentials({ clientId: clientId || undefined, clientSecret: clientSecret || undefined, accessToken: access || undefined, refreshToken: refresh || undefined })
      setClientId(''); setClientSecret(''); setAccess(''); setRefresh(''); creds.reload(); notify('Credentials saved')
    } catch (e) { notify((e as Error).message, 'error') }
  }
  const signIn = async () => {
    try { const r = await liveApi.authUrl(); setRedirect(r.redirectUri); window.open(r.url, '_self') } catch (e) { notify((e as Error).message, 'error') }
  }
  return (
    <Panel className="shrink-0" title="cTrader connection" collapsible defaultOpen={!c?.accessToken}>
      <div className="p-2.5 flex flex-col gap-2">
        <div className="text-muted leading-snug">Free with a demo account at any cTrader broker. Register an Open API application at openapi.ctrader.com, then add <span className="num">{redirect ?? `${location.origin}/api/live/ctrader/callback`}</span> as its redirect URI.</div>
        {settings.data && (
          <div className="grid grid-cols-2 gap-2">
            <Field label="Environment">
              <select className="field" value={settings.data.environment} onChange={async e => settings.setData(await liveApi.saveSettings({ ...settings.data!, environment: e.target.value as 'demo' | 'live' }))}>
                <option value="demo">Demo</option><option value="live">Live (read-only)</option>
              </select>
            </Field>
            <Field label="Account id (optional)">
              <input className="field num" defaultValue={settings.data.accountId ?? ''} onBlur={async e => settings.setData(await liveApi.saveSettings({ ...settings.data!, accountId: e.target.value ? Number(e.target.value) : null }))} />
            </Field>
          </div>
        )}
        <Field label={`Client ID ${c?.clientId ? '(saved)' : ''}`}><input className="field" value={clientId} onChange={e => setClientId(e.target.value)} autoComplete="off" /></Field>
        <Field label={`Client secret ${c?.clientSecret ? '(saved)' : ''}`}><input className="field" type="password" value={clientSecret} onChange={e => setClientSecret(e.target.value)} autoComplete="off" /></Field>
        <details>
          <summary className="cursor-pointer label">Paste tokens instead (from the application's Playground)</summary>
          <div className="flex flex-col gap-2 pt-2">
            <Field label={`Access token ${c?.accessToken ? '(saved)' : ''}`}><input className="field" type="password" value={access} onChange={e => setAccess(e.target.value)} autoComplete="off" /></Field>
            <Field label={`Refresh token ${c?.refreshToken ? '(saved)' : ''}`}><input className="field" type="password" value={refresh} onChange={e => setRefresh(e.target.value)} autoComplete="off" /></Field>
          </div>
        </details>
        <div className="flex gap-1 flex-wrap">
          <button className="btn" onClick={saveCreds}>Save credentials</button>
          <button className="btn btn-primary" disabled={!c?.clientId || !c?.clientSecret} onClick={signIn}><Link2 size={12} />Sign in with cTrader</button>
          {c && (c.accessToken || c.clientId) && <button className="btn" onClick={async () => { await liveApi.saveCredentials({ clear: ['clientId', 'clientSecret', 'accessToken', 'refreshToken'] }); creds.reload() }}><Trash2 size={12} />Forget</button>}
        </div>
        {c && <div className={`label leading-snug ${c.secure ? '' : 'warn'}`}>Secrets are stored in the {c.store}. They are never shown again or sent to the browser.</div>}
      </div>
    </Panel>
  )
}

function ScannerPanel() {
  const { instruments, notify } = useApp()
  const scanner = useAsync(() => liveApi.scanner(), [])
  const defs = useAsync(() => strategyApi.strategies(), [])
  const configs = useAsync(() => strategyApi.configs(), [])
  const [draft, setDraft] = useState<ScannerSettings | null>(null)
  const [pick, setPick] = useState('')
  useEffect(() => { if (scanner.data) setDraft(scanner.data) }, [scanner.data])
  const save = useCallback(async (s: ScannerSettings) => {
    try { setDraft(await liveApi.saveScanner(s)); notify('Scanner saved') } catch (e) { notify((e as Error).message, 'error') }
  }, [notify])
  if (!draft) return <Panel className="shrink-0" title="Scanner"><div className="h-16"><Loading /></div></Panel>
  const add = () => {
    const [kind, id] = pick.split(':')
    let entry: ScannerEntry | null = null
    if (kind === 'def') { const d = defs.data?.find(x => x.id === id); if (d) entry = { id: crypto.randomUUID(), name: d.name, strategyId: d.id, params: {}, rules: null, symbols: instruments.map(i => i.symbol), enabled: true } }
    if (kind === 'cfg') { const c = configs.data?.find(x => x.id === id); if (c) entry = { id: crypto.randomUUID(), name: c.name, strategyId: c.strategyId, params: c.params, rules: c.strategyId === RULE_BUILDER_ID ? c.spec : null, symbols: instruments.map(i => i.symbol), enabled: true } }
    if (entry) setDraft({ ...draft, entries: [...draft.entries, entry] })
    setPick('')
  }
  const num = (k: keyof ScannerSettings, label: string, step = 1) => (
    <Field label={label}><input className="field num" type="number" step={step} value={String(draft[k])} onChange={e => setDraft({ ...draft, [k]: typeof draft[k] === 'string' ? e.target.value : Number(e.target.value) })} /></Field>
  )
  return (
    <Panel className="shrink-0" title="Scanner" collapsible>
      <div className="p-2.5 flex flex-col gap-2">
        <label className="flex items-center gap-2 font-medium"><input type="checkbox" checked={draft.enabled} onChange={e => save({ ...draft, enabled: e.target.checked })} />Scan live candles</label>
        {draft.entries.map((e, i) => (
          <div key={e.id} className="border border-line rounded-[3px] p-1.5 flex flex-col gap-1">
            <div className="flex items-center gap-2">
              <input type="checkbox" checked={e.enabled} aria-label={`Enable ${e.name}`} onChange={x => setDraft({ ...draft, entries: draft.entries.map((y, k) => k === i ? { ...y, enabled: x.target.checked } : y) })} />
              <span className="flex-1 truncate">{e.name}</span>
              <button className="btn btn-ghost btn-icon" aria-label={`Remove ${e.name}`} onClick={() => setDraft({ ...draft, entries: draft.entries.filter((_, k) => k !== i) })}><X size={12} /></button>
            </div>
            <div className="flex gap-2 flex-wrap">{instruments.map(inst => (
              <label key={inst.symbol} className="flex items-center gap-1 label"><input type="checkbox" checked={e.symbols.includes(inst.symbol)}
                onChange={x => setDraft({ ...draft, entries: draft.entries.map((y, k) => k === i ? { ...y, symbols: x.target.checked ? [...y.symbols, inst.symbol] : y.symbols.filter(s => s !== inst.symbol) } : y) })} />{inst.displayName}</label>
            ))}</div>
          </div>
        ))}
        <div className="flex gap-1">
          <select className="field flex-1" value={pick} onChange={e => setPick(e.target.value)} aria-label="Strategy to scan">
            <option value="">Add a strategy...</option>
            <optgroup label="Defaults">{(defs.data ?? []).map(d => <option key={d.id} value={`def:${d.id}`}>{d.name}</option>)}</optgroup>
            {(configs.data ?? []).length > 0 && <optgroup label="Saved">{configs.data!.map(c => <option key={c.id} value={`cfg:${c.id}`}>{c.name}</option>)}</optgroup>}
          </select>
          <button className="btn" disabled={!pick} onClick={add}>Add</button>
        </div>
        <details>
          <summary className="cursor-pointer label">Account, risk and safety rules</summary>
          <div className="grid grid-cols-2 gap-2 pt-2">
            {num('equity', 'Account equity')}
            {num('riskPercent', 'Risk per trade %', 0.1)}
            {num('leverage', 'Leverage (1:x)')}
            {num('commissionPerLotPerSide', 'Commission / lot / side', 0.1)}
            {num('expiryMinutes', 'Signal expiry (min)')}
            {num('maxQuoteAgeSeconds', 'Stale after (s)')}
            {num('maxSpreadMultiple', 'Max spread (x typical)', 0.5)}
            {num('maxEntryDeviationR', 'Max chase past entry (R)', 0.1)}
            {num('maxDailyLossPercent', 'Daily loss limit %', 0.5)}
            {num('lookbackDays', 'History per evaluation (days)')}
          </div>
        </details>
        <details>
          <summary className="cursor-pointer label">News filter{draft.newsFilter?.enabled ? ': on' : ': off'}</summary>
          <NewsFilterFields value={draft.newsFilter} onChange={v => setDraft({ ...draft, newsFilter: v })} idPrefix="Scanner" />
        </details>
        <details>
          <summary className="cursor-pointer label">Telegram notifications</summary>
          <TelegramSettings draft={draft} setDraft={setDraft} />
        </details>
        <button className="btn btn-primary justify-center" onClick={() => save(draft)}>Save scanner</button>
      </div>
    </Panel>
  )
}

function TelegramSettings({ draft, setDraft }: { draft: ScannerSettings; setDraft: (s: ScannerSettings) => void }) {
  const { notify } = useApp()
  const [token, setToken] = useState('')
  const creds = useAsync(() => liveApi.credentials(), [])
  return (
    <div className="flex flex-col gap-2 pt-2">
      <label className="flex items-center gap-2"><input type="checkbox" checked={draft.telegram} onChange={e => setDraft({ ...draft, telegram: e.target.checked })} />Send setups to Telegram</label>
      <Field label={`Bot token ${creds.data?.telegramBotToken ? '(saved)' : ''}`}><input className="field" type="password" value={token} onChange={e => setToken(e.target.value)} autoComplete="off" /></Field>
      <Field label="Chat id"><input className="field num" value={draft.telegramChatId} onChange={e => setDraft({ ...draft, telegramChatId: e.target.value })} /></Field>
      <div className="flex gap-1">
        <button className="btn" disabled={!token} onClick={async () => { await liveApi.saveCredentials({ telegramBotToken: token }); setToken(''); creds.reload(); notify('Bot token saved') }}>Save token</button>
        <button className="btn" onClick={async () => { const r = await liveApi.testTelegram(); notify(r.result === 'sent' ? 'Test message sent' : r.result, r.result === 'sent' ? 'info' : 'error') }}><Send size={12} />Test</button>
      </div>
      <div className="label">Save the scanner after changing the chat id.</div>
    </div>
  )
}

function NotificationPrefs() {
  const [desktop, setDesktop] = usePersistentState('notify.desktop', false)
  const supported = typeof Notification !== 'undefined'
  return (
    <Panel className="shrink-0" title="Desktop notifications" collapsible defaultOpen={false}>
      <div className="p-2.5 flex flex-col gap-2">
        {!supported ? <div className="text-muted">This browser does not support desktop notifications.</div> : (
          <label className="flex items-center gap-2"><input type="checkbox" checked={desktop} onChange={async e => {
            if (e.target.checked && Notification.permission !== 'granted') { const p = await Notification.requestPermission(); if (p !== 'granted') return }
            setDesktop(e.target.checked)
          }} />Show setups and expiries as desktop notifications</label>
        )}
        <div className="label leading-snug">In-app notifications always appear while YvEdge is open. Notifications are only sent for signals on fresh data.</div>
      </div>
    </Panel>
  )
}

/** News filter state per scanned instrument and the next matching events, on the live clock. */
function NewsPanel({ minute }: { minute: number }) {
  const { settings } = useApp()
  const [news, setNews] = useState<LiveNews | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => { calendarApi.live().then(n => { setNews(n); setError(null) }, e => setError(e.message)) }, [minute])
  const label = (s: string) => s === 'BLOCKED' ? 'Blackout' : s === 'CLEAR' ? 'Clear' : s === 'NOT_EVALUATED' ? 'Not evaluated' : 'Filter off'
  return (
    <Panel className="shrink-0" title="News" collapsible>
      {error ? <div className="p-2"><ErrorBox message={error} /></div> : !news ? <div className="h-12"><Loading /></div> : (
        <div className="p-2 flex flex-col gap-1.5">
          <table className="data-table"><tbody>
            {news.symbols.map(s => (
              <tr key={s.symbol} title={s.check.reason}>
                <td className="font-medium">{s.symbol}</td>
                <td className={s.check.status === 'BLOCKED' ? 'warn font-medium' : s.check.status === 'NOT_EVALUATED' ? 'warn' : 'text-muted'}>{label(s.check.status)}</td>
                <td className="text-right label">{s.next ? `${s.next.currency} ${relativeTime(s.next.time, news.now)}` : 'no event listed'}</td>
              </tr>
            ))}
          </tbody></table>
          {news.symbols.some(s => s.check.status === 'NOT_EVALUATED') && <div className="label leading-snug warn">No calendar data covers the current period: import or fetch it on the Calendar page.</div>}
          {news.upcoming.length > 0 && <>
            <div className="label">Next {news.filter.minImpact.toLowerCase()}+ impact events (48 h)</div>
            {news.upcoming.slice(0, 6).map((e, i) => (
              <div key={i} className={`flex gap-2 ${e.time < news.now ? 'text-muted' : ''}`} title={formatDateTime(e.time, settings.timeZone)}>
                <span className="num w-[86px] shrink-0">{relativeTime(e.time, news.now)}</span><span className="num font-medium">{e.currency}</span><span className="truncate">{e.title}</span>
              </div>
            ))}
          </>}
        </div>
      )}
    </Panel>
  )
}
