// Pure formatting helpers (unit-tested). All timestamps are epoch milliseconds in UTC; display
// conversion to the user's time zone happens only here and in the chart time mapping.

export function timeZoneOffsetMinutes(ms: number, timeZone: string): number {
  if (timeZone === 'UTC') return 0
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone, hourCycle: 'h23', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
  }).formatToParts(new Date(ms))
  const get = (t: string) => Number(parts.find(p => p.type === t)?.value)
  const asUtc = Date.UTC(get('year'), get('month') - 1, get('day'), get('hour'), get('minute'), get('second'))
  return Math.round((asUtc - Math.floor(ms / 1000) * 1000) / 60000)
}

/**
 * Lightweight Charts renders timestamps as UTC. To display a time zone, each bar time is shifted
 * by that zone's offset at that instant (so DST transitions are respected).
 */
export function toChartTime(ms: number, timeZone: string): number {
  return Math.floor((ms + timeZoneOffsetMinutes(ms, timeZone) * 60000) / 1000)
}

export function formatDateTime(ms: number, timeZone: string, withSeconds = false): string {
  const d = new Intl.DateTimeFormat('en-CA', {
    timeZone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
    second: withSeconds ? '2-digit' : undefined, hourCycle: 'h23',
  }).format(new Date(ms))
  return d.replace(',', '')
}

export function formatDate(ms: number, timeZone: string): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(ms))
}

/** Formats a decimal string with thousands separators without going through floating point. */
export function formatMoney(value: string | null | undefined, decimals = 2): string {
  if (value === null || value === undefined || value === '') return '-'
  const neg = value.startsWith('-')
  const [int, frac = ''] = (neg ? value.slice(1) : value).split('.')
  const fracPart = decimals > 0 ? '.' + (frac + '0'.repeat(decimals)).slice(0, decimals) : ''
  const grouped = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  return (neg && /[1-9]/.test(int + frac.slice(0, decimals)) ? '-' : '') + grouped + fracPart
}

export function formatPrice(value: number | string | null | undefined, precision: number): string {
  if (value === null || value === undefined || value === '') return '-'
  const n = typeof value === 'string' ? Number(value) : value
  return Number.isFinite(n) ? n.toFixed(precision) : '-'
}

export function signClass(value: string | number | null | undefined): string {
  if (value === null || value === undefined) return ''
  const n = typeof value === 'string' ? Number(value) : value
  return n > 0 ? 'up' : n < 0 ? 'down' : ''
}

/** Parses a user-entered decimal; returns null for empty or invalid input. */
export function parseDecimal(input: string): string | null {
  const s = input.trim().replace(',', '.')
  return /^-?\d+(\.\d+)?$/.test(s) ? s : null
}

export function durationLabel(ms: number): string {
  const m = Math.round(ms / 60000)
  if (m < 60) return `${m}m`
  const h = Math.floor(m / 60)
  if (h < 48) return `${h}h ${m % 60}m`
  return `${Math.floor(h / 24)}d ${h % 24}h`
}

/** Midnight UTC of a yyyy-mm-dd string, or NaN. */
export function utcDateToMs(date: string): number {
  return /^\d{4}-\d{2}-\d{2}$/.test(date) ? Date.parse(date + 'T00:00:00Z') : NaN
}

/** Interprets "yyyy-mm-ddThh:mm" as a wall-clock time in [timeZone] and returns UTC ms. */
export function zonedLocalToMs(local: string, timeZone: string): number {
  const guess = Date.parse(local + ':00Z')
  if (Number.isNaN(guess)) return NaN
  const off1 = timeZoneOffsetMinutes(guess, timeZone)
  const first = guess - off1 * 60000
  const off2 = timeZoneOffsetMinutes(first, timeZone)
  return guess - off2 * 60000
}
