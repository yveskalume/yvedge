import { useMemo, useState } from 'react'
import { ChevronLeft, ChevronRight, Download, ImagePlus, X } from 'lucide-react'
import { api, type JournalEntry, type JournalTrade } from '../api'
import { durationLabel, formatDate, formatDateTime, formatMoney, formatPrice, signClass } from '../format'
import { Empty, ErrorBox, Field, Loading, Panel, Stat, Tabs, useApp, useAsync, usePersistentState } from '../ui'

type SortKey = 'exit' | 'pnl' | 'r' | 'symbol'

export function Journal() {
  const { settings, instruments } = useApp()
  const trades = useAsync(() => api.trades(), [])
  const [symbol, setSymbol] = usePersistentState('journal.symbol', '')
  const [source, setSource] = usePersistentState('journal.source', '')
  const [outcome, setOutcome] = usePersistentState<'all' | 'win' | 'loss'>('journal.outcome', 'all')
  const [plan, setPlan] = usePersistentState<'all' | 'followed' | 'broken' | 'unrated'>('journal.plan', 'all')
  const [q, setQ] = useState('')
  const [sort, setSort] = useState<{ key: SortKey; desc: boolean }>({ key: 'exit', desc: true })
  const [selected, setSelected] = useState<string | null>(null)
  const [view, setView] = usePersistentState<'list' | 'calendar' | 'analysis'>('journal.view', 'list')

  const filtered = useMemo(() => {
    const text = q.trim().toLowerCase()
    const rows = (trades.data ?? []).filter(j =>
      (!symbol || j.trade.symbol === symbol) &&
      (!source || j.source === source) &&
      (outcome === 'all' || (outcome === 'win' ? Number(j.trade.netPnl) > 0 : Number(j.trade.netPnl) <= 0)) &&
      (plan === 'all' || (plan === 'followed' ? j.journal.followedPlan === true : plan === 'broken' ? j.journal.followedPlan === false : j.journal.followedPlan === null)) &&
      (!text || [j.journal.notes, j.journal.mistakes, j.journal.tags.join(' '), j.trade.entryReason, j.trade.exitNote, j.sourceName, j.session].join(' ').toLowerCase().includes(text)))
    const val = (j: JournalTrade): number | string => sort.key === 'exit' ? j.trade.exitTime : sort.key === 'pnl' ? Number(j.trade.netPnl) : sort.key === 'r' ? Number(j.trade.rMultiple ?? -Infinity) : j.trade.symbol
    return [...rows].sort((a, b) => { const x = val(a), y = val(b); return (x < y ? -1 : x > y ? 1 : 0) * (sort.desc ? -1 : 1) })
  }, [trades.data, symbol, source, outcome, plan, q, sort])

  const summary = useMemo(() => {
    const n = filtered.length
    const wins = filtered.filter(j => Number(j.trade.netPnl) > 0).length
    const net = filtered.reduce((a, j) => a + Number(j.trade.netPnl), 0)
    const rs = filtered.map(j => j.trade.rMultiple).filter((r): r is string => r !== null).map(Number)
    const broken = filtered.filter(j => j.journal.followedPlan === false)
    return { n, wins, net, avgR: rs.length ? rs.reduce((a, b) => a + b, 0) / rs.length : null, broken: broken.length, brokenNet: broken.reduce((a, j) => a + Number(j.trade.netPnl), 0) }
  }, [filtered])

  const sel = filtered.find(j => j.key === selected) ?? (trades.data ?? []).find(j => j.key === selected)
  const th = (key: SortKey, label: string, right = false) => (
    <th className={`cursor-pointer select-none ${right ? 'text-right' : ''}`} onClick={() => setSort(s => ({ key, desc: s.key === key ? !s.desc : true }))}>{label}{sort.key === key ? (sort.desc ? ' ↓' : ' ↑') : ''}</th>
  )
  const exportUrl = `/api/trades.csv?${new URLSearchParams(Object.entries({ symbol, source }).filter(([, v]) => v))}`

  return (
    <div className="h-full flex min-h-0">
      <div className="flex-1 min-w-0 flex flex-col p-2 gap-2">
        <div className="flex items-center gap-2 flex-wrap">
          <select className="field" value={symbol} onChange={e => setSymbol(e.target.value)} aria-label="Filter instrument">
            <option value="">All instruments</option>
            {instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}
          </select>
          <select className="field" value={source} onChange={e => setSource(e.target.value)} aria-label="Filter source">
            <option value="">All sources</option><option value="replay">Market replay</option><option value="backtest">Backtests</option><option value="paper">Paper trading</option><option value="live">Live (manual at broker)</option>
          </select>
          <select className="field" value={outcome} onChange={e => setOutcome(e.target.value as typeof outcome)} aria-label="Filter outcome">
            <option value="all">Wins and losses</option><option value="win">Wins</option><option value="loss">Losses</option>
          </select>
          <select className="field" value={plan} onChange={e => setPlan(e.target.value as typeof plan)} aria-label="Filter plan adherence">
            <option value="all">Any plan adherence</option><option value="followed">Followed plan</option><option value="broken">Broke rules</option><option value="unrated">Not reviewed</option>
          </select>
          <input className="field w-[200px]" placeholder="Search notes, tags, reasons" value={q} onChange={e => setQ(e.target.value)} />
          <div className="flex-1" />
          <a className="btn" href={exportUrl}><Download size={13} />Export CSV</a>
        </div>
        <div className="flex gap-4 px-1 text-[12px]">
          <span>{summary.n} trades</span>
          <span>Win rate <span className="num">{summary.n ? ((summary.wins / summary.n) * 100).toFixed(1) : '-'}%</span></span>
          <span>Net <span className={`num ${signClass(summary.net)}`}>{summary.net.toFixed(2)}</span></span>
          <span>Avg R <span className="num">{summary.avgR?.toFixed(2) ?? '-'}</span></span>
          <span title="Trades marked as not following the strategy rules">Rule breaks <span className="num">{summary.broken}</span> (net <span className={`num ${signClass(summary.brokenNet)}`}>{summary.brokenNet.toFixed(2)}</span>)</span>
        </div>
        <Panel className="flex-1" bodyClass="flex flex-col min-h-0">
          <Tabs value={view} onChange={setView} tabs={[{ id: 'list', label: 'Trades' }, { id: 'calendar', label: 'Calendar' }, { id: 'analysis', label: 'Analysis' }]} />
          <div className="flex-1 min-h-0 overflow-auto">
            {trades.loading && !trades.data ? <Loading /> : trades.error ? <div className="p-2"><ErrorBox message={trades.error} onRetry={trades.reload} /></div>
              : filtered.length === 0 ? <Empty title="No trades match">Trades are recorded automatically from Market Replay and backtests.</Empty>
              : view === 'calendar' ? <Calendar trades={filtered} timeZone={settings.timeZone} />
              : view === 'analysis' ? <Analysis trades={filtered} />
              : (
                <table className="data-table">
                  <thead><tr>{th('exit', 'Closed')}{th('symbol', 'Instrument')}<th>Side</th><th>Lots</th><th>Entry</th><th>Exit</th><th>Held</th><th>Reason</th><th>Session</th>{th('pnl', 'Net P&L', true)}{th('r', 'R', true)}<th>Plan</th><th>Tags</th><th>Source</th></tr></thead>
                  <tbody>
                    {filtered.map(j => {
                      const prec = instruments.find(i => i.symbol === j.trade.symbol)?.pricePrecision ?? 5
                      return (
                        <tr key={j.key} className={`cursor-pointer ${j.key === selected ? 'selected' : ''}`} onClick={() => setSelected(j.key)}>
                          <td className="num">{formatDateTime(j.trade.exitTime, settings.timeZone)}</td>
                          <td>{j.trade.symbol}</td>
                          <td className={j.trade.side === 'BUY' ? 'up' : 'down'}>{j.trade.side}</td>
                          <td className="num">{j.trade.lots}</td>
                          <td className="num">{formatPrice(j.trade.entryPrice, prec)}</td>
                          <td className="num">{formatPrice(j.trade.exitPrice, prec)}</td>
                          <td className="num">{durationLabel(j.trade.exitTime - j.trade.entryTime)}</td>
                          <td>{j.trade.exitReason.replace('_', ' ').toLowerCase()}{j.trade.ambiguous && <span className="warn"> *</span>}</td>
                          <td className="text-muted">{j.session}</td>
                          <td className={`num text-right ${signClass(j.trade.netPnl)}`}>{formatMoney(j.trade.netPnl)}</td>
                          <td className="num text-right">{j.trade.rMultiple ?? '-'}</td>
                          <td>{j.journal.followedPlan === null ? <span className="text-muted">-</span> : j.journal.followedPlan ? 'followed' : <span className="warn">broken</span>}</td>
                          <td className="text-muted">{j.journal.tags.join(', ')}</td>
                          <td className="text-muted max-w-[200px] truncate">{j.sourceName}</td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              )}
          </div>
        </Panel>
      </div>
      {sel && <TradeDetail key={sel.key} j={sel} onClose={() => setSelected(null)} onSaved={trades.reload} />}
    </div>
  )
}

function TradeDetail({ j, onClose, onSaved }: { j: JournalTrade; onClose: () => void; onSaved: () => void }) {
  const { settings, instruments, notify } = useApp()
  const [entry, setEntry] = useState<JournalEntry>(j.journal)
  const [tags, setTags] = useState(j.journal.tags.join(', '))
  const [dirty, setDirty] = useState(false)
  const t = j.trade
  const prec = instruments.find(i => i.symbol === t.symbol)?.pricePrecision ?? 5
  const set = (e: Partial<JournalEntry>) => { setEntry({ ...entry, ...e }); setDirty(true) }
  const save = async () => {
    try {
      await api.saveJournal(j.key, { ...entry, tags: tags.split(',').map(s => s.trim()).filter(Boolean) })
      setDirty(false); onSaved(); notify('Journal entry saved')
    } catch (e) { notify((e as Error).message, 'error') }
  }
  const addShot = (files: FileList | null) => {
    const f = files?.[0]
    if (!f) return
    if (f.size > 2_000_000) { notify('Screenshots are limited to 2 MB', 'error'); return }
    const r = new FileReader()
    r.onload = () => set({ screenshots: [...entry.screenshots, String(r.result)] })
    r.readAsDataURL(f)
  }
  return (
    <aside className="w-[360px] shrink-0 border-l border-line bg-panel flex flex-col min-h-0">
      <header className="flex items-center h-9 px-2.5 border-b border-line">
        <h2 className="font-medium flex-1">{t.symbol} {t.side} #{t.id}</h2>
        <button className="btn btn-ghost btn-icon" aria-label="Close details" onClick={onClose}><X size={14} /></button>
      </header>
      <div className="flex-1 overflow-auto p-2.5 flex flex-col gap-2.5">
        <div>
          <Stat label="Source" value={j.sourceName} />
          <Stat label="Entry" value={`${formatPrice(t.entryPrice, prec)}  ${formatDateTime(t.entryTime, settings.timeZone)}`} />
          <Stat label="Exit" value={`${formatPrice(t.exitPrice, prec)}  ${formatDateTime(t.exitTime, settings.timeZone)}`} />
          <Stat label="Stop / target" value={`${t.stopLoss ?? '-'} / ${t.takeProfit ?? '-'}`} />
          <Stat label="Lots" value={t.lots} />
          <Stat label="Risk at entry" value={formatMoney(t.riskAmount)} />
          <Stat label="Gross P&L" value={formatMoney(t.grossPnl)} className={signClass(t.grossPnl)} />
          <Stat label="Commission / swap" value={`${formatMoney(t.commission)} / ${formatMoney(t.swap)}`} />
          <Stat label="Net P&L" value={formatMoney(t.netPnl)} className={signClass(t.netPnl)} />
          <Stat label="R multiple" value={t.rMultiple ?? '-'} />
          <Stat label="Spread at entry" value={`${t.spreadAtEntry}${t.askSource === 'MODELED_SPREAD' ? ' (modeled)' : ''}`} />
          <Stat label="Session" value={j.session} />
        </div>
        {t.entryReason && <div><div className="label">Entry reason</div><div className="whitespace-pre-wrap">{t.entryReason}</div></div>}
        <div><div className="label">Exit</div><div>{t.exitReason.replace('_', ' ').toLowerCase()}: {t.exitNote}</div>
          {t.ambiguous && <div className="warn mt-1">This exit depended on an intrabar ordering assumption.</div>}
          {t.gapped && <div className="warn mt-1">Price gapped through the stop; the fill was worse than the stop price.</div>}
        </div>
        <div className="flex flex-col gap-1">
          <span className="label" id="plan-q">Did the trade follow the strategy rules?</span>
          <div className="grid grid-cols-3 gap-1" role="group" aria-labelledby="plan-q">
            {([[true, 'Followed'], [false, 'Broke rules'], [null, 'Not reviewed']] as const).map(([v, l]) => (
              <button key={l} aria-pressed={entry.followedPlan === v} className={`btn justify-center ${entry.followedPlan === v ? 'active' : ''}`} onClick={() => set({ followedPlan: v })}>{l}</button>
            ))}
          </div>
        </div>
        <Field label="Notes"><textarea className="field" rows={4} value={entry.notes} onChange={e => set({ notes: e.target.value })} /></Field>
        <Field label="Mistakes"><textarea className="field" rows={2} value={entry.mistakes} onChange={e => set({ mistakes: e.target.value })} /></Field>
        <Field label="Tags (comma separated)"><input className="field" value={tags} onChange={e => { setTags(e.target.value); setDirty(true) }} /></Field>
        <div className="flex flex-col gap-1.5">
          <div className="label">Screenshots</div>
          {entry.screenshots.map((s, i) => (
            <div key={i} className="relative">
              <img src={s} alt={`Screenshot ${i + 1}`} className="w-full border border-line rounded-[3px]" />
              <button className="btn btn-icon absolute top-1 right-1" aria-label="Remove screenshot" onClick={() => set({ screenshots: entry.screenshots.filter((_, k) => k !== i) })}><X size={12} /></button>
            </div>
          ))}
          <label className="btn justify-center cursor-pointer"><ImagePlus size={13} />Attach image<input type="file" accept="image/*" className="hidden" onChange={e => addShot(e.target.files)} /></label>
        </div>
      </div>
      <footer className="p-2.5 border-t border-line"><button className="btn btn-primary w-full justify-center" disabled={!dirty} onClick={save}>Save journal entry</button></footer>
    </aside>
  )
}

function Calendar({ trades, timeZone }: { trades: JournalTrade[]; timeZone: string }) {
  const latest = trades.reduce((m, j) => Math.max(m, j.trade.exitTime), 0)
  const [month, setMonth] = useState(() => formatDate(latest || Date.now(), timeZone).slice(0, 7))
  const byDay = useMemo(() => {
    const m = new Map<string, { net: number; n: number }>()
    for (const j of trades) {
      const d = formatDate(j.trade.exitTime, timeZone)
      const e = m.get(d) ?? { net: 0, n: 0 }
      e.net += Number(j.trade.netPnl); e.n++
      m.set(d, e)
    }
    return m
  }, [trades, timeZone])
  const [y, mo] = month.split('-').map(Number)
  const first = new Date(Date.UTC(y, mo - 1, 1))
  const daysIn = new Date(Date.UTC(y, mo, 0)).getUTCDate()
  const offset = (first.getUTCDay() + 6) % 7
  const cells = Array.from({ length: offset + daysIn }, (_, i) => i < offset ? null : i - offset + 1)
  const shift = (d: number) => { const n = new Date(Date.UTC(y, mo - 1 + d, 1)); setMonth(n.toISOString().slice(0, 7)) }
  const monthNet = [...byDay.entries()].filter(([d]) => d.startsWith(month)).reduce((a, [, v]) => a + v.net, 0)
  return (
    <div className="p-3">
      <div className="flex items-center gap-2 mb-2">
        <button className="btn btn-icon" aria-label="Previous month" onClick={() => shift(-1)}><ChevronLeft size={14} /></button>
        <span className="font-medium w-24 text-center num">{month}</span>
        <button className="btn btn-icon" aria-label="Next month" onClick={() => shift(1)}><ChevronRight size={14} /></button>
        <span className="ml-3">Month net <span className={`num ${signClass(monthNet)}`}>{monthNet.toFixed(2)}</span></span>
        <span className="label ml-2">Days in {timeZone}, by exit time</span>
      </div>
      <div className="grid grid-cols-7 gap-1 max-w-[760px]">
        {['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'].map(d => <div key={d} className="label text-center">{d}</div>)}
        {cells.map((d, i) => {
          if (d === null) return <div key={i} />
          const key = `${month}-${String(d).padStart(2, '0')}`
          const v = byDay.get(key)
          return (
            <div key={i} className={`h-16 border border-line rounded-[3px] p-1 flex flex-col ${v ? (v.net > 0 ? 'bg-up/10' : v.net < 0 ? 'bg-down/10' : '') : ''}`}>
              <span className="label">{d}</span>
              {v && <><span className={`num ${signClass(v.net)}`}>{v.net.toFixed(2)}</span><span className="label">{v.n} trade{v.n > 1 ? 's' : ''}</span></>}
            </div>
          )
        })}
      </div>
    </div>
  )
}

interface Group { label: string; trades: JournalTrade[] }

function GroupTable({ title, groups, note }: { title: string; groups: Group[]; note?: string }) {
  const rows = groups.filter(g => g.trades.length > 0).map(g => {
    const n = g.trades.length
    const net = g.trades.reduce((a, j) => a + Number(j.trade.netPnl), 0)
    const rs = g.trades.map(j => j.trade.rMultiple).filter((r): r is string => r !== null).map(Number)
    return { label: g.label, n, wins: g.trades.filter(j => Number(j.trade.netPnl) > 0).length, net, avgR: rs.length ? rs.reduce((a, b) => a + b, 0) / rs.length : null }
  })
  return (
    <div className="flex flex-col gap-1">
      <div className="section-title">{title}</div>
      {note && <div className="label">{note}</div>}
      <table className="data-table">
        <thead><tr><th>Group</th><th className="text-right">Trades</th><th className="text-right">Win rate</th><th className="text-right">Net</th><th className="text-right">Avg R</th><th className="text-right">Net / trade</th></tr></thead>
        <tbody>
          {rows.length === 0 ? <tr><td colSpan={6} className="text-muted">No trades</td></tr> : rows.map(r => (
            <tr key={r.label}>
              <td>{r.label}</td><td className="num text-right">{r.n}</td>
              <td className="num text-right">{((r.wins / r.n) * 100).toFixed(1)}%</td>
              <td className={`num text-right ${signClass(r.net)}`}>{r.net.toFixed(2)}</td>
              <td className="num text-right">{r.avgR?.toFixed(2) ?? '-'}</td>
              <td className={`num text-right ${signClass(r.net)}`}>{(r.net / r.n).toFixed(2)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

/** Journal breakdowns. Display aggregates of server-computed trade results. */
function Analysis({ trades }: { trades: JournalTrade[] }) {
  const by = (key: (j: JournalTrade) => string[]): Group[] => {
    const m = new Map<string, JournalTrade[]>()
    for (const j of trades) for (const k of key(j)) m.set(k, [...(m.get(k) ?? []), j])
    return [...m.entries()].sort((a, b) => b[1].length - a[1].length).map(([label, t]) => ({ label, trades: t }))
  }
  return (
    <div className="p-3 grid grid-cols-2 gap-4 max-w-[1300px]">
      <GroupTable title="Plan adherence" note="Separates strategy failures (followed the rules and lost) from execution mistakes (broke the rules)."
        groups={[
          { label: 'Followed the rules', trades: trades.filter(j => j.journal.followedPlan === true) },
          { label: 'Broke the rules', trades: trades.filter(j => j.journal.followedPlan === false) },
          { label: 'Not reviewed', trades: trades.filter(j => j.journal.followedPlan === null) },
        ]} />
      <GroupTable title="By tag" groups={by(j => j.journal.tags.length ? j.journal.tags : ['(no tag)'])} />
      <GroupTable title="By session at entry" groups={by(j => [j.session])} />
      <GroupTable title="By exit reason" groups={by(j => [j.trade.exitReason.replace(/_/g, ' ').toLowerCase()])} />
      <GroupTable title="By source" groups={by(j => [j.source === 'replay' ? 'Market replay' : j.source === 'live' ? 'Live (manual)' : j.source === 'paper' ? 'Paper trading' : 'Backtest'])} />
      <GroupTable title="Mistakes recorded" groups={[
        { label: 'With a mistake noted', trades: trades.filter(j => j.journal.mistakes.trim() !== '') },
        { label: 'No mistake noted', trades: trades.filter(j => j.journal.mistakes.trim() === '') },
      ]} />
    </div>
  )
}
