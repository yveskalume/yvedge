import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react'
import { AlertTriangle, ChevronDown, ChevronRight, Info, Loader2, X } from 'lucide-react'
import type { IndicatorMetadata, Instrument } from './api'

export interface AppSettings { timeZone: string; theme: 'light' | 'dark' }

export interface AppContextValue {
  instruments: Instrument[]
  indicators: IndicatorMetadata[]
  settings: AppSettings
  updateSettings: (s: Partial<AppSettings>) => void
  reloadInstruments: () => void
  notify: (message: string, kind?: 'info' | 'error') => void
}

export const AppCtx = createContext<AppContextValue | null>(null)
export function useApp(): AppContextValue {
  const v = useContext(AppCtx)
  if (!v) throw new Error('AppCtx missing')
  return v
}

export function useInstrument(symbol: string): Instrument | undefined {
  return useApp().instruments.find(i => i.symbol === symbol)
}

/** Runs an async loader, exposing data / error / loading and a reload function. */
export function useAsync<T>(load: () => Promise<T>, deps: unknown[]): { data: T | undefined; error: string | null; loading: boolean; reload: () => void; setData: (t: T) => void } {
  const [data, setData] = useState<T>()
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [tick, setTick] = useState(0)
  useEffect(() => {
    let alive = true
    setLoading(true)
    load().then(d => { if (alive) { setData(d); setError(null) } }, e => { if (alive) setError(e.message ?? String(e)) }).finally(() => { if (alive) setLoading(false) })
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick])
  const reload = useCallback(() => setTick(t => t + 1), [])
  return { data, error, loading, reload, setData }
}

export function usePersistentState<T>(key: string, initial: T): [T, (v: T | ((p: T) => T)) => void] {
  const [v, setV] = useState<T>(() => {
    try { const s = localStorage.getItem('yvedge.' + key); return s ? JSON.parse(s) as T : initial } catch { return initial }
  })
  const set = useCallback((x: T | ((p: T) => T)) => {
    setV(prev => {
      const next = typeof x === 'function' ? (x as (p: T) => T)(prev) : x
      try { localStorage.setItem('yvedge.' + key, JSON.stringify(next)) } catch { /* storage unavailable */ }
      return next
    })
  }, [key])
  return [v, set]
}

export function Panel({ title, actions, children, className = '', bodyClass = '', collapsible, defaultOpen = true }: {
  title?: ReactNode; actions?: ReactNode; children: ReactNode; className?: string; bodyClass?: string; collapsible?: boolean; defaultOpen?: boolean
}) {
  const [open, setOpen] = useState(defaultOpen)
  return (
    <section className={`bg-panel border border-line rounded-[3px] flex flex-col min-h-0 ${className}`}>
      {title !== undefined && (
        <header className="flex items-center gap-2 px-2.5 h-8 border-b border-line shrink-0">
          {collapsible && (
            <button className="btn btn-ghost btn-icon h-5! w-5!" onClick={() => setOpen(!open)} aria-label={open ? 'Collapse' : 'Expand'} aria-expanded={open}>
              {open ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
            </button>
          )}
          <h2 className={`section-title flex-1 truncate ${collapsible ? 'cursor-pointer select-none' : ''}`} onClick={collapsible ? () => setOpen(!open) : undefined}>{title}</h2>
          {actions}
        </header>
      )}
      {open && <div className={`min-h-0 flex-1 ${bodyClass}`}>{children}</div>}
    </section>
  )
}

export function Tabs<T extends string>({ tabs, value, onChange, right }: { tabs: { id: T; label: ReactNode }[]; value: T; onChange: (t: T) => void; right?: ReactNode }) {
  return (
    <div className="flex items-center border-b border-line px-1 h-8 shrink-0 gap-0.5">
      {tabs.map(t => (
        <button key={t.id} onClick={() => onChange(t.id)}
          className={`px-2.5 h-8 text-[12px] border-b-2 -mb-px ${value === t.id ? 'border-accent text-fg' : 'border-transparent text-muted hover:text-fg'}`}>
          {t.label}
        </button>
      ))}
      <div className="flex-1" />
      {right}
    </div>
  )
}

export function Empty({ title, children, icon }: { title: string; children?: ReactNode; icon?: ReactNode }) {
  return (
    <div className="h-full w-full flex flex-col items-center justify-center text-center gap-2 p-6 text-muted">
      {icon ?? <Info size={18} />}
      <div className="text-fg font-medium">{title}</div>
      {children && <div className="max-w-md leading-relaxed">{children}</div>}
    </div>
  )
}

export function Loading({ label = 'Loading' }: { label?: string }) {
  return <div className="h-full w-full flex items-center justify-center gap-2 text-muted"><Loader2 size={14} className="animate-spin" />{label}</div>
}

export function ErrorBox({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return (
    <div className="flex items-start gap-2 p-2.5 border border-down/40 bg-down/5 rounded-[3px] text-[12px]">
      <AlertTriangle size={14} className="down shrink-0 mt-0.5" />
      <div className="flex-1">{message}</div>
      {onRetry && <button className="btn" onClick={onRetry}>Retry</button>}
    </div>
  )
}

export function Notice({ children, kind = 'info' }: { children: ReactNode; kind?: 'info' | 'warn' }) {
  return (
    <div className={`flex items-start gap-2 p-2 rounded-[3px] text-[12px] border ${kind === 'warn' ? 'border-warn/40 bg-warn/5' : 'border-line bg-panel-2'}`}>
      {kind === 'warn' ? <AlertTriangle size={13} className="warn shrink-0 mt-0.5" /> : <Info size={13} className="text-muted shrink-0 mt-0.5" />}
      <div className="flex-1 leading-relaxed">{children}</div>
    </div>
  )
}

export function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: ReactNode }) {
  return (
    <label className="flex flex-col gap-1 min-w-0">
      <span className="label">{label}</span>
      {children}
      {hint && <span className="label">{hint}</span>}
    </label>
  )
}

export function Stat({ label, value, className = '', title }: { label: string; value: ReactNode; className?: string; title?: string }) {
  return (
    <div className="flex items-baseline justify-between gap-3 py-[3px]" title={title}>
      <span className="label">{label}</span>
      <span className={`num text-right ${className}`}>{value}</span>
    </div>
  )
}

export function Modal({ title, onClose, children, width = 520 }: { title: string; onClose: () => void; children: ReactNode; width?: number }) {
  const ref = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', k)
    return () => window.removeEventListener('keydown', k)
  }, [onClose])
  return (
    <div className="fixed inset-0 z-50 bg-black/40 flex items-start justify-center pt-[10vh]" onMouseDown={e => { if (e.target === e.currentTarget) onClose() }}>
      <div ref={ref} className="bg-panel border border-line rounded-[3px] shadow-xl max-h-[80vh] flex flex-col" style={{ width }}>
        <header className="flex items-center h-9 px-3 border-b border-line">
          <h2 className="font-medium flex-1">{title}</h2>
          <button className="btn btn-ghost btn-icon" onClick={onClose} aria-label="Close"><X size={14} /></button>
        </header>
        <div className="p-3 overflow-auto">{children}</div>
      </div>
    </div>
  )
}

/** Horizontal or vertical drag handle that resizes the adjacent panel. Size is persisted. */
export function useResizable(key: string, initial: number, min: number, max: number, axis: 'x' | 'y', invert = false) {
  const [size, setSize] = usePersistentState(`size.${key}`, initial)
  const onMouseDown = (e: React.MouseEvent) => {
    e.preventDefault()
    const start = axis === 'x' ? e.clientX : e.clientY
    const startSize = size
    const move = (ev: MouseEvent) => {
      const d = (axis === 'x' ? ev.clientX : ev.clientY) - start
      setSize(Math.max(min, Math.min(max, startSize + (invert ? -d : d))))
    }
    const up = () => { window.removeEventListener('mousemove', move); window.removeEventListener('mouseup', up) }
    window.addEventListener('mousemove', move)
    window.addEventListener('mouseup', up)
  }
  const handle = (
    <div onMouseDown={onMouseDown} role="separator"
      className={axis === 'x' ? 'w-1 cursor-col-resize hover:bg-accent/40 shrink-0' : 'h-1 cursor-row-resize hover:bg-accent/40 shrink-0'} />
  )
  return { size, handle }
}
