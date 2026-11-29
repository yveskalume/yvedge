import { useEffect, useState } from 'react'
import { api, type Side, type SizingResult } from '../api'
import { formatMoney, parseDecimal } from '../format'
import { Field, Stat, useInstrument, usePersistentState } from '../ui'

/** Risk-based position size calculator. Results come from the server (BigDecimal maths). */
export function PositionSizer({ symbol, defaultEntry, equity: equityProp, onApply, compact }: {
  symbol: string
  defaultEntry?: number
  equity?: string
  onApply?: (r: { side: Side; lots: string; entry: string; stopLoss: string; takeProfit: string | null }) => void
  compact?: boolean
}) {
  const inst = useInstrument(symbol)
  const precision = inst?.pricePrecision ?? 5
  const [equity, setEquity] = usePersistentState('sizer.equity', '10000')
  const [risk, setRisk] = usePersistentState('sizer.risk', '0.5')
  const [rr, setRr] = usePersistentState('sizer.rr', '2')
  const [commission, setCommission] = usePersistentState('sizer.commission', '3.50')
  const [leverage, setLeverage] = usePersistentState('sizer.leverage', '30')
  const [side, setSide] = useState<Side>('BUY')
  const [entry, setEntry] = useState('')
  const [stop, setStop] = useState('')
  const [result, setResult] = useState<SizingResult | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => { if (defaultEntry !== undefined && entry === '') setEntry(defaultEntry.toFixed(precision)) }, [defaultEntry, precision, entry])
  const eq = equityProp ?? equity

  useEffect(() => {
    const e = parseDecimal(entry), s = parseDecimal(stop), q = parseDecimal(eq), r = parseDecimal(risk)
    if (!e || !s || !q || !r) { setResult(null); setError(null); return }
    const t = setTimeout(() => {
      api.size({ symbol, equity: q, riskPercent: r, side, entry: e, stopLoss: s, rewardRisk: parseDecimal(rr), commissionPerLotPerSide: parseDecimal(commission) ?? '0', leverage: parseDecimal(leverage) ?? '30' })
        .then(res => { setResult(res); setError(null) }, err => { setResult(null); setError(err.message) })
    }, 200)
    return () => clearTimeout(t)
  }, [symbol, eq, risk, side, entry, stop, rr, commission, leverage])

  return (
    <div className="flex flex-col gap-2 p-2.5">
      <div className="grid grid-cols-2 gap-1">
        <button className={`btn justify-center ${side === 'BUY' ? 'btn-buy' : ''}`} onClick={() => setSide('BUY')}>Long</button>
        <button className={`btn justify-center ${side === 'SELL' ? 'btn-sell' : ''}`} onClick={() => setSide('SELL')}>Short</button>
      </div>
      <div className="grid grid-cols-2 gap-2">
        {equityProp === undefined && <Field label="Equity (USD)"><input className="field num" value={equity} onChange={e => setEquity(e.target.value)} /></Field>}
        <Field label="Risk %"><input className="field num" value={risk} onChange={e => setRisk(e.target.value)} /></Field>
        <Field label="Entry"><input className="field num" value={entry} onChange={e => setEntry(e.target.value)} placeholder={defaultEntry?.toFixed(precision)} /></Field>
        <Field label="Stop loss"><input className="field num" value={stop} onChange={e => setStop(e.target.value)} /></Field>
        <Field label="Reward : risk"><input className="field num" value={rr} onChange={e => setRr(e.target.value)} /></Field>
        {!compact && <Field label="Commission / lot / side"><input className="field num" value={commission} onChange={e => setCommission(e.target.value)} /></Field>}
        {!compact && <Field label="Leverage"><input className="field num" value={leverage} onChange={e => setLeverage(e.target.value)} /></Field>}
      </div>
      {error && <div className="down">{error}</div>}
      {result && (
        <div className="flex flex-col border-t border-line pt-1.5" data-testid="sizing-result">
          <Stat label="Risk budget" value={formatMoney(result.riskBudget)} />
          <Stat label="Position" value={`${result.lots} lots`} className={result.ok ? '' : 'down'} />
          <Stat label="Units" value={formatMoney(result.units, 0)} />
          <Stat label="Stop distance" value={`${result.stopDistancePips} pips`} />
          <Stat label="Take profit" value={result.takeProfit ?? '-'} />
          <Stat label="Est. loss at stop (incl. costs)" value={formatMoney(result.estimatedLoss)} className="down" />
          <Stat label="Est. profit at target (net)" value={formatMoney(result.estimatedProfit)} className="up" />
          <Stat label="Costs" value={formatMoney(result.estimatedCosts)} />
          <Stat label="Required margin" value={formatMoney(result.requiredMargin)} />
          <Stat label="Actual risk" value={`${result.actualRiskPercent}%`} />
          {result.messages.map((m, i) => <div key={i} className={`mt-1 leading-snug ${result.ok ? 'text-muted' : 'down'}`}>{m}</div>)}
          {onApply && result.ok && (
            <button className="btn btn-primary mt-2 justify-center" onClick={() => onApply({ side, lots: result.lots, entry: parseDecimal(entry)!, stopLoss: parseDecimal(stop)!, takeProfit: result.takeProfit })}>
              Use in order ticket
            </button>
          )}
        </div>
      )}
    </div>
  )
}
