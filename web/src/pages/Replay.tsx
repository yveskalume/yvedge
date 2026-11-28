import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ArrowLeft, ChevronRight, ChevronsRight, Pause, Play, RotateCcw, Trash2, X } from 'lucide-react'
import { api, assistantApi, strategyApi, type AssistantResponse, type ChartView, type OrderType, type ReplayState, type Side, type Timeframe } from '../api'
import { ChartArea, DEFAULT_INDICATORS, TimeframeSelect, type IndicatorConfig } from '../chart/ChartArea'
import type { PriceLevel, TradeMarker } from '../chart/Chart'
import { durationLabel, formatDateTime, formatMoney, formatPrice, parseDecimal, signClass, zonedLocalToMs } from '../format'
import { Empty, ErrorBox, Field, Loading, Notice, Panel, Stat, Tabs, useApp, useAsync, useInstrument, usePersistentState, useResizable } from '../ui'
import { PositionSizer } from './PositionSizer'

export function Replay() {
  const [sessionId, setSessionId] = usePersistentState<string | null>('replay.session', null)
  if (sessionId) return <ReplaySessionView id={sessionId} onExit={() => setSessionId(null)} />
  return <ReplayHome onOpen={setSessionId} />
}

// ------------------------------------------------------------------------------------ home

function ReplayHome({ onOpen }: { onOpen: (id: string) => void }) {
  const { settings, instruments } = useApp()
  const list = useAsync(() => api.replays(), [])
  const [symbol, setSymbol] = useState(instruments[0]?.symbol ?? 'EURUSD')
  const [start, setStart] = useState('')
  const [historyDays, setHistoryDays] = useState('10')
  const [balance, setBalance] = useState('10000')
  const [leverage, setLeverage] = useState('30')
  const [commission, setCommission] = useState('3.50')
  const [spread, setSpread] = useState('')
  const [slippage, setSlippage] = useState('0')
  const [policy, setPolicy] = useState<'STOP_LOSS_FIRST' | 'TAKE_PROFIT_FIRST'>('STOP_LOSS_FIRST')
  const [maxRisk, setMaxRisk] = useState('2')
  const [maxDaily, setMaxDaily] = useState('5')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const coverage = useAsync(() => api.coverage(symbol), [symbol])
  const inst = useInstrument(symbol)

  const create = async () => {
    setError(null)
    const startTime = zonedLocalToMs(start, settings.timeZone)
    if (Number.isNaN(startTime)) { setError('Choose a start date and time'); return }
    setBusy(true)
    try {
      const s = await api.createReplay({
        symbol, startTime, historyDays: Number(historyDays),
        execution: {
          initialBalance: parseDecimal(balance) ?? '10000', leverage: parseDecimal(leverage) ?? '30',
          commissionPerLotPerSide: parseDecimal(commission) ?? '0',
          fallbackSpread: parseDecimal(spread) ?? (symbol === 'XAUUSD' ? '0.300' : '0.00010'),
          slippage: parseDecimal(slippage) ?? '0', ambiguityPolicy: policy,
        },
        limits: { maxRiskPerTradePercent: parseDecimal(maxRisk), maxDailyLossPercent: parseDecimal(maxDaily), maxOpenPositions: 5 },
      })
      onOpen(s.id)
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }

  const cov = coverage.data?.coverage
  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1100px] mx-auto grid grid-cols-[1fr_380px] gap-3">
        <Panel title="Replay sessions">
          {list.loading ? <div className="h-24"><Loading /></div> : list.error ? <div className="p-2"><ErrorBox message={list.error} onRetry={list.reload} /></div>
            : (list.data ?? []).length === 0 ? <div className="h-40"><Empty title="No replay sessions">Create one on the right. Sessions are saved automatically and can be resumed at any time.</Empty></div>
            : (
              <table className="data-table">
                <thead><tr><th>Name</th><th>Simulation time</th><th>Last opened</th><th></th></tr></thead>
                <tbody>
                  {list.data!.map(s => (
                    <tr key={s.id} className="cursor-pointer" onClick={() => onOpen(s.id)}>
                      <td className="font-medium">{s.name}</td>
                      <td className="num">{formatDateTime(s.time, settings.timeZone)}</td>
                      <td className="num text-muted">{formatDateTime(s.updatedAt, settings.timeZone)}</td>
                      <td className="text-right">
                        <button className="btn btn-ghost btn-icon" aria-label={`Delete ${s.name}`} onClick={async e => {
                          e.stopPropagation()
                          if (window.confirm(`Delete "${s.name}" and its trades from the journal?`)) { await api.deleteReplay(s.id); list.reload() }
                        }}><Trash2 size={13} /></button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
        </Panel>
        <Panel title="New replay session">
          <div className="p-2.5 flex flex-col gap-2.5">
            <div className="grid grid-cols-2 gap-2">
              <Field label="Instrument">
                <select className="field" value={symbol} onChange={e => setSymbol(e.target.value)}>
                  {instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}
                </select>
              </Field>
              <Field label="History shown (days)"><input className="field num" value={historyDays} onChange={e => setHistoryDays(e.target.value)} /></Field>
            </div>
            <Field label={`Start (${settings.timeZone})`} hint={cov?.first ? `Data available ${formatDateTime(cov.first, settings.timeZone)} to ${formatDateTime(cov.last!, settings.timeZone)}` : 'No data imported for this instrument'}>
              <input className="field num" type="datetime-local" value={start} onChange={e => setStart(e.target.value)} aria-label="Replay start" />
            </Field>
            <div className="section-title mt-1">Account and costs</div>
            <div className="grid grid-cols-2 gap-2">
              <Field label="Initial balance (USD)"><input className="field num" value={balance} onChange={e => setBalance(e.target.value)} /></Field>
              <Field label="Leverage (1:x)"><input className="field num" value={leverage} onChange={e => setLeverage(e.target.value)} /></Field>
              <Field label="Commission / lot / side"><input className="field num" value={commission} onChange={e => setCommission(e.target.value)} /></Field>
              <Field label="Spread if no ask data" hint={inst ? `price units, e.g. ${symbol === 'XAUUSD' ? '0.300' : '0.00010'}` : undefined}><input className="field num" value={spread} placeholder={symbol === 'XAUUSD' ? '0.300' : '0.00010'} onChange={e => setSpread(e.target.value)} /></Field>
              <Field label="Slippage (price units)"><input className="field num" value={slippage} onChange={e => setSlippage(e.target.value)} /></Field>
              <Field label="SL and TP in one bar">
                <select className="field" value={policy} onChange={e => setPolicy(e.target.value as typeof policy)}>
                  <option value="STOP_LOSS_FIRST">Assume stop loss first</option>
                  <option value="TAKE_PROFIT_FIRST">Assume take profit first</option>
                </select>
              </Field>
              <Field label="Max risk per trade %"><input className="field num" value={maxRisk} onChange={e => setMaxRisk(e.target.value)} /></Field>
              <Field label="Max daily loss %"><input className="field num" value={maxDaily} onChange={e => setMaxDaily(e.target.value)} /></Field>
            </div>
            {error && <ErrorBox message={error} />}
            <button className="btn btn-primary justify-center" disabled={busy} onClick={create}>Create and open</button>
          </div>
        </Panel>
      </div>
    </div>
  )
}

// ------------------------------------------------------------------------------------ session

const SPEEDS = [1, 2, 4, 8, 16]

function ReplaySessionView({ id, onExit }: { id: string; onExit: () => void }) {
  const { settings, notify } = useApp()
  const [tf, setTf] = usePersistentState<Timeframe>('replay.tf', 'M15')
  const [indicators, setIndicators] = usePersistentState<IndicatorConfig[]>('replay.indicators', DEFAULT_INDICATORS)
  const [state, setState] = useState<ReplayState | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [playing, setPlaying] = useState(false)
  const [speed, setSpeed] = usePersistentState('replay.speed', 2)
  const [jump, setJump] = useState('')
  const [prefill, setPrefill] = useState<Prefill | null>(null)
  const busy = useRef(false)
  const bottom = useResizable('replay.bottom', 200, 90, 480, 'y', true)
  const right = useResizable('replay.right', 310, 240, 520, 'x', true)

  const view: ChartView = useMemo(() => ({ timeframe: tf, limit: 1500, indicators: indicators.map(i => ({ id: i.id, params: i.params, key: i.key })) }), [tf, indicators])
  const viewRef = useRef(view)
  viewRef.current = view

  const run = useCallback(async (f: (v: ChartView) => Promise<ReplayState>) => {
    if (busy.current) return
    busy.current = true
    try {
      const s = await f(viewRef.current)
      setState(s)
      setError(null)
      for (const m of s.messages) notify(m, /rejected|must|exceed|insufficient|not found|limit|below|above/i.test(m) && !/accepted|queued|cancelled/i.test(m) ? 'error' : 'info')
      if (s.finished) setPlaying(false)
    } catch (e) {
      const msg = (e as Error).message
      setError(msg)
      setPlaying(false)
    } finally { busy.current = false }
  }, [notify])

  useEffect(() => { run(v => api.replayView(id, v)) }, [id, view, run])

  useEffect(() => {
    if (!playing) return
    const t = setInterval(() => run(v => api.step(id, v, 1, tf)), 1000 / speed)
    return () => clearInterval(t)
  }, [playing, speed, tf, id, run])

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement
      if (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT') return
      if (e.key === ' ') { e.preventDefault(); setPlaying(p => !p) }
      if (e.key === 'ArrowRight') { e.preventDefault(); run(v => api.step(id, v, 1, e.shiftKey ? 'M1' : tf)) }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [id, tf, run])

  const inst = useInstrument(state?.symbol ?? '')
  const precision = inst?.pricePrecision ?? 5

  const levels = useMemo<PriceLevel[]>(() => {
    if (!state) return []
    const out: PriceLevel[] = []
    for (const { position: p, unrealizedPnl } of state.positions) {
      out.push({ price: Number(p.entryPrice), color: 'accent', title: `${p.side} ${p.lots} ${formatMoney(unrealizedPnl)}` })
      if (p.stopLoss) out.push({ price: Number(p.stopLoss), color: 'down', title: `SL #${p.id}`, dashed: true })
      if (p.takeProfit) out.push({ price: Number(p.takeProfit), color: 'up', title: `TP #${p.id}`, dashed: true })
    }
    for (const o of state.orders) if (o.request.price) out.push({ price: Number(o.request.price), color: 'muted', title: `${o.request.side} ${o.request.type} ${o.request.lots}`, dashed: true })
    return out
  }, [state])

  const markers = useMemo<TradeMarker[]>(() => {
    if (!state) return []
    const m: TradeMarker[] = []
    for (const t of state.trades) {
      m.push({ time: t.entryTime, side: t.side, kind: 'entry', text: t.side === 'BUY' ? 'Buy' : 'Sell' })
      m.push({ time: t.exitTime, side: t.side, kind: 'exit', text: formatMoney(t.netPnl) })
    }
    for (const { position: p } of state.positions) m.push({ time: p.entryTime, side: p.side, kind: 'entry', text: p.side === 'BUY' ? 'Buy' : 'Sell' })
    return m
  }, [state])

  if (error && !state) return <div className="p-3 flex flex-col gap-2"><ErrorBox message={error} /><button className="btn self-start" onClick={onExit}><ArrowLeft size={13} />Back to sessions</button></div>
  if (!state) return <Loading label="Rebuilding replay session" />

  const progress = (state.cursor - state.startIndex) / Math.max(1, state.totalBars - state.startIndex)

  return (
    <div className="flex h-full min-h-0">
      <div className="flex-1 min-w-0 flex flex-col">
        <div className="flex-1 min-h-0 bg-panel border-b border-line">
          <ChartArea
            symbol={state.symbol}
            timeframe={tf}
            bars={state.chart.bars}
            indicators={state.chart.indicators}
            indicatorConfigs={indicators}
            onIndicatorConfigsChange={setIndicators}
            levels={levels}
            markers={markers}
            followLatest
            resetKey={`${id}:${tf}`}
            toolbarLeft={<>
              <button className="btn btn-icon" title="Back to sessions" onClick={onExit}><ArrowLeft size={14} /></button>
              <span className="font-medium max-w-[220px] truncate" title={state.name}>{state.name}</span>
              <TimeframeSelect value={tf} onChange={setTf} />
            </>}
            toolbarRight={<div className="flex items-center gap-1.5" aria-label="Replay controls">
              <span className="num text-[12px] px-1.5" data-testid="sim-time" title="Simulation time (close of the last revealed minute)">{formatDateTime(state.time, settings.timeZone)}</span>
              <button className="btn btn-icon" title="Play / pause (Space)" aria-label={playing ? 'Pause' : 'Play'} disabled={state.finished} onClick={() => setPlaying(!playing)}>{playing ? <Pause size={14} /> : <Play size={14} />}</button>
              <select className="field" value={speed} onChange={e => setSpeed(Number(e.target.value))} aria-label="Speed" title="Candles per second">
                {SPEEDS.map(s => <option key={s} value={s}>{s}/s</option>)}
              </select>
              <button className="btn btn-icon" title={`Next ${tf} candle (Right arrow)`} aria-label="Next candle" disabled={state.finished} onClick={() => run(v => api.step(id, v, 1, tf))}><ChevronRight size={14} /></button>
              <button className="btn btn-icon" title="Next minute (Shift + Right arrow)" aria-label="Next minute" disabled={state.finished} onClick={() => run(v => api.step(id, v, 1, 'M1'))}><ChevronsRight size={14} /></button>
              <input className="field num w-[150px]" type="datetime-local" value={jump} onChange={e => setJump(e.target.value)} aria-label="Jump to" />
              <button className="btn" disabled={!jump} title="Jumping back rewinds the session and drops later actions" onClick={() => run(v => api.jump(id, v, zonedLocalToMs(jump, settings.timeZone)))}>Jump</button>
              <button className="btn btn-icon" title="Restart session" aria-label="Restart" onClick={() => { if (window.confirm('Restart this session? All orders and trades in it are cleared.')) run(v => api.restart(id, v)) }}><RotateCcw size={14} /></button>
            </div>}
            overlay={<div className="absolute left-0 right-0 bottom-0 h-[2px] bg-line"><div className="h-full bg-accent" style={{ width: `${progress * 100}%` }} /></div>}
          />
        </div>
        {bottom.handle}
        <div style={{ height: bottom.size }} className="shrink-0 bg-panel flex flex-col min-h-0">
          <ReplayTabs state={state} precision={precision} run={run} id={id} />
        </div>
      </div>
      {right.handle}
      <aside style={{ width: right.size }} className="shrink-0 flex flex-col gap-1.5 p-1.5 overflow-y-auto border-l border-line">
        {error && <ErrorBox message={error} />}
        {state.finished && <Notice kind="warn">End of the loaded data. Create a new session to continue further.</Notice>}
        <Panel title="Account (simulated)">
          <div className="px-2.5 py-1.5">
            <Stat label="Balance" value={formatMoney(state.account.balance)} />
            <Stat label="Equity" value={formatMoney(state.account.equity)} />
            <Stat label="Unrealized P&L" value={formatMoney(state.account.unrealizedPnl)} className={signClass(state.account.unrealizedPnl)} />
            <Stat label="Realized P&L" value={formatMoney(state.account.realizedPnl)} className={signClass(state.account.realizedPnl)} />
            <Stat label="Used margin" value={formatMoney(state.account.usedMargin)} />
            <Stat label="Free margin" value={formatMoney(state.account.freeMargin)} />
            <Stat label="Margin level" value={state.account.marginLevel ? `${(Number(state.account.marginLevel) * 100).toFixed(0)}%` : '-'} />
            <Stat label="Buying power" value={formatMoney(state.account.buyingPower)} />
            {state.quote && <Stat label="Bid / ask" value={`${formatPrice(state.quote.bid, precision)} / ${formatPrice(state.quote.ask, precision)}`} />}
          </div>
        </Panel>
        <OrderTicket state={state} precision={precision} run={run} id={id} prefill={prefill} />
        <StrategyAssistant id={id} time={state.time} precision={precision} onUse={p => setPrefill({ ...p, nonce: Date.now() })} />
      </aside>
    </div>
  )
}

interface Prefill { side: Side; stopLoss: string; takeProfit: string; nonce: number }

function OrderTicket({ state, precision, run, id, prefill }: { state: ReplayState; precision: number; run: (f: (v: ChartView) => Promise<ReplayState>) => void; id: string; prefill: Prefill | null }) {
  const [side, setSide] = useState<Side>('BUY')
  const [type, setType] = useState<OrderType>('MARKET')
  const [lots, setLots] = useState('0.10')
  const [price, setPrice] = useState('')
  const [sl, setSl] = useState('')
  const [tp, setTp] = useState('')
  const [showSizer, setShowSizer] = useState(false)
  const inst = useInstrument(state.symbol)
  const ref = side === 'BUY' ? state.quote?.ask : state.quote?.bid
  useEffect(() => {
    if (!prefill) return
    setSide(prefill.side); setType('MARKET'); setSl(prefill.stopLoss); setTp(prefill.takeProfit); setShowSizer(true)
  }, [prefill])

  const submit = (s: Side) => {
    const l = parseDecimal(lots)
    if (!l) return
    run(v => api.submitOrder(id, v, { side: s, type, lots: l, price: type === 'MARKET' ? null : parseDecimal(price), stopLoss: parseDecimal(sl), takeProfit: parseDecimal(tp) }))
  }

  return (
    <Panel title="Order ticket">
      <div className="p-2.5 flex flex-col gap-2">
        <div className="grid grid-cols-3 gap-1">
          {(['MARKET', 'LIMIT', 'STOP'] as OrderType[]).map(t => <button key={t} className={`btn justify-center ${type === t ? 'active' : ''}`} onClick={() => setType(t)}>{t.toLowerCase()}</button>)}
        </div>
        <div className="grid grid-cols-2 gap-2">
          <Field label={`Lots (min ${inst?.minQuantity}, step ${inst?.quantityStep})`}><input className="field num" value={lots} onChange={e => setLots(e.target.value)} aria-label="Lots" /></Field>
          {type !== 'MARKET' ? <Field label="Trigger price"><input className="field num" value={price} onChange={e => setPrice(e.target.value)} placeholder={ref} aria-label="Trigger price" /></Field> : <div />}
          <Field label="Stop loss"><input className="field num" value={sl} onChange={e => setSl(e.target.value)} aria-label="Stop loss" /></Field>
          <Field label="Take profit"><input className="field num" value={tp} onChange={e => setTp(e.target.value)} aria-label="Take profit" /></Field>
        </div>
        <div className="grid grid-cols-2 gap-1">
          <button className="btn btn-sell justify-center flex-col h-auto! py-1" onClick={() => { setSide('SELL'); submit('SELL') }} disabled={state.finished}>
            <span>Sell</span><span className="num text-[11px] opacity-90">{state.quote ? formatPrice(state.quote.bid, precision) : '-'}</span>
          </button>
          <button className="btn btn-buy justify-center flex-col h-auto! py-1" onClick={() => { setSide('BUY'); submit('BUY') }} disabled={state.finished}>
            <span>Buy</span><span className="num text-[11px] opacity-90">{state.quote ? formatPrice(state.quote.ask, precision) : '-'}</span>
          </button>
        </div>
        <div className="label leading-snug">Market orders fill at the next bar's open (buy at ask, sell at bid), never at a price already shown.</div>
        <button className="btn justify-center" onClick={() => setShowSizer(!showSizer)}>{showSizer ? 'Hide' : 'Show'} risk calculator</button>
        {showSizer && (
          <div className="border border-line rounded-[3px] -mx-1">
            <PositionSizer compact symbol={state.symbol} equity={state.account.equity} defaultEntry={state.quote ? Number(state.quote.ask) : undefined}
              onApply={r => { setLots(r.lots); setSl(r.stopLoss); setTp(r.takeProfit ?? ''); setSide(r.side) }} />
          </div>
        )}
      </div>
    </Panel>
  )
}

function ReplayTabs({ state, precision, run, id }: { state: ReplayState; precision: number; run: (f: (v: ChartView) => Promise<ReplayState>) => void; id: string }) {
  const { settings } = useApp()
  const [tab, setTab] = usePersistentState<'positions' | 'orders' | 'history' | 'log'>('replay.tab', 'positions')
  const [edit, setEdit] = useState<{ pid: number; sl: string; tp: string; lots: string } | null>(null)
  return (
    <>
      <Tabs value={tab} onChange={setTab} tabs={[
        { id: 'positions', label: `Positions (${state.positions.length})` },
        { id: 'orders', label: `Pending orders (${state.orders.length})` },
        { id: 'history', label: `History (${state.trades.length})` },
        { id: 'log', label: 'Execution log' },
      ]} />
      <div className="flex-1 min-h-0 overflow-auto">
        {tab === 'positions' && (state.positions.length === 0 ? <Empty title="No open positions" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>Side</th><th>Lots</th><th>Entry</th><th>Opened</th><th>SL</th><th>TP</th><th>Swap</th><th className="text-right">Unrealized</th><th></th></tr></thead>
            <tbody>
              {state.positions.map(({ position: p, unrealizedPnl }) => (
                <tr key={p.id}>
                  <td className="num">{p.id}</td>
                  <td className={p.side === 'BUY' ? 'up' : 'down'}>{p.side}</td>
                  <td className="num">{p.lots}</td>
                  <td className="num">{formatPrice(p.entryPrice, precision)}{p.askSource === 'MODELED_SPREAD' && <span className="text-muted" title="No ask data: ask = bid + configured spread"> *</span>}</td>
                  <td className="num">{formatDateTime(p.entryTime, settings.timeZone)}</td>
                  {edit?.pid === p.id ? <>
                    <td><input className="field num w-24" value={edit.sl} onChange={e => setEdit({ ...edit, sl: e.target.value })} aria-label="New stop loss" /></td>
                    <td><input className="field num w-24" value={edit.tp} onChange={e => setEdit({ ...edit, tp: e.target.value })} aria-label="New take profit" /></td>
                  </> : <>
                    <td className="num">{p.stopLoss ?? '-'}</td>
                    <td className="num">{p.takeProfit ?? '-'}</td>
                  </>}
                  <td className="num">{formatMoney(p.swap)}</td>
                  <td className={`num text-right ${signClass(unrealizedPnl)}`}>{formatMoney(unrealizedPnl)}</td>
                  <td className="text-right">
                    {edit?.pid === p.id ? <div className="flex gap-1 justify-end">
                      <input className="field num w-16" value={edit.lots} onChange={e => setEdit({ ...edit, lots: e.target.value })} aria-label="Lots to close" title="Lots to close" />
                      <button className="btn" onClick={() => { run(v => api.closePosition(id, v, p.id, parseDecimal(edit.lots) ?? undefined)); setEdit(null) }}>Close lots</button>
                      <button className="btn btn-primary" onClick={() => { run(v => api.modifyPosition(id, v, p.id, parseDecimal(edit.sl), parseDecimal(edit.tp))); setEdit(null) }}>Save</button>
                      <button className="btn btn-icon" aria-label="Cancel edit" onClick={() => setEdit(null)}><X size={12} /></button>
                    </div> : <div className="flex gap-1 justify-end">
                      <button className="btn" onClick={() => setEdit({ pid: p.id, sl: p.stopLoss ?? '', tp: p.takeProfit ?? '', lots: p.lots })}>Modify</button>
                      <button className="btn" onClick={() => run(v => api.closePosition(id, v, p.id))}>Close</button>
                    </div>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ))}
        {tab === 'orders' && (state.orders.length === 0 ? <Empty title="No pending orders" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>Type</th><th>Side</th><th>Lots</th><th>Price</th><th>SL</th><th>TP</th><th>Created</th><th></th></tr></thead>
            <tbody>
              {state.orders.map(o => (
                <tr key={o.id}>
                  <td className="num">{o.id}</td><td>{o.request.type.toLowerCase()}</td>
                  <td className={o.request.side === 'BUY' ? 'up' : 'down'}>{o.request.side}</td>
                  <td className="num">{o.request.lots}</td><td className="num">{o.request.price ?? 'next open'}</td>
                  <td className="num">{o.request.stopLoss ?? '-'}</td><td className="num">{o.request.takeProfit ?? '-'}</td>
                  <td className="num">{formatDateTime(o.createdAt, settings.timeZone)}</td>
                  <td className="text-right"><button className="btn" onClick={() => run(v => api.cancelOrder(id, v, o.id))}>Cancel</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        ))}
        {tab === 'history' && (state.trades.length === 0 ? <Empty title="No closed trades in this session" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>Side</th><th>Lots</th><th>Entry</th><th>Exit</th><th>Held</th><th>Reason</th><th className="text-right">Gross</th><th className="text-right">Commission</th><th className="text-right">Swap</th><th className="text-right">Net</th><th className="text-right">R</th></tr></thead>
            <tbody>
              {[...state.trades].reverse().map(t => (
                <tr key={t.id}>
                  <td className="num">{t.id}</td>
                  <td className={t.side === 'BUY' ? 'up' : 'down'}>{t.side}</td>
                  <td className="num">{t.lots}</td>
                  <td className="num">{formatPrice(t.entryPrice, precision)}</td>
                  <td className="num">{formatPrice(t.exitPrice, precision)}</td>
                  <td className="num">{durationLabel(t.exitTime - t.entryTime)}</td>
                  <td title={t.exitNote}>{t.exitReason.replace('_', ' ').toLowerCase()}{t.ambiguous && <span className="warn"> ambiguous</span>}{t.gapped && <span className="warn"> gap</span>}</td>
                  <td className={`num text-right ${signClass(t.grossPnl)}`}>{formatMoney(t.grossPnl)}</td>
                  <td className="num text-right">{formatMoney(t.commission)}</td>
                  <td className="num text-right">{formatMoney(t.swap)}</td>
                  <td className={`num text-right ${signClass(t.netPnl)}`}>{formatMoney(t.netPnl)}</td>
                  <td className="num text-right">{t.rMultiple ?? '-'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ))}
        {tab === 'log' && (
          <table className="data-table">
            <thead><tr><th>Time</th><th>Event</th><th>Message</th></tr></thead>
            <tbody>
              {[...state.events].reverse().map((e, i) => (
                <tr key={i}><td className="num">{e.time > 0 ? formatDateTime(e.time, settings.timeZone) : '-'}</td><td className="text-muted">{e.type.toLowerCase().replace(/_/g, ' ')}</td><td className="whitespace-normal">{e.message}</td></tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </>
  )
}

function StrategyAssistant({ id, time, precision, onUse }: { id: string; time: number; precision: number; onUse: (p: { side: Side; stopLoss: string; takeProfit: string }) => void }) {
  const { settings } = useApp()
  const defs = useAsync(() => strategyApi.strategies(), [])
  const configs = useAsync(() => strategyApi.configs(), [])
  const [source, setSource] = usePersistentState('replay.assistant', '')
  const [result, setResult] = useState<AssistantResponse | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)

  const [kind, ref] = source.split(':')
  const cfg = kind === 'cfg' ? configs.data?.find(c => c.id === ref) : undefined
  const strategyId = cfg?.strategyId ?? (kind === 'def' ? ref : undefined)
  const params = useMemo(() => cfg?.params ?? {}, [cfg])
  const rules = cfg?.spec ?? null

  useEffect(() => {
    if (!strategyId) { setResult(null); return }
    let alive = true
    setLoading(true)
    const t = setTimeout(() => {
      assistantApi.evaluate(id, strategyId, params, rules)
        .then(r => { if (alive) { setResult(r); setError(null) } }, e => { if (alive) setError(e.message) })
        .finally(() => { if (alive) setLoading(false) })
    }, 250)
    return () => { alive = false; clearTimeout(t) }
  }, [id, strategyId, params, rules, time])

  const latest = result?.signals[0]
  const fresh = latest && result?.evaluatedAt === latest.time
  return (
    <Panel title="Strategy assistant" collapsible>
      <div className="p-2.5 flex flex-col gap-2">
        <select className="field" value={source} onChange={e => setSource(e.target.value)} aria-label="Assistant strategy">
          <option value="">Off</option>
          <optgroup label="Defaults">{(defs.data ?? []).map(d => <option key={d.id} value={`def:${d.id}`}>{d.name}</option>)}</optgroup>
          {(configs.data ?? []).length > 0 && <optgroup label="Saved">{configs.data!.map(c => <option key={c.id} value={`cfg:${c.id}`}>{c.name}</option>)}</optgroup>}
        </select>
        {!strategyId ? <div className="label leading-snug">Pick a strategy to see, at every step, which of its rules hold on the candles revealed so far and when it would enter. It never trades for you.</div> : error ? <ErrorBox message={error} /> : !result ? <Loading /> : (
          <>
            <div className="flex items-baseline justify-between gap-2">
              <span className="label">{result.entryTimeframe} close {result.evaluatedAt ? formatDateTime(result.evaluatedAt, settings.timeZone) : '-'}</span>
              {loading && <span className="label">updating</span>}
            </div>
            <div className="font-medium leading-snug">{result.state}</div>
            <div className="flex flex-col gap-0.5 text-[11.5px] leading-snug">
              {result.conditions.map((c, i) => (
                <div key={i}>
                  <span className={c.status === 'SATISFIED' ? 'up' : c.status === 'PENDING' ? 'warn' : 'down'}>{c.status === 'SATISFIED' ? 'Yes' : c.status === 'PENDING' ? 'Waiting' : c.status === 'FAILED' ? 'No' : 'Invalidated'}</span>{' '}
                  {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}
                </div>
              ))}
            </div>
            {latest && (
              <div className={`border rounded-[3px] p-2 flex flex-col gap-1 ${fresh ? 'border-accent' : 'border-line'}`}>
                <div className="flex items-center gap-2">
                  <span className={latest.decision.side === 'BUY' ? 'up font-medium' : 'down font-medium'}>{latest.decision.side === 'BUY' ? 'Long' : 'Short'} signal</span>
                  <span className="label">{fresh ? 'on the latest close' : formatDateTime(latest.time, settings.timeZone)}</span>
                </div>
                <Stat label="Stop / target" value={`${latest.decision.stopLoss.toFixed(precision)} / ${latest.decision.takeProfit?.toFixed(precision) ?? '-'}`} />
                {fresh
                  ? <button className="btn btn-primary justify-center" onClick={() => onUse({ side: latest.decision.side, stopLoss: latest.decision.stopLoss.toFixed(precision), takeProfit: latest.decision.takeProfit?.toFixed(precision) ?? '' })}>Copy to order ticket</button>
                  : <div className="label">Older signal; it is not a current opportunity.</div>}
              </div>
            )}
            <div className="label">{result.signals.length} signal(s) since the session start. Evaluated on closed candles only.</div>
          </>
        )}
      </div>
    </Panel>
  )
}
