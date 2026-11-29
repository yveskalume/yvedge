import { useMemo, useRef, useState } from 'react'
import { ChevronLeft, ChevronRight, Download, RefreshCw, Trash2, Upload } from 'lucide-react'
import { calendarApi, CATEGORY_LABEL, EVENT_CATEGORIES, type CalendarCoverage, type CalendarImportResult, type EconomicEvent, type EventCategory, type Impact } from '../api'
import { coversRange, dayBounds, groupByDay, relativeTime, weekBounds, WEEK } from '../calendar'
import { formatDate, formatDateTime } from '../format'
import { Empty, ErrorBox, Field, Loading, Notice, Panel, useApp, useAsync, usePersistentState } from '../ui'

const CURRENCIES = ['USD', 'EUR', 'GBP', 'JPY', 'CHF', 'CAD', 'AUD', 'NZD', 'CNY']
const IMPACT_LABEL: Record<Impact, string> = { HIGH: 'High', MEDIUM: 'Medium', LOW: 'Low' }

const timeOnly = (ms: number, tz: string) => formatDateTime(ms, tz).slice(11)
const weekdayLabel = (day: string) => new Date(day + 'T12:00:00Z').toLocaleDateString('en-GB', { weekday: 'long', timeZone: 'UTC' })

export function Calendar() {
  const { settings } = useApp()
  const tz = settings.timeZone
  const [anchor, setAnchor] = useState(() => Date.now())
  const [currencies, setCurrencies] = usePersistentState<string[]>('cal.currencies', [])
  const [minImpact, setMinImpact] = usePersistentState<Impact>('cal.minImpact', 'LOW')
  const [category, setCategory] = usePersistentState<EventCategory | ''>('cal.category', '')
  const [search, setSearch] = useState('')
  const [from, to] = useMemo(() => weekBounds(anchor, tz), [anchor, tz])
  const events = useAsync(() => calendarApi.events(from, to, currencies, minImpact), [from, to, currencies.join(','), minImpact])
  const imports = useAsync(() => calendarApi.imports(), [])
  const now = Date.now()

  const visible = useMemo(() => (events.data ?? []).filter(e =>
    (!category || e.category === category) && (!search || e.title.toLowerCase().includes(search.toLowerCase()))), [events.data, category, search])
  const days = useMemo(() => groupByDay(visible, e => e.time, tz), [visible, tz])
  const reload = () => { events.reload(); imports.reload() }

  // Is this week covered for the selected currencies (or any currency when none is selected)?
  const uncovered = useMemo(() => {
    const list = imports.data ?? []
    const wanted = currencies.length ? currencies : null
    const covering = (c: string | null) => coversRange(list.filter(i => c === null || i.currencies.includes(c)), from, to)
    return wanted ? wanted.filter(c => !covering(c)) : covering(null) ? [] : ['any currency']
  }, [imports.data, currencies, from, to])

  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1500px] mx-auto flex flex-col gap-3">
        <div className="flex items-center gap-2 flex-wrap">
          <button className="btn btn-icon" aria-label="Previous week" onClick={() => setAnchor(a => a - WEEK)}><ChevronLeft size={14} /></button>
          <button className="btn" onClick={() => setAnchor(Date.now())}>This week</button>
          <button className="btn btn-icon" aria-label="Next week" onClick={() => setAnchor(a => a + WEEK)}><ChevronRight size={14} /></button>
          <input className="field num" type="date" aria-label="Go to date" value={formatDate(anchor, tz)}
            onChange={e => { const t = Date.parse(e.target.value + 'T12:00:00Z'); if (!Number.isNaN(t)) setAnchor(t) }} />
          <span className="font-medium num">{formatDate(from, tz)} to {formatDate(to - 1, tz)}</span>
          <span className="label">({tz})</span>
          <div className="flex-1" />
          <div className="flex items-center gap-1 flex-wrap" role="group" aria-label="Currencies">
            {CURRENCIES.map(c => (
              <button key={c} className={`btn h-6! px-1.5! num ${currencies.includes(c) ? 'bg-panel-2 text-fg border-accent' : 'text-muted'}`} aria-pressed={currencies.includes(c)}
                onClick={() => setCurrencies(currencies.includes(c) ? currencies.filter(x => x !== c) : [...currencies, c])}>{c}</button>
            ))}
          </div>
          <select className="field" value={minImpact} onChange={e => setMinImpact(e.target.value as Impact)} aria-label="Minimum impact">
            <option value="LOW">All impacts</option><option value="MEDIUM">Medium and high</option><option value="HIGH">High only</option>
          </select>
          <select className="field" value={category} onChange={e => setCategory(e.target.value as EventCategory | '')} aria-label="Event type">
            <option value="">All types</option>{EVENT_CATEGORIES.map(c => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
          </select>
          <input className="field w-40" placeholder="Search events" value={search} onChange={e => setSearch(e.target.value)} aria-label="Search events" />
        </div>

        <div className="grid grid-cols-[1fr_360px] gap-3 items-start">
          <div className="flex flex-col gap-3 min-w-0">
            {uncovered.length > 0 && !imports.loading && (
              <Notice kind="warn">No calendar data covers this whole week for {uncovered.join(', ')}. The news filter reports such periods as not evaluated instead of assuming there was no news.</Notice>
            )}
            <Panel title={`Events (${visible.length})`} actions={<button className="btn btn-ghost btn-icon" aria-label="Refresh events" onClick={reload}><RefreshCw size={13} /></button>}>
              {events.error ? <div className="p-2"><ErrorBox message={events.error} onRetry={events.reload} /></div>
                : events.loading && !events.data ? <div className="h-40"><Loading /></div>
                : visible.length === 0 ? <div className="h-40"><Empty title="No events for this week">Import a calendar CSV or fetch the weekly export on the right. Events are stored locally.</Empty></div>
                : (
                  <table className="data-table">
                    <thead><tr><th className="w-[70px]">Time</th><th className="w-[50px]">Cur.</th><th className="w-[70px]">Impact</th><th>Event</th><th>Type</th>
                      <th className="text-right">Actual</th><th className="text-right">Forecast</th><th className="text-right">Previous</th><th>Source</th></tr></thead>
                    <tbody>
                      {days.map(d => [
                        <tr key={d.day}><td colSpan={9} className="bg-panel-2 font-medium">{weekdayLabel(d.day)} <span className="num text-muted">{d.day}</span></td></tr>,
                        ...d.items.map((e, i) => <EventRow key={`${d.day}-${i}-${e.time}-${e.currency}-${e.title}`} e={e} tz={tz} now={now} />),
                      ])}
                    </tbody>
                  </table>
                )}
            </Panel>
          </div>
          <div className="flex flex-col gap-3">
            <SessionsPanel />
            <Panel title="Import calendar CSV"><CsvImport onDone={reload} /></Panel>
            <Panel title="Online source"><Providers onDone={reload} /></Panel>
            <Panel title="Coverage">
              <CoverageList imports={imports.data} loading={imports.loading} onChange={reload} />
            </Panel>
          </div>
        </div>
      </div>
    </div>
  )
}

function EventRow({ e, tz, now }: { e: EconomicEvent; tz: string; now: number }) {
  const past = e.time + 60_000 < now
  return (
    <tr className={past ? 'text-muted' : ''}>
      <td className="num">{e.allDay ? 'All day' : timeOnly(e.time, tz)}</td>
      <td className="num font-medium">{e.currency}</td>
      <td className={e.impact === 'HIGH' ? 'warn font-medium' : e.impact === 'LOW' ? 'text-muted' : ''}>{IMPACT_LABEL[e.impact]}</td>
      <td className="whitespace-normal">{e.title}{!e.allDay && !past && Math.abs(e.time - now) < 2 * 86400000 && <span className="label ml-2">{relativeTime(e.time, now)}</span>}</td>
      <td className="text-muted">{CATEGORY_LABEL[e.category]}</td>
      <td className="num text-right">{e.actual ?? ''}</td>
      <td className="num text-right">{e.forecast ?? ''}</td>
      <td className="num text-right">{e.previous ?? ''}</td>
      <td className="text-muted">{e.source}</td>
    </tr>
  )
}

function SessionsPanel() {
  const { settings } = useApp()
  const tz = settings.timeZone
  const [from, to] = useMemo(() => dayBounds(Date.now(), tz), [tz])
  const sessions = useAsync(() => calendarApi.sessions(from, to), [from, to])
  const now = Date.now()
  const span = to - from
  return (
    <Panel title={`Trading sessions, ${formatDate(from, tz)}`}>
      {sessions.error ? <div className="p-2"><ErrorBox message={sessions.error} /></div> : !sessions.data ? <div className="h-24"><Loading /></div> : sessions.data.length === 0
        ? <div className="h-20"><Empty title="No sessions today">Weekend: the major sessions are closed.</Empty></div> : (
          <div className="p-2.5 flex flex-col gap-1.5">
            {sessions.data.map((s, i) => {
              const a = Math.max(s.from, from), b = Math.min(s.to, to)
              const open = now >= s.from && now < s.to
              return (
                <div key={i} className="grid grid-cols-[150px_1fr] items-center gap-2">
                  <div className="truncate" title={`${formatDateTime(s.from, tz)} to ${formatDateTime(s.to, tz)}`}>
                    <span className={open ? 'font-medium' : 'text-muted'}>{s.name}</span>
                    <div className="label num">{timeOnly(s.from, tz)}-{timeOnly(s.to, tz)}{open ? ' · open' : ''}</div>
                  </div>
                  <div className="relative h-2.5 bg-panel-2 rounded-[2px]">
                    <div className={`absolute top-0 h-full rounded-[2px] ${s.name.includes('overlap') ? 'bg-accent' : 'bg-muted/50'}`}
                      style={{ left: `${((a - from) / span) * 100}%`, width: `${((b - a) / span) * 100}%` }} />
                    {now >= from && now < to && <div className="absolute -top-0.5 h-3.5 w-px bg-fg" style={{ left: `${((now - from) / span) * 100}%` }} />}
                  </div>
                </div>
              )
            })}
            <div className="label leading-snug">Asian 09:00-18:00 Tokyo, London 08:00-17:00 London, New York 08:00-17:00 New York, each in its own local time, so daylight saving time moves them. Shown in {tz}.</div>
          </div>
        )}
    </Panel>
  )
}

function CsvImport({ onDone }: { onDone: () => void }) {
  const file = useRef<HTMLInputElement>(null)
  const [name, setName] = useState('')
  const [tz, setTz] = useState('UTC')
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [currencies, setCurrencies] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [result, setResult] = useState<CalendarImportResult | null>(null)
  const run = async () => {
    const f = file.current?.files?.[0]
    if (!f) return
    setBusy(true); setError(null); setResult(null)
    try { setResult(await calendarApi.importCsv(f, { tz, from, to, currencies })); onDone() } catch (e) { setError((e as Error).message) } finally { setBusy(false) }
  }
  return (
    <div className="p-2.5 flex flex-col gap-2">
      <input ref={file} type="file" accept=".csv,.txt" className="text-[12px]" onChange={e => setName(e.target.files?.[0]?.name ?? '')} aria-label="Calendar CSV file" />
      <Field label="Time zone of times without an offset"><input className="field" value={tz} onChange={e => setTz(e.target.value)} aria-label="Calendar time zone" /></Field>
      <div className="grid grid-cols-2 gap-2">
        <Field label="Covers from (UTC date)"><input className="field num" type="date" value={from} onChange={e => setFrom(e.target.value)} aria-label="Calendar covers from" /></Field>
        <Field label="Covers to (inclusive)"><input className="field num" type="date" value={to} onChange={e => setTo(e.target.value)} aria-label="Calendar covers to" /></Field>
      </div>
      <Field label="Currencies covered" hint="Blank: the currencies found in the file"><input className="field" placeholder="USD,EUR" value={currencies} onChange={e => setCurrencies(e.target.value)} /></Field>
      <div className="label leading-snug">Columns: datetime (or date and time), currency, impact (high/medium/low), event; optional actual, forecast, previous, category. Forex Factory style exports are recognised. The covered period and currencies are what the news filter trusts: claim only what the file lists completely.</div>
      {error && <ErrorBox message={error} />}
      {result && (
        <Notice kind={result.errors.length ? 'warn' : 'info'}>
          Imported {result.inserted} event(s){result.duplicates ? `, ${result.duplicates} duplicate(s)` : ''}{result.skipped ? `, ${result.skipped} line(s) skipped` : ''}.
          Covers {formatDate(result.coverage.from, 'UTC')} to {formatDate(result.coverage.to - 1, 'UTC')} UTC for {result.coverage.currencies.join(', ')}.
          {[...result.notes, ...result.errors.slice(0, 5)].map((n, i) => <div key={i}>{n}</div>)}
        </Notice>
      )}
      <button className="btn btn-primary justify-center" disabled={!name || busy} onClick={run}><Upload size={13} />Import calendar</button>
    </div>
  )
}

function Providers({ onDone }: { onDone: () => void }) {
  const { settings, notify } = useApp()
  const providers = useAsync(() => calendarApi.providers(), [])
  const [busy, setBusy] = useState<string | null>(null)
  if (providers.error) return <div className="p-2"><ErrorBox message={providers.error} /></div>
  if (!providers.data) return <div className="h-16"><Loading /></div>
  return (
    <div className="p-2.5 flex flex-col gap-3">
      {providers.data.map(p => (
        <div key={p.id} className="flex flex-col gap-1.5">
          <div className="font-medium">{p.name}</div>
          <div className="label leading-snug">{p.description}</div>
          {p.lastFetch && <div className={p.lastError ? 'down' : 'text-muted'}>Last fetch {formatDateTime(p.lastFetch, settings.timeZone)}: {p.lastError ?? p.lastResult}</div>}
          <label className="flex items-center gap-2"><input type="checkbox" checked={p.autoRefresh}
            onChange={async e => { try { providers.setData(await calendarApi.autoRefresh(p.id, e.target.checked)) } catch (x) { notify((x as Error).message, 'error') } }} />Refresh every 6 hours while the server runs</label>
          <button className="btn justify-center" disabled={busy === p.id} onClick={async () => {
            setBusy(p.id)
            try { const r = await calendarApi.fetch(p.id); notify(`Fetched ${r.inserted} events (${r.coverage.label})`); onDone() } catch (e) { notify((e as Error).message, 'error') }
            finally { setBusy(null); providers.reload() }
          }}><Download size={13} />Fetch this week</button>
        </div>
      ))}
      <div className="label leading-snug">The weekly export has no history, so backtests need calendar CSV files for their period. Nothing is fetched unless you ask or turn on auto-refresh.</div>
    </div>
  )
}

function CoverageList({ imports, loading, onChange }: { imports: CalendarCoverage[] | undefined; loading: boolean; onChange: () => void }) {
  const { settings, notify } = useApp()
  if (loading && !imports) return <div className="h-16"><Loading /></div>
  if (!imports || imports.length === 0) return <div className="h-24"><Empty title="No calendar data">Without coverage, the news filter is reported as not evaluated.</Empty></div>
  return (
    <div className="max-h-[320px] overflow-auto">
      <table className="data-table">
        <thead><tr><th>Period (UTC)</th><th>Currencies</th><th className="text-right">Events</th><th></th></tr></thead>
        <tbody>{imports.map(i => (
          <tr key={i.id} title={`${i.source}: ${i.label}. Imported ${formatDateTime(i.importedAt, settings.timeZone)}. Vouches for ${i.minImpact.toLowerCase()}+ impact events.`}>
            <td className="num whitespace-normal">{formatDate(i.from, 'UTC')} to {formatDate(i.to - 1, 'UTC')}<div className="label truncate max-w-[150px]">{i.label}</div></td>
            <td className="whitespace-normal">{i.currencies.join(' ')}{i.minImpact !== 'LOW' && <div className="label">{i.minImpact.toLowerCase()} only</div>}</td>
            <td className="num text-right">{i.events}</td>
            <td className="text-right"><button className="btn btn-ghost btn-icon" aria-label={`Delete calendar ${i.label}`} onClick={async () => {
              if (!window.confirm(`Delete ${i.label} and its ${i.events} events?`)) return
              try { await calendarApi.deleteImport(i.id); onChange() } catch (e) { notify((e as Error).message, 'error') }
            }}><Trash2 size={12} /></button></td>
          </tr>
        ))}</tbody>
      </table>
    </div>
  )
}
