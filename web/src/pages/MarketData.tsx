import { useEffect, useRef, useState } from 'react'
import { Download, RefreshCw, Upload, X } from 'lucide-react'
import { api, type ImportJob } from '../api'
import { formatDateTime } from '../format'
import { Empty, ErrorBox, Field, Loading, Notice, Panel, Stat, useApp, useAsync } from '../ui'

export function MarketData() {
  const { instruments, settings } = useApp()
  const [symbol, setSymbol] = useState(instruments[0]?.symbol ?? 'EURUSD')
  const jobs = useAsync(() => api.imports(), [])
  const coverage = useAsync(() => api.coverage(symbol), [symbol])
  const running = (jobs.data ?? []).some(j => j.status === 'RUNNING')

  const reloadJobs = jobs.reload, reloadCoverage = coverage.reload
  useEffect(() => {
    if (!running) return
    const t = setInterval(() => { reloadJobs(); reloadCoverage() }, 1000)
    return () => clearInterval(t)
  }, [running, reloadJobs, reloadCoverage])

  const onJob = () => { jobs.reload(); setTimeout(() => coverage.reload(), 500) }

  return (
    <div className="h-full overflow-auto p-3">
      <div className="max-w-[1200px] mx-auto flex flex-col gap-3">
        <div className="flex items-center gap-2">
          <span className="label">Instrument</span>
          <select className="field font-medium" value={symbol} onChange={e => setSymbol(e.target.value)} aria-label="Data instrument">
            {instruments.map(i => <option key={i.symbol} value={i.symbol}>{i.displayName}</option>)}
          </select>
        </div>
        <div className="grid grid-cols-3 gap-3">
          <Panel title={`Local data: ${symbol}`}>
            {coverage.loading && !coverage.data ? <div className="h-32"><Loading /></div> : coverage.error ? <div className="p-2"><ErrorBox message={coverage.error} /></div> : (() => {
              const c = coverage.data!.coverage
              return (
                <div className="px-2.5 py-1.5">
                  <Stat label="M1 bars stored" value={c.bars.toLocaleString()} />
                  <Stat label="First bar" value={c.first ? formatDateTime(c.first, settings.timeZone) : '-'} />
                  <Stat label="Last bar" value={c.last ? formatDateTime(c.last, settings.timeZone) : '-'} />
                  <Stat label="Bars with ask prices" value={c.bars ? `${((c.withAsk / c.bars) * 100).toFixed(1)}%` : '-'} />
                  <Stat label="Sources" value={c.sources.join(', ') || '-'} />
                  <Stat label="Unexpected gaps (5+ min)" value={coverage.data!.missingGapCount} className={coverage.data!.missingGapCount ? 'warn' : ''} />
                </div>
              )
            })()}
          </Panel>
          <Panel title="Download from Dukascopy"><DownloadForm symbol={symbol} lastBar={coverage.data?.coverage.last ?? null} onStarted={onJob} /></Panel>
          <Panel title="Import CSV (M1)"><CsvForm symbol={symbol} onStarted={onJob} /></Panel>
        </div>
        <Panel title="Import jobs" actions={<button className="btn btn-ghost btn-icon" aria-label="Refresh jobs" onClick={jobs.reload}><RefreshCw size={13} /></button>}>
          {(jobs.data ?? []).length === 0 ? <div className="h-24"><Empty title="No imports in this server session" /></div> : (
            <table className="data-table">
              <thead><tr><th>Started</th><th>Job</th><th>Status</th><th>Progress</th><th className="text-right">Inserted</th><th className="text-right">Duplicates</th><th className="text-right">Skipped</th><th>Messages</th><th></th></tr></thead>
              <tbody>{jobs.data!.map(j => <JobRow key={j.id} job={j} onChange={onJob} />)}</tbody>
            </table>
          )}
        </Panel>
        <Panel title="Largest gaps outside the weekend closure">
          {(coverage.data?.gaps ?? []).length === 0 ? <div className="h-20"><Empty title="No unexpected gaps detected" /></div> : (
            <div className="max-h-[260px] overflow-auto">
              <table className="data-table">
                <thead><tr><th>Last bar before</th><th>First bar after</th><th className="text-right">Missing minutes</th></tr></thead>
                <tbody>{coverage.data!.gaps.map((g, i) => (
                  <tr key={i}><td className="num">{formatDateTime(g.after, settings.timeZone)}</td><td className="num">{formatDateTime(g.before, settings.timeZone)}</td><td className="num text-right">{g.missingMinutes.toLocaleString()}</td></tr>
                ))}</tbody>
              </table>
            </div>
          )}
          <div className="p-2"><Notice>Gaps are detected heuristically. Exchange holidays and the daily gold break also show up here; check them before treating them as missing data.</Notice></div>
        </Panel>
      </div>
    </div>
  )
}

function DownloadForm({ symbol, lastBar, onStarted }: { symbol: string; lastBar: number | null; onStarted: () => void }) {
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [refresh, setRefresh] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const days = from && to ? Math.round((Date.parse(to) - Date.parse(from)) / 86400000) + 1 : 0
  const start = async () => {
    setError(null)
    try { await api.download(symbol, from, to, refresh); onStarted() } catch (e) { setError((e as Error).message) }
  }
  return (
    <div className="p-2.5 flex flex-col gap-2">
      <div className="grid grid-cols-2 gap-2">
        <Field label="From (UTC date)"><input className="field num" type="date" value={from} onChange={e => setFrom(e.target.value)} aria-label="Download from" /></Field>
        <Field label="To (UTC date)"><input className="field num" type="date" value={to} onChange={e => setTo(e.target.value)} aria-label="Download to" /></Field>
      </div>
      <label className="flex items-center gap-2"><input type="checkbox" checked={refresh} onChange={e => setRefresh(e.target.checked)} /> Re-download days already cached</label>
      <div className="label">{days > 0 ? `${days} day(s), about ${days * 2} requests. Bid and ask M1 candles are downloaded one day at a time.` : 'Choose a date range. Only the range you select is downloaded.'}</div>
      {error && <ErrorBox message={error} />}
      <button className="btn btn-primary justify-center" disabled={days <= 0} onClick={start}><Download size={13} />Download</button>
      {lastBar !== null && (
        <button className="btn justify-center" title="Downloads from the day of the last stored bar up to yesterday (UTC); cached days are skipped"
          onClick={async () => {
            setError(null)
            const yesterday = new Date(Date.now() - 86400000).toISOString().slice(0, 10)
            try { await api.download(symbol, new Date(lastBar).toISOString().slice(0, 10), yesterday); onStarted() } catch (e) { setError((e as Error).message) }
          }}>
          <RefreshCw size={13} />Update from {new Date(lastBar).toISOString().slice(0, 10)} to yesterday
        </button>
      )}
      <div className="label leading-snug">Free public feed; use is subject to Dukascopy's terms. See doc/DATA_SOURCES.md.</div>
    </div>
  )
}

function CsvForm({ symbol, onStarted }: { symbol: string; onStarted: () => void }) {
  const file = useRef<HTMLInputElement>(null)
  const [tz, setTz] = useState('UTC')
  const [error, setError] = useState<string | null>(null)
  const [name, setName] = useState('')
  const start = async () => {
    const f = file.current?.files?.[0]
    if (!f) return
    setError(null)
    try { await api.importCsv(symbol, f, tz); onStarted() } catch (e) { setError((e as Error).message) }
  }
  return (
    <div className="p-2.5 flex flex-col gap-2">
      <input ref={file} type="file" accept=".csv,.txt" className="text-[12px]" onChange={e => setName(e.target.files?.[0]?.name ?? '')} aria-label="CSV file" />
      <Field label="Time zone of timestamps without an offset"><input className="field" value={tz} onChange={e => setTz(e.target.value)} /></Field>
      <div className="label leading-snug">Columns: time, open, high, low, close[, volume]; optional ask_open, ask_high, ask_low, ask_close. MetaTrader (date, time, ...) and Dukascopy exports are recognised. Existing minutes are kept and counted as duplicates.</div>
      {error && <ErrorBox message={error} />}
      <button className="btn btn-primary justify-center" disabled={!name} onClick={start}><Upload size={13} />Import</button>
    </div>
  )
}

function JobRow({ job, onChange }: { job: ImportJob; onChange: () => void }) {
  const { settings } = useApp()
  const pct = job.total ? Math.round((job.done / job.total) * 100) : 0
  return (
    <tr>
      <td className="num">{formatDateTime(job.startedAt, settings.timeZone)}</td>
      <td>{job.description}</td>
      <td className={job.status === 'FAILED' ? 'down' : job.status === 'COMPLETED' ? 'up' : job.status === 'CANCELLED' ? 'warn' : ''}>{job.status.toLowerCase()}</td>
      <td>
        <div className="flex items-center gap-2">
          <div className="w-24 h-1.5 bg-panel-2 rounded"><div className="h-full bg-accent rounded" style={{ width: `${pct}%` }} /></div>
          <span className="num text-muted">{job.done}/{job.total}</span>
        </div>
      </td>
      <td className="num text-right">{job.inserted.toLocaleString()}</td>
      <td className="num text-right">{job.duplicates.toLocaleString()}</td>
      <td className="num text-right">{job.skipped.toLocaleString()}</td>
      <td className="whitespace-normal max-w-[380px] text-muted">{job.messages.slice(-3).join(' · ')}</td>
      <td className="text-right">
        {job.status === 'RUNNING'
          ? <button className="btn" onClick={async () => { await api.cancelImport(job.id); onChange() }}><X size={12} />Cancel</button>
          : job.status !== 'COMPLETED' && <button className="btn" onClick={async () => { await api.retryImport(job.id); onChange() }}><RefreshCw size={12} />Retry</button>}
      </td>
    </tr>
  )
}
