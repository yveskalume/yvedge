import { CATEGORY_LABEL, DEFAULT_NEWS_FILTER, EVENT_CATEGORIES, type Impact, type NewsFilterConfig } from '../api'
import { Field } from '../ui'

/** Editor for a news filter (used by backtests and the live scanner). */
export function NewsFilterFields({ value, onChange, idPrefix }: { value: NewsFilterConfig | undefined; onChange: (v: NewsFilterConfig) => void; idPrefix: string }) {
  const v = { ...DEFAULT_NEWS_FILTER, ...value }
  const set = (p: Partial<NewsFilterConfig>) => onChange({ ...v, ...p })
  return (
    <div className="flex flex-col gap-2 py-2">
      <label className="flex items-center gap-2"><input type="checkbox" checked={v.enabled} onChange={e => set({ enabled: e.target.checked })} aria-label={`${idPrefix} news filter`} />Skip new entries around scheduled news</label>
      {v.enabled && <>
        <div className="grid grid-cols-2 gap-2">
          <Field label="Minutes before"><input className="field num" type="number" min={0} max={1440} value={v.minutesBefore} onChange={e => set({ minutesBefore: Number(e.target.value) })} aria-label={`${idPrefix} minutes before news`} /></Field>
          <Field label="Minutes after"><input className="field num" type="number" min={0} max={1440} value={v.minutesAfter} onChange={e => set({ minutesAfter: Number(e.target.value) })} aria-label={`${idPrefix} minutes after news`} /></Field>
          <Field label="Minimum impact">
            <select className="field" value={v.minImpact} onChange={e => set({ minImpact: e.target.value as Impact })}>
              <option value="HIGH">High</option><option value="MEDIUM">Medium and high</option><option value="LOW">All events</option>
            </select>
          </Field>
          <Field label="Currencies" hint="Blank: the instrument's own (XAU/USD uses USD)">
            <input className="field" placeholder="e.g. USD,EUR" value={v.currencies.join(',')}
              onChange={e => set({ currencies: e.target.value.toUpperCase().split(/[\s,]+/).filter(Boolean) })} />
          </Field>
        </div>
        <div>
          <div className="label mb-1">Event types (none ticked: every event at the impact level)</div>
          <div className="flex flex-wrap gap-x-3 gap-y-1">
            {EVENT_CATEGORIES.map(c => (
              <label key={c} className="flex items-center gap-1"><input type="checkbox" checked={v.categories.includes(c)}
                onChange={e => set({ categories: e.target.checked ? [...v.categories, c] : v.categories.filter(x => x !== c) })} />{CATEGORY_LABEL[c]}</label>
            ))}
          </div>
        </div>
        <Field label="Without calendar data for the period">
          <select className="field" value={v.whenUnavailable} onChange={e => set({ whenUnavailable: e.target.value as NewsFilterConfig['whenUnavailable'] })}>
            <option value="ALLOW_AND_FLAG">Take the entry and flag it as not checked</option>
            <option value="SKIP_ENTRY">Skip the entry (conservative)</option>
          </select>
        </Field>
        <div className="label leading-snug">Uses scheduled event times from the Calendar page; released values are never used. Open positions are not closed before news.</div>
      </>}
    </div>
  )
}
