import { useEffect, useRef } from 'react'
import {
  createChart, createSeriesMarkers, CandlestickSeries, LineSeries, HistogramSeries, LineStyle, CrosshairMode,
  type IChartApi, type ISeriesApi, type SeriesType, type Time, type UTCTimestamp, type IPriceLine, type ISeriesMarkersPluginApi,
  type MouseEventParams, type SeriesMarker, type LogicalRange,
} from 'lightweight-charts'
import type { ChartBar, Drawing, DrawingKind, DrawingPoint, IndicatorSeries, Timeframe } from '../api'
import { TF_MINUTES } from '../api'
import { toChartTime } from '../format'
import { DrawingsPrimitive, makeTimeMapper, TOOL_POINTS } from './drawings'

export interface PriceLevel { price: number; color: 'up' | 'down' | 'accent' | 'muted'; title: string; dashed?: boolean }
export interface TradeMarker { time: number; side: 'BUY' | 'SELL'; kind: 'entry' | 'exit'; text: string }
export interface CrosshairInfo { bar: ChartBar | null; index: number | null }
export type Tool = 'cursor' | 'remove' | DrawingKind

export interface ChartProps {
  bars: ChartBar[]
  timeframe: Timeframe
  precision: number
  pipSize: number
  timeZone: string
  theme: 'light' | 'dark'
  chartType: 'candles' | 'line'
  showVolume: boolean
  indicators: IndicatorSeries[]
  indicatorColors?: Record<string, string>
  markers?: TradeMarker[]
  levels?: PriceLevel[]
  drawings?: Drawing[]
  tool?: Tool
  onDrawingsChange?: (d: Drawing[]) => void
  onToolDone?: () => void
  onCrosshair?: (info: CrosshairInfo) => void
  /** Changing this key resets the visible range (e.g. new symbol or timeframe). */
  resetKey?: string
  /** Keep the last bar in view when new bars arrive (replay). */
  followLatest?: boolean
}

function cssVar(name: string) {
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim()
}

export function Chart(props: ChartProps) {
  const container = useRef<HTMLDivElement>(null)
  const chartRef = useRef<IChartApi | null>(null)
  const mainRef = useRef<ISeriesApi<SeriesType> | null>(null)
  const volumeRef = useRef<ISeriesApi<'Histogram'> | null>(null)
  const markersRef = useRef<ISeriesMarkersPluginApi<Time> | null>(null)
  const indicatorSeries = useRef(new Map<string, ISeriesApi<SeriesType>>())
  const refLines = useRef<{ series: ISeriesApi<SeriesType>; line: IPriceLine }[]>([])
  const priceLines = useRef<IPriceLine[]>([])
  const primitive = useRef(new DrawingsPrimitive())
  const pending = useRef<DrawingPoint[]>([])
  const lastReset = useRef<string | undefined>(undefined)
  const propsRef = useRef(props)
  propsRef.current = props

  // ------------------------------------------------------------------ mount
  useEffect(() => {
    const el = container.current!
    const chart = createChart(el, {
      autoSize: true,
      layout: { attributionLogo: true, fontSize: 11 },
      crosshair: { mode: CrosshairMode.Normal },
      rightPriceScale: { borderVisible: false },
      timeScale: { borderVisible: false, timeVisible: true, secondsVisible: false, rightOffset: 8 },
      localization: { priceFormatter: (p: number) => p.toFixed(propsRef.current.precision) },
    })
    chartRef.current = chart
    const main = props.chartType === 'line'
      ? chart.addSeries(LineSeries, { lineWidth: 1, priceLineVisible: true, lastValueVisible: true })
      : chart.addSeries(CandlestickSeries, { borderVisible: false, wickVisible: true })
    mainRef.current = main
    main.attachPrimitive(primitive.current)
    markersRef.current = createSeriesMarkers(main, [])
    const vol = chart.addSeries(HistogramSeries, { priceScaleId: 'vol', priceFormat: { type: 'volume' }, lastValueVisible: false, priceLineVisible: false })
    vol.priceScale().applyOptions({ scaleMargins: { top: 0.82, bottom: 0 } })
    volumeRef.current = vol

    const onMove = (param: MouseEventParams<Time>) => {
      const p = propsRef.current
      const idx = param.logical !== undefined ? Math.round(param.logical) : null
      const bar = idx !== null && idx >= 0 && idx < p.bars.length ? p.bars[idx] : null
      p.onCrosshair?.({ bar, index: bar ? idx : null })
      // Drawing preview
      if (pending.current.length > 0 && param.point && p.tool && p.tool !== 'cursor' && p.tool !== 'remove') {
        const pt = pointFrom(param)
        if (pt) primitive.current.set(p.drawings ?? [], { id: 'preview', kind: p.tool, points: [...pending.current, pt] })
      }
    }
    const onClick = (param: MouseEventParams<Time>) => {
      const p = propsRef.current
      if (!param.point || !p.tool || p.tool === 'cursor') return
      if (p.tool === 'remove') {
        const i = primitive.current.findDrawingAt(param.point.x, param.point.y, el.clientWidth)
        if (i >= 0) p.onDrawingsChange?.((p.drawings ?? []).filter((_, k) => k !== i))
        return
      }
      const pt = pointFrom(param)
      if (!pt) return
      pending.current = [...pending.current, pt]
      if (pending.current.length >= TOOL_POINTS[p.tool]) {
        const text = p.tool === 'text' ? window.prompt('Annotation text', '') : undefined
        if (p.tool !== 'text' || text) {
          p.onDrawingsChange?.([...(p.drawings ?? []), { id: crypto.randomUUID(), kind: p.tool, points: pending.current, text: text ?? undefined }])
        }
        pending.current = []
        p.onToolDone?.()
      }
    }
    const pointFrom = (param: MouseEventParams<Time>): DrawingPoint | null => {
      const p = propsRef.current
      if (!param.point || param.logical === undefined || p.bars.length === 0) return null
      const price = main.coordinateToPrice(param.point.y)
      if (price === null) return null
      const i = Math.max(0, Math.min(p.bars.length - 1, Math.round(param.logical)))
      const extra = Math.round(param.logical) - i
      return { time: p.bars[i].time + extra * TF_MINUTES[p.timeframe] * 60000, price: Number(price.toFixed(p.precision)) }
    }
    chart.subscribeCrosshairMove(onMove)
    chart.subscribeClick(onClick)
    return () => {
      chart.unsubscribeCrosshairMove(onMove)
      chart.unsubscribeClick(onClick)
      chart.remove()
      chartRef.current = null
      indicatorSeries.current.clear()
      refLines.current = []
      priceLines.current = []
    }
    // The chart is re-created only when the series type changes (parent passes a key).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // ------------------------------------------------------------------ theme
  useEffect(() => {
    const chart = chartRef.current
    if (!chart) return
    const text = cssVar('--muted'), grid = cssVar('--chart-grid'), bg = cssVar('--panel'), up = cssVar('--up'), down = cssVar('--down'), border = cssVar('--border')
    chart.applyOptions({
      layout: { background: { color: bg }, textColor: text },
      grid: { vertLines: { color: grid }, horzLines: { color: grid } },
      crosshair: { vertLine: { color: text, labelBackgroundColor: border }, horzLine: { color: text, labelBackgroundColor: border } },
    })
    const main = mainRef.current!
    if (props.chartType === 'line') main.applyOptions({ color: cssVar('--accent') })
    else main.applyOptions({ upColor: up, downColor: down, wickUpColor: up, wickDownColor: down })
    primitive.current.set(props.drawings ?? [], null)
  }, [props.theme, props.chartType, props.drawings])

  // ------------------------------------------------------------------ data
  useEffect(() => {
    const chart = chartRef.current, main = mainRef.current, vol = volumeRef.current
    if (!chart || !main || !vol) return
    const tz = props.timeZone
    const times = props.bars.map(b => toChartTime(b.time, tz) as UTCTimestamp)
    const prevRange: LogicalRange | null = chart.timeScale().getVisibleLogicalRange()
    const prevLen = (main.data() ?? []).length

    if (props.chartType === 'line') {
      main.setData(props.bars.map((b, i) => ({ time: times[i], value: b.close })))
    } else {
      const incompleteColor = cssVar('--muted')
      main.setData(props.bars.map((b, i) => ({
        time: times[i], open: b.open, high: b.high, low: b.low, close: b.close,
        ...(b.complete ? {} : { color: incompleteColor, wickColor: incompleteColor }),
      })))
    }
    const up = cssVar('--up'), down = cssVar('--down')
    vol.applyOptions({ visible: props.showVolume })
    vol.setData(props.bars.map((b, i) => ({ time: times[i], value: b.volume, color: (b.close >= b.open ? up : down) + '55' })))

    // Indicators: overlays on pane 0, each pane indicator in its own pane.
    const wanted = new Set<string>()
    let paneIndex = 0
    const paneOf = new Map<string, number>()
    for (const ind of props.indicators) if (ind.metadata.placement === 'PANE') paneOf.set(ind.key, ++paneIndex)
    for (const ind of props.indicators) {
      const pane = paneOf.get(ind.key) ?? 0
      for (const out of ind.metadata.outputs) {
        const id = `${ind.key}:${out.key}:${pane}`
        wanted.add(id)
        let s = indicatorSeries.current.get(id)
        const color = props.indicatorColors?.[`${ind.key}:${out.key}`] ?? out.defaultColor
        if (!s) {
          s = out.style === 'HISTOGRAM'
            ? chart.addSeries(HistogramSeries, { color, priceLineVisible: false, lastValueVisible: false }, pane)
            : chart.addSeries(LineSeries, { color, lineWidth: 1, priceLineVisible: false, lastValueVisible: true, crosshairMarkerVisible: false }, pane)
          indicatorSeries.current.set(id, s)
        } else {
          s.applyOptions({ color })
        }
        const values = ind.outputs[out.key] ?? []
        s.setData(values.map((v, i) => (v === null || i >= times.length ? { time: times[i] } : { time: times[i], value: v })))
      }
    }
    for (const [id, s] of indicatorSeries.current) {
      if (!wanted.has(id)) { chart.removeSeries(s); indicatorSeries.current.delete(id) }
    }
    // Remove panes left empty (from the bottom up).
    const panes = chart.panes()
    for (let i = panes.length - 1; i > paneIndex; i--) { try { chart.removePane(i) } catch { /* pane already gone */ } }
    chart.panes().forEach((p, i) => p.setStretchFactor(i === 0 ? 3 : 1))

    // Reference levels (e.g. RSI 30/70).
    for (const r of refLines.current) { try { r.series.removePriceLine(r.line) } catch { /* series removed */ } }
    refLines.current = []
    for (const ind of props.indicators) {
      if (ind.metadata.outputs.length === 0) continue
      const first = indicatorSeries.current.get(`${ind.key}:${ind.metadata.outputs[0].key}:${paneOf.get(ind.key) ?? 0}`)
      if (!first) continue
      for (const lv of ind.metadata.referenceLevels) {
        refLines.current.push({ series: first, line: first.createPriceLine({ price: lv, color: cssVar('--border'), lineWidth: 1, lineStyle: LineStyle.Dashed, axisLabelVisible: false, title: '' }) })
      }
    }

    primitive.current.setMapper(makeTimeMapper(props.bars.map(b => b.time), TF_MINUTES[props.timeframe] * 60000), props.precision, props.pipSize)

    // Visible range handling.
    const ts = chart.timeScale()
    if (lastReset.current !== props.resetKey) {
      lastReset.current = props.resetKey
      const n = props.bars.length
      if (n > 0) ts.setVisibleLogicalRange({ from: Math.max(0, n - 150), to: n + 8 })
    } else if (prevRange && props.followLatest && props.bars.length > prevLen && prevLen > 0) {
      const added = props.bars.length - prevLen
      const atEnd = prevRange.to >= prevLen - 2
      if (atEnd) ts.setVisibleLogicalRange({ from: prevRange.from + added, to: prevRange.to + added })
    }
  }, [props.bars, props.indicators, props.timeZone, props.showVolume, props.chartType, props.precision, props.pipSize, props.timeframe, props.resetKey, props.followLatest, props.indicatorColors])

  // ------------------------------------------------------------------ markers and levels
  useEffect(() => {
    const m = markersRef.current
    if (!m) return
    const up = cssVar('--up'), down = cssVar('--down')
    const tf = TF_MINUTES[props.timeframe] * 60000
    const markers: SeriesMarker<Time>[] = (props.markers ?? [])
      .map((mk): SeriesMarker<Time> | null => {
        // Snap to the bar that contains the event.
        const bucket = props.bars.length ? findBarTime(props.bars, mk.time, tf) : null
        if (bucket === null) return null
        const buy = mk.side === 'BUY'
        const marker: SeriesMarker<Time> = mk.kind === 'entry'
          ? { time: toChartTime(bucket, props.timeZone) as UTCTimestamp, position: buy ? 'belowBar' : 'aboveBar', shape: buy ? 'arrowUp' : 'arrowDown', color: buy ? up : down, text: mk.text }
          : { time: toChartTime(bucket, props.timeZone) as UTCTimestamp, position: buy ? 'aboveBar' : 'belowBar', shape: 'circle', color: cssVar('--muted'), text: mk.text }
        return marker
      })
      .filter((x): x is SeriesMarker<Time> => x !== null)
    for (const ind of props.indicators) {
      for (const a of ind.annotations ?? []) {
        markers.push({ time: toChartTime(a.time, props.timeZone) as UTCTimestamp, position: a.position === 'ABOVE' ? 'aboveBar' : 'belowBar', shape: a.text === 'BOS' || a.text === 'CHoCH' ? 'square' : 'circle', size: 0.4, color: a.color, text: a.text })
      }
    }
    markers.sort((a, b) => (a.time as number) - (b.time as number))
    m.setMarkers(markers)
  }, [props.markers, props.bars, props.timeZone, props.timeframe, props.indicators])

  useEffect(() => {
    const main = mainRef.current
    if (!main) return
    for (const l of priceLines.current) main.removePriceLine(l)
    priceLines.current = (props.levels ?? []).map(lv => main.createPriceLine({
      price: lv.price, color: cssVar(`--${lv.color === 'muted' ? 'muted' : lv.color}`), lineWidth: 1,
      lineStyle: lv.dashed ? LineStyle.Dashed : LineStyle.Solid, axisLabelVisible: true, title: lv.title,
    }))
  }, [props.levels, props.theme])

  useEffect(() => {
    if (props.tool === 'cursor' || props.tool === 'remove') pending.current = []
    primitive.current.set(props.drawings ?? [], null)
  }, [props.tool, props.drawings])

  useEffect(() => {
    const shapes: Drawing[] = []
    for (const ind of props.indicators) {
      for (const sg of ind.segments ?? []) {
        shapes.push(sg.priceTo === null
          ? { id: '', kind: 'trend', points: [{ time: sg.from, price: sg.price }, { time: sg.to, price: sg.price }], color: sg.color, text: sg.label }
          : { id: '', kind: 'rect', points: [{ time: sg.from, price: sg.price }, { time: sg.to, price: sg.priceTo }], color: sg.color, text: sg.label })
      }
    }
    primitive.current.setOverlays(shapes)
  }, [props.indicators])

  return <div ref={container} className="w-full h-full" style={{ cursor: props.tool && props.tool !== 'cursor' ? 'crosshair' : undefined }} />
}

function findBarTime(bars: ChartBar[], ms: number, tf: number): number | null {
  let lo = 0, hi = bars.length - 1
  if (ms < bars[0].time) return null
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1
    if (bars[mid].time <= ms) lo = mid; else hi = mid - 1
  }
  return ms - bars[lo].time < tf * 2 || lo === bars.length - 1 ? bars[lo].time : bars[lo].time
}
