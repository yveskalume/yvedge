import { useEffect, useMemo, useState } from 'react'
import { ChevronsDown, ChevronsUp, PanelRightClose, PanelRightOpen } from 'lucide-react'
import { api, patternApi, type ChartData, type Timeframe } from '../api'
import { ChartArea, DEFAULT_INDICATORS, InstrumentSelect, TimeframeSelect, type IndicatorConfig } from '../chart/ChartArea'
import type { TradeMarker } from '../chart/Chart'
import { formatDateTime, formatMoney, formatPrice, signClass, zonedLocalToMs } from '../format'
import { Empty, ErrorBox, Loading, Panel, Stat, Tabs, useApp, useAsync, useInstrument, usePersistentState, useResizable } from '../ui'
import { PositionSizer } from './PositionSizer'

export function Workspace({ navigate }: { navigate: (page: string) => void }) {
  const { settings, instruments } = useApp()
  const [symbol, setSymbol] = usePersistentState('ws.symbol', 'EURUSD')
  const [tf, setTf] = usePersistentState<Timeframe>('ws.tf', 'H1')
  const [indicators, setIndicators] = usePersistentState<IndicatorConfig[]>('ws.indicators', DEFAULT_INDICATORS)
  const [to, setTo] = useState<number | undefined>(undefined)
  const [goto, setGoto] = useState('')
  const [rightOpen, setRightOpen] = usePersistentState('ws.right', true)
  const [bottomOpen, setBottomOpen] = usePersistentState('ws.bottom', true)
  const right = useResizable('ws.right', 300, 220, 520, 'x', true)
  const bottom = useResizable('ws.bottom', 190, 90, 480, 'y', true)
  const inst = useInstrument(symbol)

  const view = useMemo(() => ({ timeframe: tf, limit: 2000, indicators: indicators.map(i => ({ id: i.id, params: i.params, key: i.key })) }), [tf, indicators])
  const chart = useAsync<ChartData>(() => api.chart(symbol, view, to), [symbol, view, to])
  const trades = useAsync(() => api.trades({ symbol }), [symbol])
  const coverage = useAsync(() => api.coverage(symbol), [symbol])

  useEffect(() => { if (!instruments.some(i => i.symbol === symbol) && instruments[0]) setSymbol(instruments[0].symbol) }, [instruments, symbol, setSymbol])

  const markers = useMemo<TradeMarker[]>(() => (trades.data ?? []).flatMap(j => [
    { time: j.trade.entryTime, side: j.trade.side, kind: 'entry' as const, text: j.trade.side === 'BUY' ? 'Buy' : 'Sell' },
    { time: j.trade.exitTime, side: j.trade.side, kind: 'exit' as const, text: j.trade.netPnl },
  ]), [trades.data])

  const bars = chart.data?.bars ?? []
  const last = bars[bars.length - 1]
  const hasData = (coverage.data?.coverage.bars ?? 0) > 0

  return (
    <div className="flex flex-col h-full min-h-0">
      <div className="flex flex-1 min-h-0">
        <div className="flex-1 min-w-0 flex flex-col">
          <div className="flex-1 min-h-0 bg-panel border-b border-line">
            {chart.error ? <div className="p-3"><ErrorBox message={chart.error} onRetry={chart.reload} /></div>
              : !hasData && !coverage.loading ? (
                <Empty title={`No ${inst?.displayName ?? symbol} data yet`}>
                  Import historical M1 data first. <button className="btn mt-2 mx-auto" onClick={() => navigate('data')}>Open Market Data</button>
                </Empty>
              ) : chart.loading && !chart.data ? <Loading label="Loading chart" />
              : (
                <ChartArea
                  symbol={symbol}
                  timeframe={tf}
                  bars={bars}
                  indicators={chart.data?.indicators ?? []}
                  indicatorConfigs={indicators}
                  onIndicatorConfigsChange={setIndicators}
                  markers={markers}
                  resetKey={`${symbol}:${tf}:${to ?? ''}`}
                  toolbarLeft={<>
                    <InstrumentSelect value={symbol} onChange={s => { setSymbol(s); setTo(undefined) }} />
                    <TimeframeSelect value={tf} onChange={setTf} />
                  </>}
                  toolbarRight={<>
                    <input className="field num w-[150px]" type="datetime-local" value={goto} onChange={e => setGoto(e.target.value)} aria-label="Show chart until" title={`End of chart (${settings.timeZone})`} />
                    <button className="btn" disabled={!goto} onClick={() => setTo(zonedLocalToMs(goto, settings.timeZone))}>Go</button>
                    {to !== undefined && <button className="btn" onClick={() => { setTo(undefined); setGoto('') }}>Latest</button>}
                    <button className="btn btn-icon" title={rightOpen ? 'Hide side panel' : 'Show side panel'} onClick={() => setRightOpen(!rightOpen)}>{rightOpen ? <PanelRightClose size={14} /> : <PanelRightOpen size={14} />}</button>
                    <button className="btn btn-icon" title={bottomOpen ? 'Hide bottom panel' : 'Show bottom panel'} onClick={() => setBottomOpen(!bottomOpen)}>{bottomOpen ? <ChevronsDown size={14} /> : <ChevronsUp size={14} />}</button>
                  </>}
                  overlay={chart.data?.truncated ? <div className="absolute left-2 bottom-8 text-muted text-[11px] pointer-events-none">Older bars exist; showing the last {bars.length}.</div> : undefined}
                />
              )}
          </div>
          {bottomOpen && <>
            {bottom.handle}
            <div style={{ height: bottom.size }} className="shrink-0 bg-panel flex flex-col min-h-0">
              <BottomTabs symbol={symbol} trades={trades.data ?? []} navigate={navigate} />
            </div>
          </>}
        </div>
        {rightOpen && <>
          {right.handle}
          <aside style={{ width: right.size }} className="shrink-0 flex flex-col gap-1.5 p-1.5 overflow-y-auto border-l border-line">
            <Panel title="Watchlist" collapsible>
              <Watchlist current={symbol} onSelect={s => { setSymbol(s); setTo(undefined) }} />
            </Panel>
            <Panel title="Instrument" collapsible>
              <div className="px-2.5 py-1.5">
                {inst && <>
                  <Stat label="Symbol" value={inst.displayName} />
                  <Stat label="Last close (bid)" value={last ? formatPrice(last.close, inst.pricePrecision) : '-'} />
                  <Stat label="Contract size" value={`${inst.contractSize} ${inst.baseCurrency}`} />
                  <Stat label="Pip / tick" value={`${inst.pipSize} / ${inst.tickSize}`} />
                  <Stat label="Min / step" value={`${inst.minQuantity} / ${inst.quantityStep} lots`} />
                  <Stat label="Volume" value={inst.volumeKind === 'TICK' ? 'Tick volume' : inst.volumeKind === 'TRADED' ? 'Traded' : 'None'} title="Dukascopy FX volume is a provider activity measure, not exchange-traded volume." />
                  <Stat label="Data" value={coverage.data?.coverage.first ? `${formatDateTime(coverage.data.coverage.first, settings.timeZone).slice(0, 10)} - ${formatDateTime(coverage.data.coverage.last!, settings.timeZone).slice(0, 10)}` : 'none'} />
                  <div className="label mt-1">{inst.tradingHours}</div>
                </>}
              </div>
            </Panel>
            <Panel title="Market structure and signals" collapsible defaultOpen={false}>
              <div className="p-2.5 text-muted leading-relaxed flex flex-col gap-2">
                <div>Add the "Market structure" indicator to label confirmed swings (HH, HL, LH, LL), Break of Structure, Change of Character and support/resistance zones on the chart.</div>
                <button className="btn self-start" onClick={() => setIndicators(c => c.some(x => x.id === 'structure') ? c : [...c, { id: 'structure', params: {}, key: 'structure' }])}>Add market structure</button>
                <div>Live trading signals are not implemented yet (Phase 5). The strategy assistant in Market Replay explains a strategy's rules candle by candle.</div>
              </div>
            </Panel>
            <Panel title={`Recent patterns (${tf})`} collapsible defaultOpen={false}>
              <PatternList symbol={symbol} tf={tf} to={to} precision={inst?.pricePrecision ?? 5} onShow={() => setIndicators(c => c.some(x => x.id === 'patterns') ? c : [...c, { id: 'patterns', params: {}, key: 'patterns' }])} />
            </Panel>
            <Panel title="Position size calculator" collapsible>
              <PositionSizer symbol={symbol} defaultEntry={last?.close} />
            </Panel>
          </aside>
        </>}
      </div>
    </div>
  )
}

function Watchlist({ current, onSelect }: { current: string; onSelect: (s: string) => void }) {
  const { instruments } = useApp()
  const prices = useAsync(async () => {
    const out: Record<string, { close: number; change: number } | null> = {}
    for (const i of instruments) {
      try {
        const d = await api.chart(i.symbol, { timeframe: 'D1', limit: 2, indicators: [] })
        const b = d.bars
        out[i.symbol] = b.length ? { close: b[b.length - 1].close, change: b.length > 1 ? (b[b.length - 1].close / b[b.length - 2].close - 1) * 100 : 0 } : null
      } catch { out[i.symbol] = null }
    }
    return out
  }, [instruments])
  return (
    <table className="data-table">
      <tbody>
        {instruments.map(i => {
          const p = prices.data?.[i.symbol]
          return (
            <tr key={i.symbol} className={`cursor-pointer ${i.symbol === current ? 'selected' : ''}`} onClick={() => onSelect(i.symbol)}>
              <td className="font-medium">{i.displayName}</td>
              <td className="num text-right">{p ? formatPrice(p.close, i.pricePrecision) : <span className="text-muted">no data</span>}</td>
              <td className={`num text-right ${p ? signClass(p.change) : ''}`}>{p ? `${p.change >= 0 ? '+' : ''}${p.change.toFixed(2)}%` : ''}</td>
            </tr>
          )
        })}
      </tbody>
    </table>
  )
}

function BottomTabs({ symbol, trades, navigate }: { symbol: string; trades: import('../api').JournalTrade[]; navigate: (p: string) => void }) {
  const { settings } = useApp()
  const [tab, setTab] = usePersistentState<'history' | 'positions' | 'tester'>('ws.tab', 'history')
  const inst = useInstrument(symbol)
  return (
    <>
      <Tabs value={tab} onChange={setTab} tabs={[
        { id: 'history', label: `Trade history (${trades.length})` },
        { id: 'positions', label: 'Positions and orders' },
        { id: 'tester', label: 'Strategy tester' },
      ]} />
      <div className="flex-1 min-h-0 overflow-auto">
        {tab === 'history' && (trades.length === 0
          ? <Empty title="No simulated trades yet">Trades from Market Replay and backtests appear here and in the Trading Journal.</Empty>
          : (
            <table className="data-table">
              <thead><tr><th>Exit time</th><th>Side</th><th>Lots</th><th>Entry</th><th>Exit</th><th>Reason</th><th className="text-right">Net P&L</th><th className="text-right">R</th><th>Source</th></tr></thead>
              <tbody>
                {trades.map(j => (
                  <tr key={j.key}>
                    <td className="num">{formatDateTime(j.trade.exitTime, settings.timeZone)}</td>
                    <td className={j.trade.side === 'BUY' ? 'up' : 'down'}>{j.trade.side}</td>
                    <td className="num">{j.trade.lots}</td>
                    <td className="num">{formatPrice(j.trade.entryPrice, inst?.pricePrecision ?? 5)}</td>
                    <td className="num">{formatPrice(j.trade.exitPrice, inst?.pricePrecision ?? 5)}</td>
                    <td>{j.trade.exitReason.replace('_', ' ').toLowerCase()}{j.trade.ambiguous && <span className="warn" title="Exit depended on an intrabar ordering assumption"> (ambiguous)</span>}</td>
                    <td className={`num text-right ${signClass(j.trade.netPnl)}`}>{formatMoney(j.trade.netPnl)}</td>
                    <td className="num text-right">{j.trade.rMultiple ?? '-'}</td>
                    <td className="text-muted">{j.sourceName}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          ))}
        {tab === 'positions' && <Empty title="Positions live inside a replay session">Open a session in Market Replay to place simulated orders. There is no live or real-money trading in this version.<button className="btn mt-2 mx-auto" onClick={() => navigate('replay')}>Open Market Replay</button></Empty>}
        {tab === 'tester' && <Empty title="Strategy tester">Configure and run backtests on the Backtesting page.<button className="btn mt-2 mx-auto" onClick={() => navigate('backtest')}>Open Backtesting</button></Empty>}
      </div>
    </>
  )
}

function PatternList({ symbol, tf, to, precision, onShow }: { symbol: string; tf: Timeframe; to?: number; precision: number; onShow: () => void }) {
  const { settings } = useApp()
  const list = useAsync(() => patternApi.list(symbol, tf, to), [symbol, tf, to])
  if (list.loading && !list.data) return <div className="h-16"><Loading /></div>
  if (list.error) return <div className="p-2"><ErrorBox message={list.error} /></div>
  const items = list.data ?? []
  return (
    <div className="flex flex-col">
      <div className="p-2 flex items-center gap-2 border-b border-line">
        <span className="label flex-1">Rule-based and descriptive; no success probability is implied.</span>
        <button className="btn" onClick={onShow}>Show on chart</button>
      </div>
      {items.length === 0 ? <div className="p-2.5 text-muted">No patterns in the last 400 candles.</div> : items.slice(0, 12).map((p, i) => (
        <div key={i} className="px-2.5 py-1.5 border-b border-line last:border-0" title={p.explanation}>
          <div className="flex items-center gap-2">
            <span className={`font-medium ${p.bias === 'BULLISH' ? 'up' : p.bias === 'BEARISH' ? 'down' : ''}`}>{p.type}</span>
            <span className={`label ${p.status === 'CONFIRMED' ? '' : p.status === 'INVALIDATED' ? 'line-through' : 'warn'}`}>{p.status.toLowerCase()}</span>
            <span className="label ml-auto num">{formatDateTime(p.statusAt, settings.timeZone)}</span>
          </div>
          <div className="text-muted text-[11.5px] leading-snug">{p.explanation}</div>
          {p.confirmationLevel !== null && <div className="label num">confirm {p.confirmationLevel.toFixed(precision)} · invalidate {p.invalidationLevel?.toFixed(precision) ?? '-'}</div>}
        </div>
      ))}
    </div>
  )
}
