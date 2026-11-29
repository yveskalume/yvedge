import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ArrowLeft, Play, Square, Trash2, X } from 'lucide-react'
import {
  api, liveApi, paperApi, strategyApi, DEFAULT_NEWS_FILTER, RULE_BUILDER_ID, type ChartData, type LiveStatus, type NewsFilterConfig, type OrderType,
  type PaperCommand, type PaperPerformance, type PaperState, type Side, type Timeframe,
} from '../api'
import { ChartArea, DEFAULT_INDICATORS, TimeframeSelect, type IndicatorConfig } from '../chart/ChartArea'
import type { PriceLevel, TradeMarker } from '../chart/Chart'
import { durationLabel, formatDateTime, formatMoney, formatPrice, parseDecimal, signClass } from '../format'
import { Empty, ErrorBox, Field, Loading, Notice, Panel, Stat, Tabs, useApp, useAsync, useInstrument, usePersistentState, useResizable } from '../ui'
import { MetricsGrid, SimpleChart } from './Backtesting'
import { NewsFilterFields } from './NewsFilterFields'
import { PositionSizer } from './PositionSizer'
import { defaults, ParamInput } from './Strategies'

/**
 * Live paper trading: simulated accounts that trade on live minutes (or on the simulated feed,
 * labelled as such). The server owns every balance, fill and result; this page renders them.
 */
export function Paper() {
  const [id, setId] = usePersistentState<string | null>('paper.account', null)
  if (id) return <PaperAccountView id={id} onExit={() => setId(null)} />
  return <PaperHome onOpen={setId} />
}

function FeedBadge({ feed }: { feed: 'simulated' | 'live' }) {
  return feed === 'simulated'
    ? <span className="px-1.5 border border-warn/50 text-warn rounded-[3px] text-[11px] font-medium">SIMULATED FEED</span>
    : <span className="px-1.5 border border-line rounded-[3px] text-[11px] font-medium">LIVE FEED</span>
}

function useLiveStatus(intervalMs = 2000): LiveStatus | null {
  const [s, setS] = useState<LiveStatus | null>(null)
  useEffect(() => {
    let alive = true
    const tick = () => liveApi.status().then(x => { if (alive) setS(x) }, () => undefined)
    tick()
    const t = setInterval(tick, intervalMs)
    return () => { alive = false; clearInterval(t) }
  }, [intervalMs])
  return s
}

// ------------------------------------------------------------------------------------ home

function PaperHome({ onOpen }: { onOpen: (id: string) => void }) {
  const { settings } = useApp()
  const list = useAsync(() => paperApi.list(), [])
  const status = useLiveStatus()
  const reload = list.reload
  useEffect(() => { const t = setInterval(reload, 3000); return () => clearInterval(t) }, [reload])
  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1250px] mx-auto grid grid-cols-[1fr_400px] gap-3 items-start">
        <Panel title="Paper accounts">
          {list.error && <div className="p-2"><ErrorBox message={list.error} onRetry={list.reload} /></div>}
          {!list.data ? <div className="h-24"><Loading /></div> : list.data.length === 0 ? (
            <Empty title="No paper accounts yet">Create one on the right. It trades simulated money on live minutes from the moment it is created.</Empty>
          ) : (
            <table className="data-table">
              <thead><tr><th>Name</th><th>Instrument</th><th>Feed</th><th>Strategy</th><th>Status</th><th>Started</th><th className="text-right">Equity</th><th className="text-right">Net closed</th><th className="text-right">Trades</th><th className="text-right">Open</th></tr></thead>
              <tbody>
                {list.data.map(a => (
                  <tr key={a.meta.id} className="cursor-pointer" onClick={() => onOpen(a.meta.id)}>
                    <td className="font-medium">{a.meta.name}</td>
                    <td>{a.meta.symbol}</td>
                    <td><FeedBadge feed={a.meta.feed} /></td>
                    <td>{a.strategyName ?? <span className="text-muted">manual</span>}</td>
                    <td>{a.status.toLowerCase()}</td>
                    <td className="num">{formatDateTime(a.meta.startedAt, settings.timeZone)}</td>
                    <td className="num text-right">{formatMoney(a.equity)}</td>
                    <td className={`num text-right ${signClass(a.netProfit)}`}>{formatMoney(a.netProfit)}</td>
                    <td className="num text-right">{a.trades}</td>
                    <td className="num text-right">{a.openPositions}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </Panel>
        <Panel title="New paper account"><CreateForm status={status} onCreated={id => { list.reload(); onOpen(id) }} /></Panel>
      </div>
    </div>
  )
}

function CreateForm({ status, onCreated }: { status: LiveStatus | null; onCreated: (id: string) => void }) {
  const { instruments } = useApp()
  const defs = useAsync(() => strategyApi.strategies(), [])
  const configs = useAsync(() => strategyApi.configs(), [])
  const [name, setName] = useState('')
  const [symbol, setSymbol] = usePersistentState('paper.symbol', 'EURUSD')
  const [source, setSource] = usePersistentState('paper.source', 'manual')
  const [params, setParams] = useState<Record<string, number>>({})
  const [risk, setRisk] = usePersistentState('paper.risk', '0.5')
  const [balance, setBalance] = usePersistentState('paper.balance', '10000')
  const [leverage, setLeverage] = usePersistentState('paper.leverage', '30')
  const [commission, setCommission] = usePersistentState('paper.commission', '3.50')
  const [spread, setSpread] = usePersistentState('paper.spread', '')
  const [slippage, setSlippage] = usePersistentState('paper.slippage', '0')
  const [policy, setPolicy] = usePersistentState<'STOP_LOSS_FIRST' | 'TAKE_PROFIT_FIRST'>('paper.policy', 'STOP_LOSS_FIRST')
  const [maxPositions, setMaxPositions] = usePersistentState('paper.maxPositions', '3')
  const [maxRisk, setMaxRisk] = usePersistentState('paper.maxRisk', '2')
  const [maxDaily, setMaxDaily] = usePersistentState('paper.maxDaily', '5')
  const [lookback, setLookback] = usePersistentState('paper.lookback', 20)
  const [news, setNews] = usePersistentState<NewsFilterConfig>('paper.news', DEFAULT_NEWS_FILTER)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const [kind, sid] = source.split(':')
  const config = kind === 'cfg' ? configs.data?.find(c => c.id === sid) : undefined
  const visual = config?.strategyId === RULE_BUILDER_ID
  const def = kind === 'manual' ? undefined : defs.data?.find(d => d.id === (config?.strategyId ?? sid))
  useEffect(() => { setParams(!def || visual ? {} : config ? { ...defaults(def), ...config.params } : defaults(def)) }, [def, config, visual])

  const connected = status?.state === 'CONNECTED'
  const create = async () => {
    setError(null); setBusy(true)
    try {
      const strategy = kind === 'manual' ? null : visual
        ? { name: config!.name, strategyId: RULE_BUILDER_ID, params: {}, rules: config!.spec }
        : def ? { name: config?.name ?? def.name, strategyId: def.id, params } : null
      if (kind !== 'manual' && !strategy) throw new Error('Choose a strategy')
      const s = await paperApi.create({
        name, symbol, riskPercent: parseDecimal(risk) ?? '0.5', strategy, lookbackDays: lookback, newsFilter: { ...DEFAULT_NEWS_FILTER, ...news },
        execution: {
          initialBalance: parseDecimal(balance) ?? '10000', leverage: parseDecimal(leverage) ?? '30', commissionPerLotPerSide: parseDecimal(commission) ?? '0',
          fallbackSpread: parseDecimal(spread) ?? (symbol === 'XAUUSD' ? '0.300' : '0.00010'), slippage: parseDecimal(slippage) ?? '0', ambiguityPolicy: policy,
        },
        limits: { maxOpenPositions: Number(maxPositions) || null, maxRiskPerTradePercent: parseDecimal(maxRisk), maxDailyLossPercent: parseDecimal(maxDaily) },
      })
      onCreated(s.meta.id)
    } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }

  return (
    <div className="p-2.5 flex flex-col gap-2">
      {!status ? <div className="h-8"><Loading /></div> : !connected ? (
        <Notice kind="warn">No feed is connected. Connect cTrader or start the simulated feed on the <a className="underline" href="#/live">Live page</a> first: a paper account trades on live minutes from the moment it is created.</Notice>
      ) : status.simulated ? (
        <Notice kind="warn">The SIMULATED feed is connected: this account will trade on a replay of stored history, not on live prices, and is labelled so everywhere.</Notice>
      ) : <div className="label">Feed: {status.providerName} (live prices)</div>}
      <div className="grid grid-cols-2 gap-2">
        <Field label="Name"><input className="field" value={name} onChange={e => setName(e.target.value)} placeholder="optional" aria-label="Account name" /></Field>
        <Field label="Instrument">
          <select className="field" value={symbol} onChange={e => setSymbol(e.target.value)} aria-label="Paper instrument">{instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}</select>
        </Field>
      </div>
      <Field label="Trading">
        <select className="field" value={source} onChange={e => setSource(e.target.value)} aria-label="Paper strategy">
          <option value="manual">Manual orders only</option>
          <optgroup label="Strategy trades automatically">{(defs.data ?? []).map(d => <option key={d.id} value={`def:${d.id}`}>{d.name}</option>)}</optgroup>
          {(configs.data ?? []).length > 0 && <optgroup label="Saved configurations">{configs.data!.map(c => <option key={c.id} value={`cfg:${c.id}`}>{c.name}</option>)}</optgroup>}
        </select>
      </Field>
      {def && !visual && (
        <details className="border border-line rounded-[3px] px-2 py-1">
          <summary className="cursor-pointer label py-0.5">Strategy parameters ({def.parameters.length})</summary>
          <div className="grid grid-cols-2 gap-2 py-2">
            {def.parameters.map(p => <Field key={p.key} label={p.label}><ParamInput spec={p} value={params[p.key] ?? p.default} onChange={v => setParams({ ...params, [p.key]: v })} /></Field>)}
          </div>
        </details>
      )}
      {kind !== 'manual' && <div className="grid grid-cols-2 gap-2">
        <Field label="Risk per strategy trade %"><input className="field num" value={risk} onChange={e => setRisk(e.target.value)} aria-label="Risk per strategy trade" /></Field>
        <Field label="History per evaluation (days)"><input className="field num" type="number" min={2} max={120} value={lookback} onChange={e => setLookback(Number(e.target.value))} /></Field>
      </div>}
      <details className="border border-line rounded-[3px] px-2 py-1">
        <summary className="cursor-pointer label py-0.5">Account, costs and risk limits</summary>
        <div className="grid grid-cols-2 gap-2 py-2">
          <Field label="Initial balance"><input className="field num" value={balance} onChange={e => setBalance(e.target.value)} aria-label="Initial balance" /></Field>
          <Field label="Leverage (1:x)"><input className="field num" value={leverage} onChange={e => setLeverage(e.target.value)} /></Field>
          <Field label="Commission / lot / side"><input className="field num" value={commission} onChange={e => setCommission(e.target.value)} /></Field>
          <Field label="Spread if a bar has no ask"><input className="field num" value={spread} placeholder={symbol === 'XAUUSD' ? '0.300' : '0.00010'} onChange={e => setSpread(e.target.value)} /></Field>
          <Field label="Slippage (price units)"><input className="field num" value={slippage} onChange={e => setSlippage(e.target.value)} /></Field>
          <Field label="Max open positions"><input className="field num" value={maxPositions} onChange={e => setMaxPositions(e.target.value)} /></Field>
          <Field label="Max risk per trade %"><input className="field num" value={maxRisk} onChange={e => setMaxRisk(e.target.value)} placeholder="no limit" /></Field>
          <Field label="Daily loss limit %"><input className="field num" value={maxDaily} onChange={e => setMaxDaily(e.target.value)} placeholder="no limit" /></Field>
          <div className="col-span-2"><Field label="Stop and target inside one M1 bar">
            <select className="field" value={policy} onChange={e => setPolicy(e.target.value as typeof policy)}>
              <option value="STOP_LOSS_FIRST">Assume stop loss first (conservative)</option><option value="TAKE_PROFIT_FIRST">Assume take profit first (optimistic)</option>
            </select>
          </Field></div>
        </div>
      </details>
      {kind !== 'manual' && <details className="border border-line rounded-[3px] px-2 py-1">
        <summary className="cursor-pointer label py-0.5">News filter{news.enabled ? `: ${news.minutesBefore} min before / ${news.minutesAfter} min after` : ': off'}</summary>
        <NewsFilterFields value={news} onChange={setNews} idPrefix="Paper" />
      </details>}
      {error && <ErrorBox message={error} />}
      <button className="btn btn-primary justify-center" disabled={!connected || busy} onClick={create}><Play size={13} />Start paper account</button>
      <div className="label leading-snug">
        Executes with the same simulated broker as backtests: fills at the next M1 open (buy at ask, sell at bid) plus slippage, stops gapped through fill at the open.
        Every order you give takes effect at the next minute boundary.
      </div>
    </div>
  )
}

// ------------------------------------------------------------------------------------ account

function PaperAccountView({ id, onExit }: { id: string; onExit: () => void }) {
  const { notify } = useApp()
  const [state, setState] = useState<PaperState | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [tf, setTf] = usePersistentState<Timeframe>('paper.tf', 'M5')
  const [indicators, setIndicators] = usePersistentState<IndicatorConfig[]>('paper.indicators', DEFAULT_INDICATORS)
  const [chart, setChart] = useState<ChartData | null>(null)
  const bottom = useResizable('paper.bottom', 240, 110, 520, 'y', true)
  const right = useResizable('paper.right', 330, 260, 560, 'x', true)
  const busy = useRef(false)

  useEffect(() => {
    let alive = true
    const tick = () => paperApi.state(id).then(s => { if (alive) { setState(s); setError(null) } }, e => { if (alive) setError((e as Error).message) })
    tick()
    const t = setInterval(tick, 1000)
    return () => { alive = false; clearInterval(t) }
  }, [id])

  const run = useCallback(async (f: () => Promise<PaperState>, ok: string) => {
    if (busy.current) return
    busy.current = true
    try { setState(await f()); notify(ok) } catch (e) { notify((e as Error).message, 'error') } finally { busy.current = false }
  }, [notify])

  const symbol = state?.meta.symbol
  const chartTo = state ? (state.lastBarTime ?? state.firstBarTime - 60_000) + 60_000 : null
  const view = useMemo(() => ({ timeframe: tf, limit: 600, indicators: indicators.map(i => ({ id: i.id, params: i.params, key: i.key })) }), [tf, indicators])
  // The chart shows only minutes this account has already processed: never a bar it has not seen.
  useEffect(() => {
    if (!symbol || chartTo === null) return
    api.chart(symbol, view, chartTo).then(setChart, e => setError((e as Error).message))
  }, [symbol, view, chartTo])

  const inst = useInstrument(symbol ?? '')
  const precision = inst?.pricePrecision ?? 5

  const levels = useMemo<PriceLevel[]>(() => {
    if (!state) return []
    const out: PriceLevel[] = []
    for (const { position: p, unrealizedPnl } of state.positions) {
      out.push({ price: Number(p.entryPrice), color: 'accent', title: `#${p.id} ${p.side} ${p.lots} ${formatMoney(unrealizedPnl)}` })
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

  if (error && !state) return <div className="p-3 flex flex-col gap-2"><ErrorBox message={error} /><button className="btn self-start" onClick={onExit}><ArrowLeft size={13} />Back to paper accounts</button></div>
  if (!state) return <Loading label="Loading paper account" />

  const active = state.status === 'ACTIVE' && !state.queued.some(q => q.command.kind === 'stop')
  return (
    <div className="flex h-full min-h-0">
      <div className="flex-1 min-w-0 flex flex-col">
        <div className="flex-1 min-h-0 bg-panel border-b border-line">
          {chart && chart.bars.length > 0 ? (
            <ChartArea symbol={state.meta.symbol} timeframe={tf} bars={chart.bars} indicators={chart.indicators} indicatorConfigs={indicators}
              onIndicatorConfigsChange={setIndicators} levels={levels} markers={markers} followLatest resetKey={`paper:${id}:${tf}`}
              toolbarLeft={<>
                <button className="btn btn-icon" title="Back to paper accounts" aria-label="Back to paper accounts" onClick={onExit}><ArrowLeft size={14} /></button>
                <span className="font-medium max-w-[240px] truncate" title={state.meta.name}>{state.meta.name}</span>
                <TimeframeSelect value={tf} onChange={setTf} />
              </>}
              toolbarRight={<FeedBadge feed={state.meta.feed} />} />
          ) : <div className="h-full flex flex-col">
            <div className="flex items-center gap-2 p-1.5 border-b border-line">
              <button className="btn btn-icon" aria-label="Back to paper accounts" onClick={onExit}><ArrowLeft size={14} /></button>
              <span className="font-medium">{state.meta.name}</span><FeedBadge feed={state.meta.feed} />
            </div>
            <Empty title="Waiting for the first completed minute">The chart shows only minutes this account has processed.</Empty>
          </div>}
        </div>
        {bottom.handle}
        <div style={{ height: bottom.size }} className="shrink-0 bg-panel flex flex-col min-h-0">
          <PaperTabs state={state} precision={precision} run={run} />
        </div>
      </div>
      {right.handle}
      <aside style={{ width: right.size }} className="shrink-0 flex flex-col gap-1.5 p-1.5 overflow-y-auto border-l border-l-line">
        <StatusPanel state={state} onExit={onExit} run={run} active={active} />
        {state.warnings.map((w, i) => <Notice key={i} kind="warn">{w}</Notice>)}
        <AccountPanel state={state} precision={precision} />
        {active && <PaperOrderTicket state={state} precision={precision} run={run} />}
        {state.config.strategy && <StrategyPanel state={state} />}
      </aside>
    </div>
  )
}

type Run = (f: () => Promise<PaperState>, ok: string) => void

function StatusPanel({ state, onExit, run, active }: { state: PaperState; onExit: () => void; run: Run; active: boolean }) {
  const { settings, notify } = useApp()
  const s = state
  const statusText = s.status === 'STOPPED' ? 'Stopped' : s.status === 'STOPPING' || !active ? 'Stopping at the next minute' : s.feedConnected ? 'Running' : 'Paused'
  return (
    <Panel title="Paper account" className="shrink-0">
      <div className="p-2.5 flex flex-col gap-1.5">
        <div className="flex items-center gap-2">
          <span className={`w-2 h-2 rounded-full ${s.status === 'STOPPED' ? 'bg-muted' : s.feedConnected ? 'bg-up' : 'bg-warn'}`} aria-hidden />
          <span className="font-medium" data-testid="paper-status">{statusText}</span>
          <span className="flex-1" />
          <FeedBadge feed={s.meta.feed} />
        </div>
        {s.feedNote && s.status !== 'STOPPED' && <div className="warn leading-snug">{s.feedNote}</div>}
        <div>
          <Stat label="Instrument" value={s.meta.symbol} />
          <Stat label="Started" value={formatDateTime(s.meta.startedAt, settings.timeZone, true)} />
          <Stat label="Last minute processed" value={s.lastBarTime !== null ? formatDateTime(s.lastBarTime, settings.timeZone) : 'none yet'} />
          <Stat label="Feed clock" value={formatDateTime(s.feedTime, settings.timeZone, true)} />
          <Stat label="Minutes processed" value={`${s.barsProcessed}${s.recoveredBars ? ` (${s.recoveredBars} from stored history)` : ''}`} />
          <Stat label="Trading" value={s.config.strategy ? `${s.config.strategy.name} (risk ${s.config.riskPercent}%)` : 'manual orders'} />
        </div>
        <div className="flex gap-1">
          {active && <button className="btn" onClick={() => { if (window.confirm('Stop this paper account? Pending orders are cancelled and open positions close at the next minute open.')) run(() => paperApi.stop(s.meta.id), 'Stop requested: positions close at the next minute open') }}><Square size={12} />Stop</button>}
          <button className="btn" onClick={async () => {
            if (!window.confirm('Delete this paper account and its journal entries?')) return
            try { await paperApi.remove(s.meta.id); onExit() } catch (e) { notify((e as Error).message, 'error') }
          }}><Trash2 size={12} />Delete</button>
        </div>
      </div>
    </Panel>
  )
}

function AccountPanel({ state, precision }: { state: PaperState; precision: number }) {
  const a = state.account
  return (
    <Panel title={state.simulated ? 'Account (paper, simulated feed)' : 'Account (paper)'} className="shrink-0">
      <div className="px-2.5 py-1.5">
        <Stat label="Balance" value={formatMoney(a.balance)} />
        <Stat label="Equity" value={<span data-testid="paper-equity">{formatMoney(a.equity)}</span>} title="Marked at the close of the last processed minute" />
        <Stat label="Unrealized P&L" value={formatMoney(a.unrealizedPnl)} className={signClass(a.unrealizedPnl)} />
        <Stat label="Realized P&L" value={formatMoney(a.realizedPnl)} className={signClass(a.realizedPnl)} />
        <Stat label="Used margin" value={formatMoney(a.usedMargin)} />
        <Stat label="Free margin" value={formatMoney(a.freeMargin)} />
        <Stat label="Margin level" value={a.marginLevel ? `${(Number(a.marginLevel) * 100).toFixed(0)}%` : '-'} />
        <Stat label="Buying power" value={formatMoney(a.buyingPower)} />
        {state.quote && <Stat label="Live bid / ask" value={`${formatPrice(state.quote.bid, precision)} / ${formatPrice(state.quote.ask, precision)}`} />}
      </div>
      <div className="label px-2.5 pb-2 leading-snug">Equity is marked at the close of the last completed minute; stops and targets are checked on each completed minute.</div>
    </Panel>
  )
}

function PaperOrderTicket({ state, precision, run }: { state: PaperState; precision: number; run: Run }) {
  const [type, setType] = useState<OrderType>('MARKET')
  const [lots, setLots] = useState('0.10')
  const [price, setPrice] = useState('')
  const [sl, setSl] = useState('')
  const [tp, setTp] = useState('')
  const [showSizer, setShowSizer] = useState(false)
  const inst = useInstrument(state.meta.symbol)
  const q = state.quote
  const submit = (side: Side) => {
    const l = parseDecimal(lots)
    if (!l) return
    run(() => paperApi.submit(state.meta.id, { side, type, lots: l, price: type === 'MARKET' ? null : parseDecimal(price), stopLoss: parseDecimal(sl), takeProfit: parseDecimal(tp) }),
      `${side} order queued: it takes effect at the next minute boundary`)
  }
  return (
    <Panel title="Order ticket (paper)" className="shrink-0">
      <div className="p-2.5 flex flex-col gap-2">
        <div className="grid grid-cols-3 gap-1">
          {(['MARKET', 'LIMIT', 'STOP'] as OrderType[]).map(t => <button key={t} className={`btn justify-center ${type === t ? 'active' : ''}`} onClick={() => setType(t)}>{t.toLowerCase()}</button>)}
        </div>
        <div className="grid grid-cols-2 gap-2">
          <Field label={`Lots (min ${inst?.minQuantity}, step ${inst?.quantityStep})`}><input className="field num" value={lots} onChange={e => setLots(e.target.value)} aria-label="Paper lots" /></Field>
          {type !== 'MARKET' ? <Field label="Trigger price"><input className="field num" value={price} onChange={e => setPrice(e.target.value)} aria-label="Paper trigger price" /></Field> : <div />}
          <Field label="Stop loss"><input className="field num" value={sl} onChange={e => setSl(e.target.value)} aria-label="Paper stop loss" /></Field>
          <Field label="Take profit"><input className="field num" value={tp} onChange={e => setTp(e.target.value)} aria-label="Paper take profit" /></Field>
        </div>
        <div className="grid grid-cols-2 gap-1">
          <button className="btn btn-sell justify-center flex-col h-auto! py-1" disabled={!state.feedConnected} onClick={() => submit('SELL')}>
            <span>Sell</span><span className="num text-[11px] opacity-90">{q ? formatPrice(q.bid, precision) : '-'}</span>
          </button>
          <button className="btn btn-buy justify-center flex-col h-auto! py-1" disabled={!state.feedConnected} onClick={() => submit('BUY')}>
            <span>Buy</span><span className="num text-[11px] opacity-90">{q ? formatPrice(q.ask, precision) : '-'}</span>
          </button>
        </div>
        <div className="label leading-snug">Orders take effect at the next minute boundary. A market order fills at the open of the first minute that starts after you placed it (buy at ask, sell at bid), never at the price shown here.</div>
        <button className="btn justify-center" onClick={() => setShowSizer(!showSizer)}>{showSizer ? 'Hide' : 'Show'} risk calculator</button>
        {showSizer && (
          <div className="border border-line rounded-[3px] -mx-1">
            <PositionSizer compact symbol={state.meta.symbol} equity={state.account.equity} defaultEntry={q ? q.ask : undefined}
              onApply={r => { setLots(r.lots); setSl(r.stopLoss); setTp(r.takeProfit ?? '') }} />
          </div>
        )}
      </div>
    </Panel>
  )
}

function StrategyPanel({ state }: { state: PaperState }) {
  const { settings } = useApp()
  const w = state.watch
  return (
    <Panel title={`Strategy: ${state.config.strategy!.name}`} className="shrink-0" collapsible>
      <div className="p-2.5 flex flex-col gap-1.5">
        {!w ? <div className="text-muted">Not evaluated yet: the strategy runs when its entry-timeframe candle closes.</div> : <>
          <div className="flex items-center gap-2"><span className="font-medium">{w.state || '-'}</span><span className="text-muted num">{formatDateTime(w.evaluatedAt, settings.timeZone)}</span></div>
          <div className="text-[11.5px] leading-snug flex flex-col gap-0.5">
            {w.conditions.map((c, i) => (
              <div key={i}><span className={c.status === 'SATISFIED' ? 'up' : c.status === 'PENDING' ? 'warn' : 'down'}>{c.status === 'SATISFIED' ? 'Yes' : c.status === 'PENDING' ? 'Waiting' : 'No'}</span> {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}</div>
            ))}
          </div>
        </>}
        <div className="label leading-snug">Same engine as backtests: decisions on closed candles only, entries sized at {state.config.riskPercent}% of equity and filled at the next M1 open.</div>
      </div>
    </Panel>
  )
}

function describeCommand(c: PaperCommand): string {
  switch (c.kind) {
    case 'submit': {
      const r = c.request
      return `${r.side} ${r.type.toLowerCase()} ${r.lots} lots${r.price ? ` @ ${r.price}` : ''}${r.stopLoss ? `, SL ${r.stopLoss}` : ''}${r.takeProfit ? `, TP ${r.takeProfit}` : ''}`
    }
    case 'cancel': return `Cancel order #${c.orderId}`
    case 'modify': return `Position #${c.positionId}: SL ${c.stopLoss ?? 'none'}, TP ${c.takeProfit ?? 'none'}`
    case 'close': return `Close ${c.lots ? `${c.lots} lots of ` : ''}position #${c.positionId}`
    case 'strategy': return `Strategy ${c.decision.kind}${c.decision.side ? ` ${c.decision.side}` : ''}`
    case 'note': return c.text
    case 'stop': return `Stop account: ${c.reason}`
  }
}

function PaperTabs({ state, precision, run }: { state: PaperState; precision: number; run: Run }) {
  const { settings } = useApp()
  const [tab, setTab] = usePersistentState<'positions' | 'orders' | 'history' | 'performance' | 'log'>('paper.tab', 'positions')
  const [edit, setEdit] = useState<{ pid: number; sl: string; tp: string; lots: string } | null>(null)
  const id = state.meta.id
  const canAct = state.feedConnected && state.status === 'ACTIVE'
  return (
    <>
      <Tabs value={tab} onChange={setTab} tabs={[
        { id: 'positions', label: `Positions (${state.positions.length})` },
        { id: 'orders', label: `Orders (${state.orders.length + state.queued.length})` },
        { id: 'history', label: `History (${state.trades.length})` },
        { id: 'performance', label: 'Performance' },
        { id: 'log', label: 'Log' },
      ]} />
      <div className="flex-1 min-h-0 overflow-auto">
        {tab === 'positions' && (state.positions.length === 0 ? <Empty title="No open positions" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>Side</th><th>Lots</th><th>Entry</th><th>Opened</th><th>SL</th><th>TP</th><th>Source</th><th>Swap</th><th className="text-right">Unrealized</th><th></th></tr></thead>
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
                  <td className="text-muted">{p.source === 'paper-manual' ? 'manual' : 'strategy'}</td>
                  <td className="num">{formatMoney(p.swap)}</td>
                  <td className={`num text-right ${signClass(unrealizedPnl)}`}>{formatMoney(unrealizedPnl)}</td>
                  <td className="text-right">
                    {edit?.pid === p.id ? <div className="flex gap-1 justify-end">
                      <input className="field num w-16" value={edit.lots} onChange={e => setEdit({ ...edit, lots: e.target.value })} aria-label="Lots to close" title="Lots to close" />
                      <button className="btn" onClick={() => { run(() => paperApi.close(id, p.id, parseDecimal(edit.lots)), 'Partial close queued for the next minute'); setEdit(null) }}>Close lots</button>
                      <button className="btn btn-primary" onClick={() => { run(() => paperApi.modify(id, p.id, parseDecimal(edit.sl), parseDecimal(edit.tp)), 'Change queued for the next minute'); setEdit(null) }}>Save</button>
                      <button className="btn btn-icon" aria-label="Cancel edit" onClick={() => setEdit(null)}><X size={12} /></button>
                    </div> : <div className="flex gap-1 justify-end">
                      <button className="btn" disabled={!canAct} onClick={() => setEdit({ pid: p.id, sl: p.stopLoss ?? '', tp: p.takeProfit ?? '', lots: p.lots })}>Modify</button>
                      <button className="btn" disabled={!canAct} onClick={() => run(() => paperApi.close(id, p.id), 'Close queued: it fills at the next minute open')}>Close</button>
                    </div>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ))}
        {tab === 'orders' && (state.orders.length + state.queued.length === 0 ? <Empty title="No pending or queued orders" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>State</th><th>Order or command</th><th>Given</th><th>Takes effect</th><th></th></tr></thead>
            <tbody>
              {state.queued.map(q => (
                <tr key={`q${q.seq}`}>
                  <td className="num text-muted">c{q.seq}</td><td className="warn">queued</td><td>{describeCommand(q.command)}</td>
                  <td className="num">{formatDateTime(q.requestedAt, settings.timeZone, true)}</td><td className="num">{formatDateTime(q.at, settings.timeZone)}</td><td />
                </tr>
              ))}
              {state.orders.map(o => (
                <tr key={o.id}>
                  <td className="num">{o.id}</td><td>{o.request.type === 'MARKET' ? 'fills at next open' : 'pending'}</td>
                  <td><span className={o.request.side === 'BUY' ? 'up' : 'down'}>{o.request.side}</span> {o.request.type.toLowerCase()} {o.request.lots} lots{o.request.price ? ` @ ${o.request.price}` : ''}{o.request.stopLoss ? `, SL ${o.request.stopLoss}` : ''}{o.request.takeProfit ? `, TP ${o.request.takeProfit}` : ''}</td>
                  <td className="num">{formatDateTime(o.createdAt, settings.timeZone)}</td><td />
                  <td className="text-right">{o.request.type !== 'MARKET' && <button className="btn" disabled={!canAct} onClick={() => run(() => paperApi.cancel(id, o.id), 'Cancel queued for the next minute')}>Cancel</button>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ))}
        {tab === 'history' && (state.trades.length === 0 ? <Empty title="No closed paper trades yet" /> : (
          <table className="data-table">
            <thead><tr><th>#</th><th>Side</th><th>Lots</th><th>Entry</th><th>Exit</th><th>Opened</th><th>Held</th><th>Reason</th><th>Source</th><th className="text-right">Gross</th><th className="text-right">Commission</th><th className="text-right">Swap</th><th className="text-right">Net</th><th className="text-right">R</th></tr></thead>
            <tbody>
              {[...state.trades].reverse().map(t => (
                <tr key={t.id}>
                  <td className="num">{t.id}</td>
                  <td className={t.side === 'BUY' ? 'up' : 'down'}>{t.side}</td>
                  <td className="num">{t.lots}</td>
                  <td className="num">{formatPrice(t.entryPrice, precision)}</td>
                  <td className="num">{formatPrice(t.exitPrice, precision)}</td>
                  <td className="num">{formatDateTime(t.entryTime, settings.timeZone)}</td>
                  <td className="num">{durationLabel(t.exitTime - t.entryTime)}</td>
                  <td title={t.exitNote}>{t.exitReason.replace('_', ' ').toLowerCase()}{t.ambiguous && <span className="warn"> ambiguous</span>}{t.gapped && <span className="warn"> gap</span>}</td>
                  <td className="text-muted">{t.source === 'paper-manual' ? 'manual' : 'strategy'}</td>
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
        {tab === 'performance' && <PerformanceTab id={id} trades={state.trades.length} simulated={state.simulated} />}
        {tab === 'log' && (
          <table className="data-table">
            <thead><tr><th>Minute</th><th>What</th><th>Message</th></tr></thead>
            <tbody>
              {[
                ...state.results.map(r => ({ time: r.appliedAt, what: `command c${r.seq}`, msg: r.message, bad: !r.ok })),
                ...state.events.filter(e => e.type !== 'ORDER_ACCEPTED' && e.type !== 'ORDER_REJECTED').map(e => ({ time: e.time, what: e.type.toLowerCase().replace(/_/g, ' '), msg: e.message, bad: e.type === 'STOP_OUT' })),
                ...state.gaps.map(g => ({ time: g.from, what: 'missing data', msg: `${g.marketMinutes} market minute(s) not received before ${formatDateTime(g.to, settings.timeZone)}`, bad: true })),
              ].sort((a, b) => b.time - a.time).slice(0, 300).map((r, i) => (
                <tr key={i}><td className="num w-[140px]">{formatDateTime(r.time, settings.timeZone)}</td><td className="text-muted w-[130px]">{r.what}</td><td className={`whitespace-normal ${r.bad ? 'warn' : ''}`}>{r.msg}</td></tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </>
  )
}

function PerformanceTab({ id, trades, simulated }: { id: string; trades: number; simulated: boolean }) {
  const [perf, setPerf] = useState<PaperPerformance | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    let alive = true
    const load = () => paperApi.performance(id).then(p => { if (alive) setPerf(p) }, e => { if (alive) setError((e as Error).message) })
    load()
    const t = setInterval(load, 10_000)
    return () => { alive = false; clearInterval(t) }
  }, [id, trades])
  const series = useMemo(() => perf ? [
    { name: 'Equity', color: '--accent', data: perf.equity.map(p => ({ time: p.time, value: Number(p.equity) })) },
    { name: 'Balance', color: '--muted', data: perf.equity.map(p => ({ time: p.time, value: Number(p.balance) })) },
  ] : [], [perf])
  if (error) return <div className="p-2"><ErrorBox message={error} /></div>
  if (!perf) return <Loading />
  return (
    <div className="p-2.5 flex flex-col gap-2">
      {simulated && <Notice kind="warn">Results from the SIMULATED feed (a replay of stored history). They are not live trading results.</Notice>}
      {perf.metrics.trades < 30 && <Notice kind="warn">Only {perf.metrics.trades} closed trade(s). Paper results over a short period say little about a strategy; compare with its backtest and out-of-sample results.</Notice>}
      <MetricsGrid mt={perf.metrics} />
      {perf.equity.length > 1 ? <SimpleChart series={series} height={200} /> : <div className="text-muted">The equity curve appears after a few minutes of trading.</div>}
    </div>
  )
}
