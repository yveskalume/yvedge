import type { IChartApi, ISeriesApi, ISeriesPrimitive, IPrimitivePaneView, IPrimitivePaneRenderer, SeriesAttachedParameter, Time, Logical, SeriesType } from 'lightweight-charts'
import type { CanvasRenderingTarget2D } from 'fancy-canvas'
import type { Drawing, DrawingPoint, DrawingKind } from '../api'

export const FIB_LEVELS = [0, 0.236, 0.382, 0.5, 0.618, 0.786, 1]
/** Number of points each tool needs. */
export const TOOL_POINTS: Record<DrawingKind, number> = { hline: 1, vline: 1, text: 1, trend: 2, rect: 2, zone: 2, fib: 2, long: 2, short: 2 }
/** Reward multiple used by the long/short measurement tools. */
export const MEASURE_RR = 2

export interface TimeMapper {
  /** Fractional logical index for a UTC ms timestamp (interpolated/extrapolated). */
  toLogical(ms: number): number | null
}

/** Binary search over bar open times (ascending) giving a fractional bar index. */
export function makeTimeMapper(times: number[], barMillis: number): TimeMapper {
  return {
    toLogical(ms: number) {
      const n = times.length
      if (n === 0) return null
      if (ms <= times[0]) return (ms - times[0]) / barMillis
      if (ms >= times[n - 1]) return n - 1 + (ms - times[n - 1]) / barMillis
      let lo = 0, hi = n - 1
      while (hi - lo > 1) {
        const mid = (lo + hi) >> 1
        if (times[mid] <= ms) lo = mid; else hi = mid
      }
      const span = times[hi] - times[lo]
      return lo + Math.min(1, (ms - times[lo]) / Math.min(span, barMillis))
    },
  }
}

interface Colors { line: string; text: string; up: string; down: string; accent: string; panel: string }

function cssColors(): Colors {
  const s = getComputedStyle(document.documentElement)
  const v = (n: string) => s.getPropertyValue(n).trim()
  return { line: v('--muted'), text: v('--text'), up: v('--up'), down: v('--down'), accent: v('--accent'), panel: v('--panel') }
}

interface Projected { x: (p: DrawingPoint) => number | null; y: (price: number) => number | null }

/**
 * Renders user drawings on top of the price pane. Drawings are stored in UTC time + price so
 * they stay anchored when switching timeframes.
 */
export class DrawingsPrimitive implements ISeriesPrimitive<Time> {
  private chart: IChartApi | null = null
  private series: ISeriesApi<SeriesType> | null = null
  private requestUpdate: (() => void) | null = null
  private drawings: Drawing[] = []
  private preview: Drawing | null = null
  private mapper: TimeMapper = makeTimeMapper([], 60000)
  private precision = 5
  private pipSize = 0.0001

  attached(param: SeriesAttachedParameter<Time>) {
    this.chart = param.chart as IChartApi
    this.series = param.series as ISeriesApi<SeriesType>
    this.requestUpdate = param.requestUpdate
  }
  detached() { this.chart = null; this.series = null; this.requestUpdate = null }

  private overlays: Drawing[] = []
  set(drawings: Drawing[], preview: Drawing | null) { this.drawings = drawings; this.preview = preview; this.requestUpdate?.() }
  /** Indicator-generated shapes (structure levels, zones); drawn below user drawings and never hit-tested. */
  setOverlays(shapes: Drawing[]) { this.overlays = shapes; this.requestUpdate?.() }
  setMapper(mapper: TimeMapper, precision: number, pipSize: number) { this.mapper = mapper; this.precision = precision; this.pipSize = pipSize; this.requestUpdate?.() }

  private projector(): Projected | null {
    const chart = this.chart, series = this.series
    if (!chart || !series) return null
    const ts = chart.timeScale()
    return {
      x: p => { const l = this.mapper.toLogical(p.time); return l === null ? null : ts.logicalToCoordinate(l as Logical) },
      y: price => series.priceToCoordinate(price),
    }
  }

  /** Index of the drawing near (x, y) in media pixels, or -1. */
  findDrawingAt(x: number, y: number, width: number): number {
    const pr = this.projector()
    if (!pr) return -1
    for (let i = this.drawings.length - 1; i >= 0; i--) {
      if (shapeDistance(this.drawings[i], pr, x, y, width) < 7) return i
    }
    return -1
  }

  paneViews(): readonly IPrimitivePaneView[] {
    const self = this
    const renderer: IPrimitivePaneRenderer = {
      draw(target: CanvasRenderingTarget2D) {
        const pr = self.projector()
        if (!pr) return
        target.useMediaCoordinateSpace(({ context: ctx, mediaSize }) => {
          const colors = cssColors()
          const all = [...self.overlays, ...self.drawings, ...(self.preview ? [self.preview] : [])]
          for (const d of all) drawShape(ctx, d, pr, mediaSize.width, mediaSize.height, colors, self.precision, self.pipSize, d === self.preview)
        })
      },
    }
    return [{ renderer: () => renderer, zOrder: () => 'top' }]
  }
}

function drawShape(ctx: CanvasRenderingContext2D, d: Drawing, pr: Projected, w: number, h: number, c: Colors, precision: number, pipSize: number, preview: boolean) {
  const color = d.color ?? c.accent
  ctx.save()
  ctx.lineWidth = 1
  ctx.strokeStyle = color
  ctx.fillStyle = color
  ctx.font = '11px ui-sans-serif, system-ui, sans-serif'
  if (preview) ctx.setLineDash([4, 3])
  const [a, b] = d.points
  const xa = a ? pr.x(a) : null, ya = a ? pr.y(a.price) : null
  const xb = b ? pr.x(b) : null, yb = b ? pr.y(b.price) : null
  const label = (text: string, x: number, y: number, align: CanvasTextAlign = 'left') => {
    ctx.textAlign = align
    ctx.textBaseline = 'bottom'
    ctx.fillText(text, x, y - 2)
  }
  switch (d.kind) {
    case 'hline':
      if (ya !== null) { line(ctx, 0, ya, w, ya); label(a.price.toFixed(precision), w - 4, ya, 'right') }
      break
    case 'vline':
      if (xa !== null) line(ctx, xa, 0, xa, h)
      break
    case 'trend':
      if (xa !== null && ya !== null && xb !== null && yb !== null) line(ctx, xa, ya, xb, yb)
      break
    case 'rect':
      if (xa !== null && ya !== null && xb !== null && yb !== null) {
        ctx.globalAlpha = 0.12; ctx.fillRect(xa, ya, xb - xa, yb - ya); ctx.globalAlpha = 1
        ctx.strokeRect(xa, ya, xb - xa, yb - ya)
      }
      break
    case 'zone':
      if (ya !== null && yb !== null) {
        ctx.globalAlpha = 0.12; ctx.fillRect(0, Math.min(ya, yb), w, Math.abs(yb - ya)); ctx.globalAlpha = 1
        line(ctx, 0, ya, w, ya); line(ctx, 0, yb, w, yb)
        label(`${Math.min(a.price, b.price).toFixed(precision)} - ${Math.max(a.price, b.price).toFixed(precision)}`, 4, Math.min(ya, yb))
      }
      break
    case 'fib':
      if (xa !== null && ya !== null && b) {
        const x0 = Math.min(xa, xb ?? xa)
        for (const lv of FIB_LEVELS) {
          const price = b.price + (a.price - b.price) * lv
          const y = pr.y(price)
          if (y === null) continue
          ctx.globalAlpha = lv === 0.5 || lv === 0.618 ? 1 : 0.7
          line(ctx, x0, y, w, y)
          label(`${(lv * 100).toFixed(1)}%  ${price.toFixed(precision)}`, x0 + 4, y)
        }
        ctx.globalAlpha = 1
      }
      break
    case 'long':
    case 'short':
      if (xa !== null && ya !== null && b && xb !== null) {
        const risk = Math.abs(a.price - b.price)
        const dir = d.kind === 'long' ? 1 : -1
        const target = a.price + dir * risk * MEASURE_RR
        const yt = pr.y(target), ys = pr.y(b.price)
        const x1 = Math.max(xb, xa + 40)
        if (yt !== null && ys !== null) {
          ctx.globalAlpha = 0.16
          ctx.fillStyle = c.up; ctx.fillRect(xa, Math.min(ya, yt), x1 - xa, Math.abs(yt - ya))
          ctx.fillStyle = c.down; ctx.fillRect(xa, Math.min(ya, ys), x1 - xa, Math.abs(ys - ya))
          ctx.globalAlpha = 1
          ctx.strokeStyle = c.text; line(ctx, xa, ya, x1, ya)
          ctx.fillStyle = c.text
          const pips = (p: number) => (p / pipSize).toFixed(1)
          label(`Target ${target.toFixed(precision)} (${pips(risk * MEASURE_RR)} pips)`, xa + 4, dir > 0 ? Math.min(ya, yt) : Math.max(ya, yt) + 14)
          label(`Stop ${b.price.toFixed(precision)} (${pips(risk)} pips)  R:R 1:${MEASURE_RR}`, xa + 4, dir > 0 ? Math.max(ya, ys) + 14 : Math.min(ya, ys))
        }
      }
      break
    case 'text':
      if (xa !== null && ya !== null) {
        ctx.fillStyle = c.text
        ctx.textAlign = 'left'
        ctx.textBaseline = 'middle'
        ctx.fillText(d.text ?? 'Note', xa + 4, ya)
        ctx.beginPath(); ctx.arc(xa, ya, 2.5, 0, Math.PI * 2); ctx.fillStyle = color; ctx.fill()
      }
      break
  }
  ctx.restore()
}

function line(ctx: CanvasRenderingContext2D, x1: number, y1: number, x2: number, y2: number) {
  ctx.beginPath()
  ctx.moveTo(x1, y1)
  ctx.lineTo(x2, y2)
  ctx.stroke()
}

export function segmentDistance(px: number, py: number, x1: number, y1: number, x2: number, y2: number): number {
  const dx = x2 - x1, dy = y2 - y1
  const len2 = dx * dx + dy * dy
  const t = len2 === 0 ? 0 : Math.max(0, Math.min(1, ((px - x1) * dx + (py - y1) * dy) / len2))
  return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))
}

function shapeDistance(d: Drawing, pr: Projected, x: number, y: number, w: number): number {
  const [a, b] = d.points
  const xa = a ? pr.x(a) : null, ya = a ? pr.y(a.price) : null
  const xb = b ? pr.x(b) : null, yb = b ? pr.y(b.price) : null
  switch (d.kind) {
    case 'hline': return ya === null ? Infinity : Math.abs(y - ya)
    case 'vline': return xa === null ? Infinity : Math.abs(x - xa)
    case 'text': return xa === null || ya === null ? Infinity : Math.hypot(x - xa, y - ya) - 4
    case 'zone': return ya === null || yb === null ? Infinity : Math.min(Math.abs(y - ya), Math.abs(y - yb))
    default: {
      if (xa === null || ya === null || xb === null || yb === null) return Infinity
      if (d.kind === 'trend') return segmentDistance(x, y, xa, ya, xb, yb)
      if (d.kind === 'fib') return Math.min(...FIB_LEVELS.map(lv => { const yy = pr.y(b.price + (a.price - b.price) * lv); return yy === null ? Infinity : segmentDistance(x, y, Math.min(xa, xb), yy, w, yy) }))
      const x0 = Math.min(xa, xb), x1 = Math.max(xa, xb), y0 = Math.min(ya, yb), y1 = Math.max(ya, yb)
      const inside = x >= x0 && x <= x1 && y >= y0 && y <= y1
      return inside ? 0 : Math.min(segmentDistance(x, y, x0, y0, x1, y0), segmentDistance(x, y, x0, y1, x1, y1), segmentDistance(x, y, x0, y0, x0, y1), segmentDistance(x, y, x1, y0, x1, y1))
    }
  }
}
