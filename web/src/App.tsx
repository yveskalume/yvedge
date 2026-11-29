import { useCallback, useEffect, useMemo, useState } from 'react'
import { BookOpen, CalendarDays, Database, FlaskConical, History, LayoutDashboard, Settings as SettingsIcon, Workflow, Moon, Sun, X, WifiOff, Radio, Wallet } from 'lucide-react'
import { api, liveApi, type IndicatorMetadata, type Instrument } from './api'
import { AppCtx, type AppSettings, Loading, usePersistentState } from './ui'
import { Workspace } from './pages/Workspace'
import { Replay } from './pages/Replay'
import { MarketData } from './pages/MarketData'
import { Journal } from './pages/Journal'
import { Settings } from './pages/Settings'
import { Strategies } from './pages/Strategies'
import { Backtesting } from './pages/Backtesting'
import { Live } from './pages/Live'
import { Paper } from './pages/Paper'
import { Calendar } from './pages/Calendar'

const PAGES = [
  { id: 'workspace', label: 'Workspace', icon: LayoutDashboard },
  { id: 'replay', label: 'Market Replay', icon: History },
  { id: 'strategies', label: 'Strategies', icon: Workflow },
  { id: 'backtest', label: 'Backtesting', icon: FlaskConical },
  { id: 'live', label: 'Live', icon: Radio },
  { id: 'paper', label: 'Paper Trading', icon: Wallet },
  { id: 'journal', label: 'Trading Journal', icon: BookOpen },
  { id: 'data', label: 'Market Data', icon: Database },
  { id: 'calendar', label: 'Calendar', icon: CalendarDays },
  { id: 'settings', label: 'Settings', icon: SettingsIcon },
] as const
type PageId = typeof PAGES[number]['id']
/** Page id from the hash, ignoring any query (e.g. #/live?oauth=ok). */
const pageFromHash = () => PAGES.find(p => location.hash.split('?')[0] === '#/' + p.id)?.id

interface Toast { id: number; message: string; kind: 'info' | 'error' }

export function App() {
  const [page, setPage] = useState<PageId>(() => pageFromHash() ?? 'workspace')
  const [instruments, setInstruments] = useState<Instrument[] | null>(null)
  const [indicators, setIndicators] = useState<IndicatorMetadata[]>([])
  const [offline, setOffline] = useState(false)
  const [settings, setSettings] = usePersistentState<AppSettings>('settings', { timeZone: 'UTC', theme: 'dark' })
  const [toasts, setToasts] = useState<Toast[]>([])

  const loadInstruments = useCallback(() => {
    api.instruments().then(i => { setInstruments(i); setOffline(false) }, () => setOffline(true))
  }, [])
  useEffect(() => {
    loadInstruments()
    api.indicators().then(setIndicators, () => setOffline(true))
    api.settings().then(s => {
      const remote = s.display as Partial<AppSettings> | undefined
      if (remote) setSettings(prev => ({ ...prev, ...remote }))
    }, () => { /* offline banner handles it */ })
  }, [loadInstruments, setSettings])

  useEffect(() => {
    if (!offline) return
    const t = setInterval(loadInstruments, 3000)
    return () => clearInterval(t)
  }, [offline, loadInstruments])

  useEffect(() => { document.documentElement.dataset.theme = settings.theme }, [settings.theme])
  useEffect(() => { if (location.hash.split('?')[0] !== '#/' + page) location.hash = '/' + page }, [page])
  useEffect(() => {
    const onHash = () => { const p = pageFromHash(); if (p) setPage(p) }
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement
      if (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || e.metaKey || e.ctrlKey || e.altKey) return
      const n = e.key === '0' ? 10 : Number(e.key)
      if (n >= 1 && n <= PAGES.length) setPage(PAGES[n - 1].id)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const notify = useCallback((message: string, kind: 'info' | 'error' = 'info') => {
    const id = Date.now() + Math.random()
    setToasts(t => [...t.slice(-3), { id, message, kind }])
    setTimeout(() => setToasts(t => t.filter(x => x.id !== id)), kind === 'error' ? 7000 : 3500)
  }, [])

  // App-wide live notifications: toasts always, desktop notifications when enabled on the Live page.
  useEffect(() => {
    if (!instruments) return
    let last: number | null = null
    let alive = true
    const poll = () => liveApi.notifications(last ?? 0).then(list => {
      if (!alive || list.length === 0) { if (last === null) last = 0; return }
      const max = Math.max(...list.map(n => n.id))
      if (last !== null) {
        const fresh = list.filter(n => n.id > last!).sort((a, b) => a.id - b.id)
        let desktop = false
        try { desktop = JSON.parse(localStorage.getItem('yvedge.notify.desktop') ?? 'false') === true } catch { /* default off */ }
        for (const n of fresh) {
          notify(`${n.title}. ${n.body}`, n.kind === 'CONNECTION' ? 'error' : 'info')
          if (desktop && typeof Notification !== 'undefined' && Notification.permission === 'granted') {
            try { new Notification(n.title, { body: n.body, tag: `yvedge-${n.id}` }) } catch { /* not allowed in this context */ }
          }
        }
      }
      last = Math.max(last ?? 0, max)
    }, () => undefined)
    poll()
    const t = setInterval(poll, 3000)
    return () => { alive = false; clearInterval(t) }
  }, [instruments !== null, notify]) // eslint-disable-line react-hooks/exhaustive-deps

  const updateSettings = useCallback((s: Partial<AppSettings>) => {
    setSettings(prev => {
      const next = { ...prev, ...s }
      api.saveSetting('display', next).catch(() => { /* kept locally */ })
      return next
    })
  }, [setSettings])

  const ctx = useMemo(() => instruments && ({ instruments, indicators, settings, updateSettings, reloadInstruments: loadInstruments, notify }),
    [instruments, indicators, settings, updateSettings, loadInstruments, notify])

  return (
    <div className="h-full flex">
      <nav className="w-[184px] shrink-0 bg-panel border-r border-line flex flex-col" aria-label="Primary">
        <div className="h-10 flex items-center px-3 gap-2 border-b border-line">
          <svg width="16" height="16" viewBox="0 0 16 16" aria-hidden><rect width="16" height="16" rx="3" fill="var(--panel-2)" stroke="var(--border)" /><path d="M3 11l3-4 3 2 4-6" stroke="var(--accent)" strokeWidth="1.6" fill="none" /></svg>
          <span className="font-semibold tracking-tight">YvEdge</span>
          <span className="label ml-auto">research</span>
        </div>
        <div className="flex flex-col gap-0.5 p-1.5 flex-1">
          {PAGES.map((p, i) => {
            const Icon = p.icon
            return (
              <button key={p.id} onClick={() => setPage(p.id)} title={`${p.label} (${(i + 1) % 10})`}
                className={`flex items-center gap-2.5 h-8 px-2.5 rounded-[3px] text-left ${page === p.id ? 'bg-panel-2 text-fg' : 'text-muted hover:text-fg hover:bg-panel-2'}`}>
                <Icon size={15} />{p.label}
              </button>
            )
          })}
        </div>
        <div className="p-2 border-t border-line flex items-center gap-2">
          <button className="btn btn-ghost btn-icon" title="Toggle theme" aria-label="Toggle theme" onClick={() => updateSettings({ theme: settings.theme === 'dark' ? 'light' : 'dark' })}>
            {settings.theme === 'dark' ? <Sun size={14} /> : <Moon size={14} />}
          </button>
          <span className="label truncate" title="Display time zone">{settings.timeZone}</span>
        </div>
      </nav>
      <main className="flex-1 min-w-0 flex flex-col">
        {offline && (
          <div className="h-8 flex items-center gap-2 px-3 bg-warn/10 border-b border-warn/40 text-[12px]">
            <WifiOff size={13} className="warn" />The local server is not reachable. Start it with <code className="num">./gradlew :server:run</code>; reconnecting automatically.
          </div>
        )}
        <div className="flex-1 min-h-0">
          {!ctx ? <Loading label={offline ? 'Waiting for the local server' : 'Loading'} /> : (
            <AppCtx.Provider value={ctx}>
              {page === 'workspace' && <Workspace navigate={p => setPage(p as PageId)} />}
              {page === 'replay' && <Replay />}
              {page === 'strategies' && <Strategies navigate={p => setPage(p as PageId)} />}
              {page === 'backtest' && <Backtesting />}
              {page === 'live' && <Live />}
              {page === 'paper' && <Paper />}
              {page === 'journal' && <Journal />}
              {page === 'data' && <MarketData />}
              {page === 'calendar' && <Calendar />}
              {page === 'settings' && <Settings />}
            </AppCtx.Provider>
          )}
        </div>
      </main>
      <div className="fixed right-3 bottom-3 flex flex-col gap-1.5 z-50 w-[340px]" role="status" aria-live="polite">
        {toasts.map(t => (
          <div key={t.id} className={`flex items-start gap-2 p-2.5 rounded-[3px] border bg-panel shadow-lg ${t.kind === 'error' ? 'border-down/60' : 'border-line'}`}>
            <span className={`flex-1 ${t.kind === 'error' ? 'down' : ''}`}>{t.message}</span>
            <button className="btn btn-ghost btn-icon h-5! w-5!" aria-label="Dismiss" onClick={() => setToasts(x => x.filter(y => y.id !== t.id))}><X size={12} /></button>
          </div>
        ))}
      </div>
    </div>
  )
}
