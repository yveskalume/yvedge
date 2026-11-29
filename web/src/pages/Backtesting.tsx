import { useEffect, useMemo, useRef, useState } from 'react'
import { Play, Trash2, X } from 'lucide-react'
import { createChart, LineSeries, AreaSeries, type UTCTimestamp } from 'lightweight-charts'
import {
  api, strategyApi, type BacktestDetail, type BacktestRequest, type BacktestRun, type Bucket, type ChartData, type Metric, type Metrics,
  type StrategyDef, type Trade, type ValidationMode, TF_MINUTES, type Timeframe, TIMEFRAMES, RULE_BUILDER_ID,
  DEFAULT_NEWS_FILTER, type NewsFilterConfig, type NewsFilterReport,
} from '../api'
import { NewsFilterFields } from './NewsFilterFields'
import { Chart, type PriceLevel, type TradeMarker } from '../chart/Chart'
import { durationLabel, formatDate, formatDateTime, formatMoney, formatPrice, parseDecimal, signClass, toChartTime, utcDateToMs } from '../format'
import { Empty, ErrorBox, Field, Loading, Modal, Notice, Panel, Stat, Tabs, useApp, useAsync, usePersistentState } from '../ui'
import { defaults, ParamInput } from './Strategies'

const m = (x: Metric, suffix = '') => x.value === null ? <span className="text-muted" title={x.note}>n/a</span> : <>{formatMoney(x.value)}{suffix}</>

export function Backtesting() {
  const runs = useAsync(() => strategyApi.backtests(), [])
  const defs = useAsync(() => strategyApi.strategies(), [])
  const [selected, setSelected] = usePersistentState<string | null>('bt.selected', null)
  const [compare, setCompare] = useState<string[]>([])
  const running = (runs.data ?? []).some(r => r.status === 'RUNNING')
  const reloadRuns = runs.reload

  useEffect(() => {
    if (!running) return
    const t = setInterval(reloadRuns, 1000)
    return () => clearInterval(t)
  }, [running, reloadRuns])

  if (defs.loading && !defs.data) return <Loading />
  if (defs.error) return <div className="p-3"><ErrorBox message={defs.error} onRetry={defs.reload} /></div>

  const selectedRun = runs.data?.find(r => r.id === selected)
  return (
    <div className="h-full flex min-h-0">
      <aside className="w-[340px] shrink-0 border-r border-line flex flex-col min-h-0 overflow-y-auto p-1.5 gap-1.5">
        <Panel title="New backtest" className="shrink-0"><BacktestForm defs={defs.data!} onStarted={r => { runs.reload(); setSelected(r.id) }} /></Panel>
        <Panel title="Runs" className="shrink-0" bodyClass="overflow-auto">
          {(runs.data ?? []).length === 0 ? <div className="h-24"><Empty title="No backtests yet" /></div> : (
            <table className="data-table">
              <tbody>
                {runs.data!.map(r => (
                  <tr key={r.id} className={`cursor-pointer ${r.id === selected ? 'selected' : ''}`} onClick={() => setSelected(r.id)}>
                    <td className="w-5" onClick={e => e.stopPropagation()}>
                      <input type="checkbox" aria-label={`Compare ${r.name}`} disabled={r.status !== 'COMPLETED'} checked={compare.includes(r.id)}
                        onChange={e => setCompare(c => e.target.checked ? [...c, r.id] : c.filter(x => x !== r.id))} />
                    </td>
                    <td className="whitespace-normal">
                      <div className="font-medium leading-tight">{r.name}</div>
                      <div className="label">{r.request.config.symbol} · {formatDate(r.request.config.from, 'UTC')} to {formatDate(r.request.config.to - 1, 'UTC')}</div>
                      {r.status === 'RUNNING' && <div className="h-1 bg-panel-2 rounded mt-1"><div className="h-full bg-accent rounded" style={{ width: `${Math.round(r.progress * 100)}%` }} /></div>}
                      {r.status !== 'RUNNING' && r.status !== 'COMPLETED' && <div className={r.status === 'FAILED' ? 'down' : 'warn'}>{r.status.toLowerCase()}{r.error ? `: ${r.error}` : ''}</div>}
                    </td>
                    <td className={`num text-right ${signClass(r.summary?.netProfit)}`}>{r.summary ? formatMoney(r.summary.netProfit) : ''}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </Panel>
      </aside>
      <div className="flex-1 min-w-0 flex flex-col min-h-0">
        {compare.length >= 2 ? (
          <Compare runs={(runs.data ?? []).filter(r => compare.includes(r.id))} onClose={() => setCompare([])} />
        ) : selectedRun ? (
          <RunDetail key={selectedRun.id + selectedRun.status} run={selectedRun} onDeleted={() => { setSelected(null); runs.reload() }} />
        ) : (
          <Empty title="Run or select a backtest">Results show performance metrics, equity and drawdown, analytics, every trade with its entry conditions, and the decision log. Tick two or more runs to compare them.</Empty>
        )}
      </div>
    </div>
  )
}

// ------------------------------------------------------------------------------------ form

function BacktestForm({ defs, onStarted }: { defs: StrategyDef[]; onStarted: (r: BacktestRun) => void }) {
  const { instruments } = useApp()
  const configs = useAsync(() => strategyApi.configs(), [])
  const [source, setSource] = usePersistentState('bt.source', `def:${defs[0]?.id}`)
  const [symbol, setSymbol] = usePersistentState('bt.symbol', 'EURUSD')
  const [from, setFrom] = usePersistentState('bt.from', '')
  const [to, setTo] = usePersistentState('bt.to', '')
  const [risk, setRisk] = usePersistentState('bt.risk', '0.5')
  const [balance, setBalance] = usePersistentState('bt.balance', '10000')
  const [leverage, setLeverage] = usePersistentState('bt.leverage', '30')
  const [commission, setCommission] = usePersistentState('bt.commission', '3.50')
  const [spread, setSpread] = usePersistentState('bt.spread', '')
  const [slippage, setSlippage] = usePersistentState('bt.slippage', '0')
  const [policy, setPolicy] = usePersistentState<'STOP_LOSS_FIRST' | 'TAKE_PROFIT_FIRST'>('bt.policy', 'STOP_LOSS_FIRST')
  const [maxPositions, setMaxPositions] = usePersistentState('bt.maxPositions', '1')
  const [validation, setValidation] = usePersistentState<ValidationMode>('bt.validation', 'IN_OUT_OF_SAMPLE')
  const [inSample, setInSample] = usePersistentState('bt.inSample', 70)
  const [folds, setFolds] = usePersistentState('bt.folds', 4)
  const [news, setNews] = usePersistentState<NewsFilterConfig>('bt.news', DEFAULT_NEWS_FILTER)
  const [name, setName] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [params, setParams] = useState<Record<string, number> | null>(null)

  const [kind, id] = source.split(':')
  const config = kind === 'cfg' ? configs.data?.find(c => c.id === id) : undefined
  const visual = config?.strategyId === RULE_BUILDER_ID
  const def = defs.find(d => d.id === (config?.strategyId ?? id)) ?? defs[0]
  useEffect(() => { setParams(visual ? {} : config ? { ...defaults(def), ...config.params } : defaults(def)) }, [def, config, visual])

  const run = async () => {
    setError(null)
    const f = utcDateToMs(from), t = utcDateToMs(to)
    if (Number.isNaN(f) || Number.isNaN(t)) { setError('Choose start and end dates'); return }
    const req: BacktestRequest = {
      name: name || `${config?.name ?? def.name} · ${symbol}`,
      config: {
        strategyId: visual ? RULE_BUILDER_ID : def.id, params: params ?? {}, rules: visual ? config?.spec : null,
        symbol, from: f, to: t + 86400000, riskPercent: parseDecimal(risk) ?? '0.5', warmupDays: 30,
        execution: {
          initialBalance: parseDecimal(balance) ?? '10000', leverage: parseDecimal(leverage) ?? '30', commissionPerLotPerSide: parseDecimal(commission) ?? '0',
          fallbackSpread: parseDecimal(spread) ?? (symbol === 'XAUUSD' ? '0.300' : '0.00010'), slippage: parseDecimal(slippage) ?? '0', ambiguityPolicy: policy,
        },
        limits: { maxOpenPositions: Number(maxPositions) || 1, maxRiskPerTradePercent: null, maxDailyLossPercent: null },
        newsFilter: { ...DEFAULT_NEWS_FILTER, ...news },
      },
      validation: { mode: visual && validation === 'SENSITIVITY' ? 'NONE' : validation, inSamplePercent: inSample, folds },
    }
    try { onStarted(await strategyApi.startBacktest(req)) } catch (e) { setError((e as Error).message) }
  }

  return (
    <div className="p-2.5 flex flex-col gap-2">
      <Field label="Strategy">
        <select className="field" value={source} onChange={e => setSource(e.target.value)} aria-label="Strategy">
          <optgroup label="Defaults">{defs.map(d => <option key={d.id} value={`def:${d.id}`}>{d.name}</option>)}</optgroup>
          {(configs.data ?? []).length > 0 && <optgroup label="Saved configurations">{configs.data!.map(c => <option key={c.id} value={`cfg:${c.id}`}>{c.name}</option>)}</optgroup>}
        </select>
      </Field>
      {params && !visual && (
        <details className="border border-line rounded-[3px] px-2 py-1">
          <summary className="cursor-pointer label py-0.5">Parameters ({def.parameters.length})</summary>
          <div className="grid grid-cols-2 gap-2 py-2">
            {def.parameters.map(p => <Field key={p.key} label={p.label}><ParamInput spec={p} value={params[p.key] ?? p.default} onChange={v => setParams({ ...params, [p.key]: v })} /></Field>)}
          </div>
        </details>
      )}
      <div className="grid grid-cols-2 gap-2">
        <Field label="Instrument">
          <select className="field" value={symbol} onChange={e => setSymbol(e.target.value)} aria-label="Backtest instrument">{instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}</select>
        </Field>
        <Field label="Risk per trade %"><input className="field num" value={risk} onChange={e => setRisk(e.target.value)} /></Field>
        <Field label="From (UTC)"><input className="field num" type="date" value={from} onChange={e => setFrom(e.target.value)} aria-label="Backtest from" /></Field>
        <Field label="To (UTC, inclusive)"><input className="field num" type="date" value={to} onChange={e => setTo(e.target.value)} aria-label="Backtest to" /></Field>
      </div>
      <details className="border border-line rounded-[3px] px-2 py-1">
        <summary className="cursor-pointer label py-0.5">Account, costs and execution</summary>
        <div className="grid grid-cols-2 gap-2 py-2">
          <Field label="Initial capital"><input className="field num" value={balance} onChange={e => setBalance(e.target.value)} /></Field>
          <Field label="Leverage (1:x)"><input className="field num" value={leverage} onChange={e => setLeverage(e.target.value)} /></Field>
          <Field label="Commission / lot / side"><input className="field num" value={commission} onChange={e => setCommission(e.target.value)} /></Field>
          <Field label="Spread if no ask data"><input className="field num" value={spread} placeholder={symbol === 'XAUUSD' ? '0.300' : '0.00010'} onChange={e => setSpread(e.target.value)} /></Field>
          <Field label="Slippage (price units)"><input className="field num" value={slippage} onChange={e => setSlippage(e.target.value)} /></Field>
          <Field label="Max open positions"><input className="field num" value={maxPositions} onChange={e => setMaxPositions(e.target.value)} /></Field>
          <div className="col-span-2"><Field label="Stop and target inside one M1 bar">
            <select className="field" value={policy} onChange={e => setPolicy(e.target.value as typeof policy)}>
              <option value="STOP_LOSS_FIRST">Assume stop loss first (conservative)</option><option value="TAKE_PROFIT_FIRST">Assume take profit first (optimistic)</option>
            </select>
          </Field></div>
        </div>
      </details>
      <details className="border border-line rounded-[3px] px-2 py-1">
        <summary className="cursor-pointer label py-0.5">News filter{news.enabled ? `: ${news.minutesBefore} min before / ${news.minutesAfter} min after` : ': off'}</summary>
        <NewsFilterFields value={news} onChange={setNews} idPrefix="Backtest" />
      </details>
      <div className="grid grid-cols-2 gap-2">
        <Field label="Validation">
          <select className="field" value={validation} onChange={e => setValidation(e.target.value as ValidationMode)}>
            <option value="NONE">None</option><option value="IN_OUT_OF_SAMPLE">In / out of sample</option><option value="WALK_FORWARD">Walk-forward windows</option>
            {!visual && <option value="SENSITIVITY">Parameter sensitivity</option>}
          </select>
        </Field>
        {validation === 'IN_OUT_OF_SAMPLE' && <Field label="In-sample %"><input className="field num" type="number" min={10} max={90} value={inSample} onChange={e => setInSample(Number(e.target.value))} /></Field>}
        {validation === 'WALK_FORWARD' && <Field label="Windows"><input className="field num" type="number" min={2} max={12} value={folds} onChange={e => setFolds(Number(e.target.value))} /></Field>}
      </div>
      {validation === 'SENSITIVITY' && <div className="label leading-snug">Re-runs the backtest with each numeric parameter changed by -20%, -10%, +10% and +20% (one at a time, up to 8 parameters). Takes several times longer.</div>}
      <Field label="Run name (optional)"><input className="field" value={name} onChange={e => setName(e.target.value)} /></Field>
      {error && <ErrorBox message={error} />}
      <button className="btn btn-primary justify-center" onClick={run}><Play size={13} />Run backtest</button>
    </div>
  )
}

// ------------------------------------------------------------------------------------ detail

type DetailTab = 'overview' | 'equity' | 'analytics' | 'trades' | 'validation' | 'log'

function RunDetail({ run, onDeleted }: { run: BacktestRun; onDeleted: () => void }) {
  const detail = useAsync<BacktestDetail | null>(() => run.status === 'COMPLETED' ? strategyApi.backtest(run.id) : Promise.resolve(null), [run.id, run.status])
  const [tab, setTab] = usePersistentState<DetailTab>('bt.tab', 'overview')
  const [inspect, setInspect] = useState<Trade | null>(null)
  const header = (
    <div className="flex items-center gap-2 px-3 h-10 border-b border-line shrink-0 bg-panel">
      <h1 className="font-medium flex-1 truncate">{run.name}</h1>
      {run.status === 'RUNNING' && <button className="btn" onClick={() => strategyApi.cancelBacktest(run.id)}><X size={12} />Cancel</button>}
      <button className="btn" onClick={async () => { if (window.confirm('Delete this backtest and its trades from the journal?')) { await strategyApi.deleteBacktest(run.id); onDeleted() } }}><Trash2 size={12} />Delete</button>
    </div>
  )
  if (run.status === 'RUNNING') return <>{header}<Loading label={`Running ${Math.round(run.progress * 100)}%`} /></>
  if (run.status !== 'COMPLETED') return <>{header}<div className="p-3"><ErrorBox message={run.error ?? `Backtest ${run.status.toLowerCase()}`} /></div></>
  if (detail.loading || !detail.data) return <>{header}<Loading /></>
  if (detail.error) return <>{header}<div className="p-3"><ErrorBox message={detail.error} /></div></>
  const r = detail.data.result!
  return (
    <>
      {header}
      <div className="bg-panel"><Tabs value={tab} onChange={setTab} tabs={[
        { id: 'overview', label: 'Overview' }, { id: 'equity', label: 'Equity and drawdown' }, { id: 'analytics', label: 'Analytics' },
        { id: 'trades', label: `Trades (${r.trades.length})` }, { id: 'validation', label: `Validation (${detail.data.segments.length})` }, { id: 'log', label: 'Decision log' },
      ]} /></div>
      <div className="flex-1 min-h-0 overflow-auto p-3">
        {tab === 'overview' && <Overview d={detail.data} />}
        {tab === 'equity' && <EquityCharts d={detail.data} />}
        {tab === 'analytics' && <AnalyticsView d={detail.data} />}
        {tab === 'trades' && <TradesTable d={detail.data} onInspect={setInspect} />}
        {tab === 'validation' && <Validation d={detail.data} />}
        {tab === 'log' && <DecisionLog d={detail.data} />}
      </div>
      {inspect && <TradeInspector d={detail.data} trade={inspect} onClose={() => setInspect(null)} />}
    </>
  )
}

export function MetricsGrid({ mt }: { mt: Metrics }) {
  return (
    <div className="grid grid-cols-3 gap-x-8">
      <div>
        <Stat label="Initial capital" value={formatMoney(mt.initialCapital)} />
        <Stat label="Final capital" value={formatMoney(mt.finalCapital)} />
        <Stat label="Net profit" value={formatMoney(mt.netProfit)} className={signClass(mt.netProfit)} />
        <Stat label="Total return" value={m(mt.totalReturnPercent, '%')} className={signClass(mt.totalReturnPercent.value)} />
        <Stat label="Gross profit (winners)" value={formatMoney(mt.grossProfit)} />
        <Stat label="Gross loss (losers)" value={formatMoney(mt.grossLoss)} />
        <Stat label="Commission" value={formatMoney(mt.totalCommission)} />
        <Stat label="Swap" value={formatMoney(mt.totalSwap)} />
        <Stat label="Spread paid (est., in P&L)" value={formatMoney(mt.estimatedSpreadCost)} title="Spread at entry x size; already included in trade prices" />
      </div>
      <div>
        <Stat label="Trades" value={mt.trades} />
        <Stat label="Win rate / loss rate" value={<>{m(mt.winRate, '%')} / {m(mt.lossRate, '%')}</>} />
        <Stat label="Profit factor" value={m(mt.profitFactor)} title={mt.profitFactor.note} />
        <Stat label="Average win" value={m(mt.averageWin)} />
        <Stat label="Average loss" value={m(mt.averageLoss)} />
        <Stat label="Avg planned reward:risk" value={m(mt.averagePlannedRewardRisk)} />
        <Stat label="Average R" value={m(mt.averageR)} />
        <Stat label="Expectancy / trade" value={m(mt.expectancy)} className={signClass(mt.expectancy.value)} />
        <Stat label="Max consecutive wins / losses" value={`${mt.maxConsecutiveWins} / ${mt.maxConsecutiveLosses}`} />
      </div>
      <div>
        <Stat label="Max drawdown" value={<>{formatMoney(mt.maxDrawdown)} ({m(mt.maxDrawdownPercent, '%')})</>} className="down" />
        <Stat label="Max drawdown duration" value={durationLabel(mt.maxDrawdownDurationMs)} />
        <Stat label="Market exposure" value={m(mt.exposurePercent, '%')} />
        <Stat label="Sharpe (daily, annualised)" value={m(mt.sharpe)} title={mt.sharpe.note} />
        <Stat label="Sortino (daily, annualised)" value={m(mt.sortino)} title={mt.sortino.note} />
        <Stat label="Long: trades / win / net" value={<>{mt.long.trades} / {m(mt.long.winRate, '%')} / {formatMoney(mt.long.netProfit)}</>} />
        <Stat label="Short: trades / win / net" value={<>{mt.short.trades} / {m(mt.short.winRate, '%')} / {formatMoney(mt.short.netProfit)}</>} />
        <Stat label="Ambiguous / gapped exits" value={`${mt.ambiguousTrades} / ${mt.gappedTrades}`} />
      </div>
    </div>
  )
}

function Overview({ d }: { d: BacktestDetail }) {
  const r = d.result!
  const c = r.coverage
  return (
    <div className="flex flex-col gap-3 max-w-[1200px]">
      {r.warnings.map((w, i) => <Notice key={i} kind="warn">{w}</Notice>)}
      <Panel title="Performance"><div className="p-3"><MetricsGrid mt={r.metrics} /></div></Panel>
      <div className="grid grid-cols-2 gap-3">
        <Panel title="Configuration and reproducibility">
          <div className="p-3">
            <Stat label="Strategy" value={`${r.strategyName} v${r.strategyVersion}`} />
            <Stat label="Instrument" value={r.config.symbol} />
            <Stat label="Window (UTC)" value={`${formatDateTime(r.config.from, 'UTC')} to ${formatDateTime(r.config.to, 'UTC')}`} />
            <Stat label="Risk per trade" value={`${r.config.riskPercent}%`} />
            <Stat label="Commission / spread fallback / slippage" value={`${r.config.execution.commissionPerLotPerSide} / ${r.config.execution.fallbackSpread} / ${r.config.execution.slippage}`} />
            <Stat label="Ambiguity policy" value={r.config.execution.ambiguityPolicy.replace(/_/g, ' ').toLowerCase()} />
            <Stat label="Data fingerprint" value={r.dataFingerprint} title="SHA-256 of the M1 bars used; equal fingerprints mean identical data" />
            <div className="label mt-2">Parameters</div>
            <div className="num text-[11.5px] leading-relaxed">{Object.entries(r.resolvedParams).map(([k, v]) => `${k}=${v}`).join('  ')}</div>
          </div>
        </Panel>
        <Panel title="Data coverage">
          <div className="p-3">
            <Stat label="M1 bars in window" value={c.m1Bars.toLocaleString()} />
            <Stat label="First / last bar" value={c.firstBar ? `${formatDateTime(c.firstBar, 'UTC')} / ${formatDateTime(c.lastBar!, 'UTC')}` : '-'} />
            <Stat label="Bars with ask prices" value={c.m1Bars ? `${((c.barsWithAsk / c.m1Bars) * 100).toFixed(1)}%` : '-'} />
            <Stat label="Unexpected gaps" value={c.unexpectedGaps} className={c.unexpectedGaps ? 'warn' : ''} />
            <Stat label="Largest gap" value={durationLabel(c.largestGapMinutes * 60000)} />
            {r.rejectedOrders.length > 0 && <><div className="label mt-2">Skipped or rejected entries ({r.rejectedOrders.length})</div>
              <div className="max-h-32 overflow-auto text-[11.5px]">{r.rejectedOrders.slice(0, 50).map((x, i) => <div key={i}>{x}</div>)}</div></>}
          </div>
        </Panel>
      </div>
      {r.newsFilter && <NewsReport report={r.newsFilter} />}
      <Panel title="Execution assumptions"><ul className="p-3 pl-7 list-disc leading-relaxed">{r.assumptions.map((a, i) => <li key={i}>{a}</li>)}</ul></Panel>
    </div>
  )
}

export function SimpleChart({ series, height = 260 }: { series: { name: string; color: string; data: { time: number; value: number }[]; area?: boolean }[]; height?: number }) {
  const ref = useRef<HTMLDivElement>(null)
  const { settings } = useApp()
  useEffect(() => {
    const el = ref.current!
    const css = (n: string) => getComputedStyle(document.documentElement).getPropertyValue(n).trim()
    const chart = createChart(el, {
      autoSize: true, layout: { attributionLogo: true, background: { color: css('--panel') }, textColor: css('--muted'), fontSize: 11 },
      grid: { vertLines: { color: css('--chart-grid') }, horzLines: { color: css('--chart-grid') } },
      rightPriceScale: { borderVisible: false }, timeScale: { borderVisible: false, timeVisible: true },
    })
    for (const s of series) {
      const color = s.color.startsWith('--') ? css(s.color) : s.color
      const ser = s.area
        ? chart.addSeries(AreaSeries, { lineColor: color, topColor: color + '00', bottomColor: color + '55', lineWidth: 1, priceLineVisible: false, title: s.name })
        : chart.addSeries(LineSeries, { color, lineWidth: 1, priceLineVisible: false, title: s.name })
      const seen = new Set<number>()
      const data = s.data.map(p => ({ time: toChartTime(p.time, settings.timeZone) as UTCTimestamp, value: p.value }))
        .filter(p => { if (seen.has(p.time)) return false; seen.add(p.time); return true })
      ser.setData(data)
    }
    chart.timeScale().fitContent()
    return () => chart.remove()
  }, [series, settings.timeZone, settings.theme])
  return <div ref={ref} style={{ height }} className="w-full" />
}

function EquityCharts({ d }: { d: BacktestDetail }) {
  const r = d.result!
  const { eq, dd } = useMemo(() => {
    let peak = -Infinity
    const eq = r.equity.map(p => ({ time: p.time, value: Number(p.equity) }))
    const bal = r.equity.map(p => ({ time: p.time, value: Number(p.balance) }))
    const dd = eq.map(p => { peak = Math.max(peak, p.value); return { time: p.time, value: peak > 0 ? -((peak - p.value) / peak) * 100 : 0 } })
    return { eq: [{ name: 'Equity', color: '--accent', data: eq }, { name: 'Balance', color: '--muted', data: bal }], dd: [{ name: 'Drawdown %', color: '--down', data: dd, area: true }] }
  }, [r])
  return (
    <div className="flex flex-col gap-3">
      <Panel title="Equity and balance"><SimpleChart series={eq} height={300} /></Panel>
      <Panel title="Drawdown (% from peak, sampled curve)"><SimpleChart series={dd} height={200} /></Panel>
      <div className="label">The curves are sampled for display. Maximum drawdown in the metrics is measured on every M1 bar.</div>
    </div>
  )
}

function BucketTable({ title, buckets }: { title: string; buckets: Bucket[] }) {
  const max = Math.max(1, ...buckets.map(b => Math.abs(Number(b.netProfit))))
  return (
    <Panel title={title}>
      <table className="data-table">
        <thead><tr><th>Group</th><th className="text-right">Trades</th><th className="text-right">Win rate</th><th className="text-right">Net</th><th className="w-[35%]"></th></tr></thead>
        <tbody>
          {buckets.map(b => (
            <tr key={b.label}>
              <td>{b.label}</td><td className="num text-right">{b.trades}</td><td className="num text-right">{m(b.winRate, '%')}</td>
              <td className={`num text-right ${signClass(b.netProfit)}`}>{formatMoney(b.netProfit)}</td>
              <td><div className="h-2 relative"><div className={`absolute top-0 h-2 ${Number(b.netProfit) >= 0 ? 'bg-up left-1/2' : 'bg-down right-1/2'}`} style={{ width: `${(Math.abs(Number(b.netProfit)) / max) * 50}%` }} /></div></td>
            </tr>
          ))}
        </tbody>
      </table>
    </Panel>
  )
}

function AnalyticsView({ d }: { d: BacktestDetail }) {
  const a = d.result!.analytics
  return (
    <div className="grid grid-cols-2 gap-3">
      <Panel title="Monthly returns">
        <table className="data-table">
          <thead><tr><th>Month</th><th className="text-right">Trades</th><th className="text-right">Net</th><th className="text-right">Return</th></tr></thead>
          <tbody>{a.monthly.map(x => <tr key={x.month}><td className="num">{x.month}</td><td className="num text-right">{x.trades}</td><td className={`num text-right ${signClass(x.netProfit)}`}>{formatMoney(x.netProfit)}</td><td className={`num text-right ${signClass(x.returnPercent.value)}`}>{m(x.returnPercent, '%')}</td></tr>)}</tbody>
        </table>
      </Panel>
      <BucketTable title="Result distribution (R multiple)" buckets={a.rDistribution} />
      <BucketTable title="Trade duration" buckets={a.durationDistribution} />
      <BucketTable title="By trading session (at entry)" buckets={a.bySession} />
      <BucketTable title="By day of week (entry, UTC)" buckets={a.byWeekday} />
      <BucketTable title="By market regime (H4 EMA 50 slope at entry)" buckets={a.byRegime} />
      <BucketTable title="Long vs short" buckets={a.bySide} />
      <BucketTable title="By instrument" buckets={a.byInstrument} />
    </div>
  )
}

function TradesTable({ d, onInspect }: { d: BacktestDetail; onInspect: (t: Trade) => void }) {
  const { settings, instruments } = useApp()
  const r = d.result!
  const prec = instruments.find(i => i.symbol === r.config.symbol)?.pricePrecision ?? 5
  return (
    <table className="data-table">
      <thead><tr><th>#</th><th>Entry</th><th>Exit</th><th>Side</th><th>Lots</th><th>Entry price</th><th>Exit price</th><th>Stop</th><th>Target</th><th>Exit reason</th><th className="text-right">Net</th><th className="text-right">R</th><th>Regime</th><th></th></tr></thead>
      <tbody>
        {r.trades.map(t => (
          <tr key={t.id} className="cursor-pointer" onClick={() => onInspect(t)}>
            <td className="num">{t.id}</td>
            <td className="num">{formatDateTime(t.entryTime, settings.timeZone)}</td>
            <td className="num">{formatDateTime(t.exitTime, settings.timeZone)}</td>
            <td className={t.side === 'BUY' ? 'up' : 'down'}>{t.side}</td>
            <td className="num">{t.lots}</td>
            <td className="num">{formatPrice(t.entryPrice, prec)}</td>
            <td className="num">{formatPrice(t.exitPrice, prec)}</td>
            <td className="num">{t.stopLoss ?? '-'}</td>
            <td className="num">{t.takeProfit ?? '-'}</td>
            <td>{t.exitReason.replace(/_/g, ' ').toLowerCase()}{t.ambiguous && <span className="warn"> *</span>}{t.gapped && <span className="warn"> gap</span>}</td>
            <td className={`num text-right ${signClass(t.netPnl)}`}>{formatMoney(t.netPnl)}</td>
            <td className="num text-right">{t.rMultiple ?? '-'}</td>
            <td className="text-muted">{r.entryContexts[String(t.positionId)]?.regime ?? '-'}</td>
            <td><button className="btn">Inspect</button></td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function TradeInspector({ d, trade, onClose }: { d: BacktestDetail; trade: Trade; onClose: () => void }) {
  const { settings, instruments } = useApp()
  const r = d.result!
  const inst = instruments.find(i => i.symbol === r.config.symbol)
  const ctx = r.entryContexts[String(trade.positionId)]
  const tfIndex = r.resolvedParams.entryTf ?? r.resolvedParams.timeframe ?? 2
  const tf: Timeframe = TIMEFRAMES[tfIndex] ?? 'M15'
  const [chart, setChart] = useState<ChartData | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    const after = trade.exitTime + TF_MINUTES[tf] * 60000 * 40
    api.chart(r.config.symbol, { timeframe: tf, limit: 220, indicators: [{ id: 'ema', params: { period: 50 } }] }, after).then(setChart, e => setError(e.message))
  }, [trade, tf, r.config.symbol])
  const markers: TradeMarker[] = [
    { time: trade.entryTime, side: trade.side, kind: 'entry', text: `${trade.side} ${trade.lots}` },
    { time: trade.exitTime, side: trade.side, kind: 'exit', text: `${trade.exitReason.replace(/_/g, ' ').toLowerCase()} ${formatMoney(trade.netPnl)}` },
  ]
  const levels: PriceLevel[] = [
    { price: Number(trade.entryPrice), color: 'accent', title: 'Entry' },
    ...(trade.stopLoss ? [{ price: Number(trade.stopLoss), color: 'down' as const, title: 'Stop', dashed: true }] : []),
    ...(trade.takeProfit ? [{ price: Number(trade.takeProfit), color: 'up' as const, title: 'Target', dashed: true }] : []),
  ]
  return (
    <Modal title={`Trade #${trade.id}: ${trade.side} ${trade.lots} ${trade.symbol}`} onClose={onClose} width={1100}>
      <div className="grid grid-cols-[1fr_320px] gap-3">
        <div className="h-[460px] border border-line">
          {error ? <ErrorBox message={error} /> : !chart ? <Loading /> : (
            <Chart bars={chart.bars} timeframe={tf} precision={inst?.pricePrecision ?? 5} pipSize={Number(inst?.pipSize ?? 0.0001)} timeZone={settings.timeZone}
              theme={settings.theme} chartType="candles" showVolume={false} indicators={chart.indicators} markers={markers} levels={levels} resetKey={`${trade.id}`} />
          )}
        </div>
        <div className="flex flex-col gap-2 overflow-auto max-h-[460px]">
          <Stat label="Signal (candle close)" value={ctx ? formatDateTime(ctx.signalTime, settings.timeZone) : '-'} />
          <Stat label="Filled" value={`${formatPrice(trade.entryPrice, inst?.pricePrecision ?? 5)} at ${formatDateTime(trade.entryTime, settings.timeZone)}`} />
          <Stat label="Exit" value={`${formatPrice(trade.exitPrice, inst?.pricePrecision ?? 5)} at ${formatDateTime(trade.exitTime, settings.timeZone)}`} />
          <Stat label="Net / R" value={`${formatMoney(trade.netPnl)} / ${trade.rMultiple ?? '-'}`} className={signClass(trade.netPnl)} />
          <Stat label="Regime" value={ctx?.regime ?? '-'} />
          {ctx?.news && <Stat label="News filter" value={ctx.news.status === 'CLEAR' ? 'Clear' : ctx.news.status === 'NOT_EVALUATED' ? 'Not evaluated' : ctx.news.status.toLowerCase()}
            className={ctx.news.status === 'NOT_EVALUATED' ? 'warn' : ''} title={ctx.news.reason} />}
          <div className="section-title mt-1">Entry conditions</div>
          {ctx?.conditions.map((c, i) => (
            <div key={i} className="leading-snug">
              <span className={c.status === 'SATISFIED' ? 'up' : c.status === 'FAILED' || c.status === 'INVALIDATED' ? 'down' : 'warn'}>{c.status === 'SATISFIED' ? 'Yes' : c.status === 'PENDING' ? 'Pending' : 'No'}</span>{' '}
              {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}
            </div>
          ))}
          <div className="section-title mt-1">Indicator values at signal</div>
          {ctx && Object.entries(ctx.indicatorValues).map(([k, v]) => <Stat key={k} label={k} value={v === null ? 'n/a' : v.toFixed(k === 'atr14' ? 6 : inst?.pricePrecision ?? 5)} />)}
          <div className="section-title mt-1">Exit</div>
          <div>{trade.exitNote}</div>
        </div>
      </div>
    </Modal>
  )
}

function Validation({ d }: { d: BacktestDetail }) {
  if (d.segments.length === 0) return <Empty title="No validation segments">Run with in/out-of-sample, walk-forward or parameter sensitivity validation.</Empty>
  if (d.segments[0].kind === 'SENSITIVITY') {
    const base = d.result!.metrics
    return (
      <div className="flex flex-col gap-3">
        <Notice>Each row changes one parameter and keeps the others at their base value, over the same window. A robust edge should not vanish or reverse when a parameter moves by 10-20%.</Notice>
        <Panel title="Parameter sensitivity">
          <SegmentTable rows={[{ label: 'Base parameters', sub: 'as configured', m: base }, ...d.segments.map(s => ({ label: s.label, sub: s.metrics && s.metrics.netProfit !== base.netProfit && Math.sign(Number(s.metrics.netProfit)) !== Math.sign(Number(base.netProfit)) ? 'net profit changes sign' : '', m: s.metrics, note: s.note }))]} />
        </Panel>
      </div>
    )
  }
  return (
    <div className="flex flex-col gap-3">
      <Notice>Each segment is an independent backtest with fresh capital on its own chronological window, using data before the window only for indicator warm-up. Consistent results across segments matter more than the best one.</Notice>
      <Panel title="Segments">
        <SegmentTable rows={d.segments.map(s => ({ label: s.label, sub: `${formatDate(s.from, 'UTC')} to ${formatDate(s.to - 1, 'UTC')}`, m: s.metrics, note: s.note }))} />
      </Panel>
    </div>
  )
}

function SegmentTable({ rows }: { rows: { label: string; sub: string; m: Metrics | null; note?: string | null }[] }) {
  return (
    <table className="data-table">
      <thead><tr><th>Run</th><th className="text-right">Trades</th><th className="text-right">Net</th><th className="text-right">Return</th><th className="text-right">Win rate</th><th className="text-right">Profit factor</th><th className="text-right">Expectancy</th><th className="text-right">Avg R</th><th className="text-right">Max DD</th><th className="text-right">Sharpe</th><th className="text-right">Costs</th></tr></thead>
      <tbody>{rows.map((x, i) => (
        <tr key={i}>
          <td><div>{x.label}</div><div className="label">{x.sub}</div></td>
          {x.m === null ? <td colSpan={10} className="warn whitespace-normal">{x.note ?? 'Not evaluated'}</td> : <>
          <td className="num text-right">{x.m.trades}</td>
          <td className={`num text-right ${signClass(x.m.netProfit)}`}>{formatMoney(x.m.netProfit)}</td>
          <td className="num text-right">{m(x.m.totalReturnPercent, '%')}</td>
          <td className="num text-right">{m(x.m.winRate, '%')}</td>
          <td className="num text-right">{m(x.m.profitFactor)}</td>
          <td className="num text-right">{m(x.m.expectancy)}</td>
          <td className="num text-right">{m(x.m.averageR)}</td>
          <td className="num text-right down">{m(x.m.maxDrawdownPercent, '%')}</td>
          <td className="num text-right">{m(x.m.sharpe)}</td>
          <td className="num text-right">{formatMoney(String(Math.abs(Number(x.m.totalCommission)) + Number(x.m.estimatedSpreadCost)))}</td>
          </>}
        </tr>
      ))}</tbody>
    </table>
  )
}

function DecisionLog({ d }: { d: BacktestDetail }) {
  const { settings } = useApp()
  const [onlyActions, setOnlyActions] = useState(true)
  const rows = d.result!.log.filter(l => !onlyActions || l.action !== '-')
  return (
    <div className="flex flex-col gap-2">
      <label className="flex items-center gap-2"><input type="checkbox" checked={onlyActions} onChange={e => setOnlyActions(e.target.checked)} />Only rows with an action (entries, exits)</label>
      <table className="data-table">
        <thead><tr><th>Time</th><th>State</th><th>Action</th><th>Conditions</th></tr></thead>
        <tbody>
          {rows.slice(0, 2000).map((l, i) => (
            <tr key={i}>
              <td className="num align-top">{formatDateTime(l.time, settings.timeZone)}</td>
              <td className="align-top whitespace-normal max-w-[260px]">{l.state}</td>
              <td className="align-top">{l.action}</td>
              <td className="whitespace-normal text-[11.5px] leading-snug">{l.conditions.map((c, k) => <div key={k}><span className={c.status === 'SATISFIED' ? 'up' : c.status === 'PENDING' ? 'warn' : 'down'}>{c.status.toLowerCase()}</span> {c.label}{c.detail && <span className="text-muted"> ({c.detail})</span>}</div>)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {rows.length > 2000 && <div className="label">Showing the first 2000 of {rows.length} rows.</div>}
    </div>
  )
}

function Compare({ runs, onClose }: { runs: BacktestRun[]; onClose: () => void }) {
  return (
    <div className="flex flex-col min-h-0">
      <div className="flex items-center gap-2 px-3 h-10 border-b border-line bg-panel"><h1 className="font-medium flex-1">Compare {runs.length} backtests</h1><button className="btn" onClick={onClose}><X size={12} />Close</button></div>
      <div className="p-3 overflow-auto flex flex-col gap-3">
        <Notice>Do not rank strategies by profit alone. Compare trade counts (sample size), drawdown, expectancy per trade, cost sensitivity and out-of-sample results.</Notice>
        <Panel title="Side by side">
          <SegmentTable rows={runs.filter(r => r.summary).map(r => ({ label: r.name, sub: `${r.request.config.symbol} · ${formatDate(r.request.config.from, 'UTC')} to ${formatDate(r.request.config.to - 1, 'UTC')}`, m: r.summary! }))} />
        </Panel>
      </div>
    </div>
  )
}

function NewsReport({ report: n }: { report: NewsFilterReport }) {
  const { settings } = useApp()
  const c = n.config
  return (
    <Panel title="News filter">
      <div className="grid grid-cols-[320px_1fr] gap-4 p-3">
        <div>
          <Stat label="Blackout" value={`${c.minutesBefore} min before / ${c.minutesAfter} min after`} />
          <Stat label="Events" value={`${c.minImpact.toLowerCase()}+ impact${c.categories.length ? `, ${c.categories.join(', ')}` : ''}`} />
          <Stat label="Currencies" value={n.currencies.join(', ') || '-'} />
          <Stat label="Calendar coverage of window" value={`${n.windowCoveragePercent.toFixed(1)}%`} className={n.windowCoveragePercent < 99.95 ? 'warn' : ''} />
          <Stat label="Entry signals checked" value={n.entrySignals} />
          <Stat label="Skipped (news blackout)" value={n.blocked} />
          <Stat label="Not evaluated" value={n.notEvaluated} className={n.notEvaluated ? 'warn' : ''} title={c.whenUnavailable === 'SKIP_ENTRY' ? 'Skipped' : 'Taken without a news check'} />
          <Stat label="Calendar sources" value={n.coverage.length ? n.coverage.map(x => x.label).join(', ') : 'none'} />
        </div>
        <div className="max-h-[220px] overflow-auto">
          {n.entries.length === 0 ? <Empty title="No entry was affected by the news filter" /> : (
            <table className="data-table">
              <thead><tr><th>Signal</th><th>Result</th><th>Reason</th></tr></thead>
              <tbody>{n.entries.map((e, i) => (
                <tr key={i}>
                  <td className="num">{formatDateTime(e.time, settings.timeZone)}</td>
                  <td className={e.status === 'NOT_EVALUATED' ? 'warn' : ''}>{e.status === 'BLOCKED' ? 'Skipped' : e.skipped ? 'Not evaluated, skipped' : 'Not evaluated, taken'}</td>
                  <td className="whitespace-normal">{e.reason}</td>
                </tr>
              ))}</tbody>
            </table>
          )}
        </div>
      </div>
    </Panel>
  )
}
