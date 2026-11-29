// Pure helpers for the economic calendar views (unit-tested). Times are epoch ms UTC; only the
// display time zone decides where a day or a week starts on screen.
import { formatDate, zonedLocalToMs } from './format'

const DAY = 86_400_000

/** Local calendar date (yyyy-mm-dd) of [ms] in [timeZone] shifted by [days] whole days. */
function localDate(ms: number, timeZone: string, days = 0): string {
  const [y, m, d] = formatDate(ms, timeZone).split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10)
}

/** [Monday 00:00, next Monday 00:00) of the week containing [anchor], in [timeZone] (DST-aware). */
export function weekBounds(anchor: number, timeZone: string): [number, number] {
  const date = localDate(anchor, timeZone)
  const weekday = (new Date(date + 'T00:00:00Z').getUTCDay() + 6) % 7 // Monday = 0
  const monday = localDate(Date.parse(date + 'T12:00:00Z'), 'UTC', -weekday)
  const next = localDate(Date.parse(monday + 'T12:00:00Z'), 'UTC', 7)
  return [zonedLocalToMs(monday + 'T00:00', timeZone), zonedLocalToMs(next + 'T00:00', timeZone)]
}

/** [00:00, next 00:00) of the day containing [anchor] in [timeZone]. */
export function dayBounds(anchor: number, timeZone: string): [number, number] {
  const date = localDate(anchor, timeZone)
  const next = localDate(Date.parse(date + 'T12:00:00Z'), 'UTC', 1)
  return [zonedLocalToMs(date + 'T00:00', timeZone), zonedLocalToMs(next + 'T00:00', timeZone)]
}

/** "in 2h 05m", "in 3d 4h", "15m ago" relative to [now]. */
export function relativeTime(time: number, now: number): string {
  const diff = time - now
  const m = Math.round(Math.abs(diff) / 60000)
  let s: string
  if (m < 60) s = `${m}m`
  else if (m < 48 * 60) s = `${Math.floor(m / 60)}h ${String(m % 60).padStart(2, '0')}m`
  else s = `${Math.floor(m / 1440)}d ${Math.floor((m % 1440) / 60)}h`
  return diff >= 0 ? `in ${s}` : `${s} ago`
}

/** Groups items by their local day key, keeping order. */
export function groupByDay<T>(items: T[], time: (t: T) => number, timeZone: string): { day: string; items: T[] }[] {
  const out: { day: string; items: T[] }[] = []
  for (const it of items) {
    const day = formatDate(time(it), timeZone)
    if (out.length === 0 || out[out.length - 1].day !== day) out.push({ day, items: [it] })
    else out[out.length - 1].items.push(it)
  }
  return out
}

export const WEEK = 7 * DAY

/** Whether the union of [ranges] (each [from, to)) contains all of [from, to). */
export function coversRange(ranges: { from: number; to: number }[], from: number, to: number): boolean {
  let reached = from
  for (const r of [...ranges].sort((a, b) => a.from - b.from)) {
    if (r.from > reached) break
    reached = Math.max(reached, r.to)
    if (reached >= to) return true
  }
  return reached >= to
}
