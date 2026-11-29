// Typed client for the local YvEdge server. Monetary values and prices arrive as decimal
// strings (BigDecimal on the server) and are never re-computed in the browser: the server is
// the source of truth for balances, positions and results.

export type Timeframe = 'M1' | 'M5' | 'M15' | 'M30' | 'H1' | 'H2' | 'H4' | 'D1' | 'W1'
export const TIMEFRAMES: Timeframe[] = ['M1', 'M5', 'M15', 'M30', 'H1', 'H2', 'H4', 'D1', 'W1']
export const TF_MINUTES: Record<Timeframe, number> = { M1: 1, M5: 5, M15: 15, M30: 30, H1: 60, H2: 120, H4: 240, D1: 1440, W1: 10080 }

export type Dec = string
export type Side = 'BUY' | 'SELL'
export type OrderType = 'MARKET' | 'LIMIT' | 'STOP'

export interface Instrument {
  symbol: string
  displayName: string
  baseCurrency: string
  quoteCurrency: string
  pricePrecision: number
  tickSize: Dec
  pipSize: Dec
  contractSize: Dec
  minQuantity: Dec
  quantityStep: Dec
  volumeKind: 'TRADED' | 'TICK' | 'NONE'
  tradingHours: string
}

export interface ParameterSpec { key: string; label: string; default: number; min: number; max: number; integer: boolean }
export interface OutputSpec { key: string; label: string; style: 'LINE' | 'HISTOGRAM'; defaultColor: string }
export interface IndicatorMetadata {
  id: string; name: string; description: string
  parameters: ParameterSpec[]; outputs: OutputSpec[]
  requiredData: string; placement: 'OVERLAY' | 'PANE'; referenceLevels: number[]
}
export interface IndicatorRequest { id: string; params: Record<string, number>; key?: string }
export interface IndicatorSeries {
  key: string; metadata: IndicatorMetadata; params: Record<string, number>; outputs: Record<string, (number | null)[]>
  annotations: { time: number; price: number; text: string; position: 'ABOVE' | 'BELOW'; color: string }[]
  segments: { from: number; to: number; price: number; priceTo: number | null; label: string; color: string }[]
}

export interface ChartBar { time: number; open: number; high: number; low: number; close: number; volume: number; complete: boolean; hasAsk: boolean }
export interface ChartData { symbol: string; timeframe: Timeframe; bars: ChartBar[]; indicators: IndicatorSeries[]; truncated: boolean }
export interface ChartView { timeframe: Timeframe; limit?: number; indicators: IndicatorRequest[] }

export interface ExecutionConfig {
  accountCurrency: string; initialBalance: Dec; leverage: Dec; commissionPerLotPerSide: Dec
  fallbackSpread: Dec; slippage: Dec; swapLongPerLot: Dec; swapShortPerLot: Dec; rolloverHourUtc: number
  stopOutLevel: Dec; ambiguityPolicy: 'STOP_LOSS_FIRST' | 'TAKE_PROFIT_FIRST'; staticRates: Record<string, Dec>
}
export interface RiskLimits {
  maxRiskPerTradePercent: Dec | null; maxDailyLossPercent: Dec | null; maxTradesPerDay: number | null
  maxOpenPositions: number | null; maxTotalLots: Dec | null; maxEffectiveLeverage: Dec | null; requireStopLoss: boolean
}
export interface OrderRequest {
  side: Side; type: OrderType; lots: Dec; price?: Dec | null; stopLoss?: Dec | null; takeProfit?: Dec | null
  expiresAt?: number | null; source?: string; reason?: string
}
export interface PendingOrder { id: number; request: OrderRequest; createdAt: number }
export interface Position {
  id: number; side: Side; lots: Dec; entryPrice: Dec; entryTime: number; stopLoss: Dec | null; takeProfit: Dec | null
  initialStopLoss: Dec | null; initialLots: Dec; entryCommission: Dec; swap: Dec; spreadAtEntry: Dec
  askSource: 'DATA' | 'MODELED_SPREAD'; source: string; reason: string
}
export type ExitReason = 'STOP_LOSS' | 'TAKE_PROFIT' | 'MANUAL' | 'STRATEGY' | 'STOP_OUT' | 'END_OF_DATA'
export interface Trade {
  id: number; positionId: number; symbol: string; side: Side; lots: Dec
  entryTime: number; entryPrice: Dec; exitTime: number; exitPrice: Dec; stopLoss: Dec | null; takeProfit: Dec | null
  grossPnl: Dec; commission: Dec; swap: Dec; netPnl: Dec; riskAmount: Dec | null; rMultiple: Dec | null
  exitReason: ExitReason; ambiguous: boolean; gapped: boolean; spreadAtEntry: Dec; askSource: 'DATA' | 'MODELED_SPREAD'
  source: string; entryReason: string; exitNote: string
}
export interface AccountSnapshot {
  time: number; currency: string; balance: Dec; equity: Dec; unrealizedPnl: Dec; realizedPnl: Dec
  usedMargin: Dec; freeMargin: Dec; marginLevel: Dec | null; buyingPower: Dec
}
export interface ExecutionEvent { time: number; type: string; message: string; orderId: number | null; positionId: number | null }

export interface ReplayConfig { symbol: string; startTime: number; execution: ExecutionConfig; limits: RiskLimits }
export interface ReplayState {
  id: string; name: string; symbol: string; config: ReplayConfig; time: number; cursor: number; startIndex: number
  totalBars: number; finished: boolean; rangeEnd: number; chart: ChartData; account: AccountSnapshot
  positions: { position: Position; unrealizedPnl: Dec }[]; orders: PendingOrder[]; trades: Trade[]; events: ExecutionEvent[]
  quote: { bid: Dec; ask: Dec; spread: Dec } | null; messages: string[]
}
export interface ReplaySummary { id: string; name: string; symbol: string; startTime: number; time: number; updatedAt: number; trades: number; balance: Dec | null }

export interface Coverage { symbol: string; bars: number; first: number | null; last: number | null; withAsk: number; sources: string[] }
export interface DataGap { after: number; before: number; missingMinutes: number; expectedClosure: boolean }
export interface CoverageResponse { coverage: Coverage; gaps: DataGap[]; missingGapCount: number }
export interface ImportJob {
  id: string; kind: string; symbol: string; description: string; status: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED'
  done: number; total: number; inserted: number; duplicates: number; skipped: number; messages: string[]; startedAt: number; finishedAt: number | null
}

export interface SizingRequest {
  symbol: string; accountCurrency?: string; equity: Dec; riskPercent: Dec; side: Side; entry: Dec; stopLoss: Dec
  rewardRisk?: Dec | null; takeProfit?: Dec | null; leverage?: Dec; commissionPerLotPerSide?: Dec; spread?: Dec
}
export interface SizingResult {
  ok: boolean; messages: string[]; riskBudget: Dec; lots: Dec; units: Dec; stopDistance: Dec; stopDistancePips: Dec
  estimatedLoss: Dec; estimatedProfit: Dec | null; takeProfit: Dec | null; rewardRisk: Dec | null; requiredMargin: Dec
  estimatedCosts: Dec; actualRiskPercent: Dec
}

export interface JournalEntry { notes: string; tags: string[]; followedPlan: boolean | null; mistakes: string; screenshots: string[] }
export interface JournalTrade { key: string; source: string; sourceId: string; sourceName: string; trade: Trade; session: string; journal: JournalEntry }

export class ApiError extends Error {
  constructor(message: string, readonly status: number) { super(message) }
}

async function request<T>(method: string, path: string, body?: unknown, raw = false): Promise<T> {
  let res: Response
  try {
    res = await fetch(`/api${path}`, {
      method,
      headers: body !== undefined && !raw ? { 'Content-Type': 'application/json' } : undefined,
      body: body === undefined ? undefined : raw ? (body as BodyInit) : JSON.stringify(body),
    })
  } catch {
    throw new ApiError('The local server is not reachable. Is it running?', 0)
  }
  if (res.status === 204) return undefined as T
  const text = await res.text()
  const data = text ? JSON.parse(text) : undefined
  if (!res.ok) throw new ApiError(data?.error ?? `Request failed (${res.status})`, res.status)
  return data as T
}

export const api = {
  instruments: () => request<Instrument[]>('GET', '/instruments'),
  saveInstrument: (i: Instrument) => request<Instrument>('PUT', `/instruments/${i.symbol}`, i),
  indicators: () => request<IndicatorMetadata[]>('GET', '/indicators'),

  chart: (symbol: string, view: ChartView, to?: number) => request<ChartData>('POST', `/market/${symbol}/chart`, { view, to }),
  coverage: (symbol: string) => request<CoverageResponse>('GET', `/market/${symbol}/coverage`),
  deleteBars: (symbol: string, from: number, to: number) => request<{ deleted: number }>('DELETE', `/market/${symbol}/bars?from=${from}&to=${to}`),

  imports: () => request<ImportJob[]>('GET', '/imports'),
  importCsv: (symbol: string, file: File, tz: string) =>
    file.text().then(text => request<ImportJob>('POST', `/imports/csv?symbol=${symbol}&tz=${encodeURIComponent(tz)}&filename=${encodeURIComponent(file.name)}`, text, true)),
  download: (symbol: string, from: string, to: string, refresh = false) => request<ImportJob>('POST', '/imports/download', { provider: 'dukascopy', symbol, from, to, refresh }),
  cancelImport: (id: string) => request('POST', `/imports/${id}/cancel`),
  retryImport: (id: string) => request<ImportJob>('POST', `/imports/${id}/retry`),

  replays: () => request<ReplaySummary[]>('GET', '/replays'),
  createReplay: (body: { name?: string; symbol: string; startTime: number; endTime?: number; historyDays?: number; execution?: Partial<ExecutionConfig>; limits?: Partial<RiskLimits> }) =>
    request<ReplayState>('POST', '/replays', body),
  deleteReplay: (id: string) => request('DELETE', `/replays/${id}`),
  replayView: (id: string, view: ChartView) => request<ReplayState>('POST', `/replays/${id}/view`, { view }),
  step: (id: string, view: ChartView, count: number, timeframe?: Timeframe) => request<ReplayState>('POST', `/replays/${id}/step`, { view, count, timeframe }),
  jump: (id: string, view: ChartView, time: number) => request<ReplayState>('POST', `/replays/${id}/jump`, { view, time }),
  restart: (id: string, view: ChartView) => request<ReplayState>('POST', `/replays/${id}/restart`, { view }),
  submitOrder: (id: string, view: ChartView, order: OrderRequest) => request<ReplayState>('POST', `/replays/${id}/orders`, { view, order }),
  cancelOrder: (id: string, view: ChartView, orderId: number) => request<ReplayState>('POST', `/replays/${id}/orders/${orderId}/cancel`, { view }),
  modifyPosition: (id: string, view: ChartView, pid: number, stopLoss: Dec | null, takeProfit: Dec | null) =>
    request<ReplayState>('POST', `/replays/${id}/positions/${pid}/modify`, { view, stopLoss, takeProfit }),
  closePosition: (id: string, view: ChartView, pid: number, lots?: Dec) => request<ReplayState>('POST', `/replays/${id}/positions/${pid}/close`, { view, lots }),

  size: (req: SizingRequest) => request<SizingResult>('POST', '/risk/size', req),

  trades: (params: { symbol?: string; source?: string } = {}) =>
    request<JournalTrade[]>('GET', `/trades?${new URLSearchParams(Object.entries(params).filter(([, v]) => v) as [string, string][])}`),
  saveJournal: (key: string, entry: JournalEntry) => request('PUT', `/trades/${encodeURIComponent(key)}/journal`, entry),

  drawings: (symbol: string) => request<Drawing[]>('GET', `/drawings/${symbol}`),
  saveDrawings: (symbol: string, d: Drawing[]) => request('PUT', `/drawings/${symbol}`, d),
  settings: () => request<Record<string, unknown>>('GET', '/settings'),
  saveSetting: (key: string, value: unknown) => request('PUT', `/settings/${key}`, value),
}

export type DrawingKind = 'hline' | 'vline' | 'trend' | 'rect' | 'zone' | 'fib' | 'long' | 'short' | 'text'
export interface DrawingPoint { time: number; price: number }
export interface Drawing { id: string; kind: DrawingKind; points: DrawingPoint[]; text?: string; color?: string }

// ---------------------------------------------------------------------------------- strategies & backtests

export interface StrategyParam extends ParameterSpec { choices: string[]; description: string }
export interface StrategyDef { id: string; name: string; description: string; version: number; parameters: StrategyParam[] }
export interface StrategyConfig { id: string; name: string; strategyId: string; params: Record<string, number>; notes: string; createdAt: number; updatedAt: number; spec: RuleStrategySpec | null }

export interface Metric { value: Dec | null; note: string }
export interface SideStats { trades: number; winRate: Metric; netProfit: Dec; expectancy: Metric }
export interface Metrics {
  initialCapital: Dec; finalCapital: Dec; netProfit: Dec; grossProfit: Dec; grossLoss: Dec; totalCommission: Dec; totalSwap: Dec
  estimatedSpreadCost: Dec; totalReturnPercent: Metric; trades: number; wins: number; losses: number; winRate: Metric; lossRate: Metric
  profitFactor: Metric; averageWin: Metric; averageLoss: Metric; averagePlannedRewardRisk: Metric; averageR: Metric; expectancy: Metric
  maxDrawdown: Dec; maxDrawdownPercent: Metric; maxDrawdownDurationMs: number; maxConsecutiveWins: number; maxConsecutiveLosses: number
  long: SideStats; short: SideStats; exposurePercent: Metric; sharpe: Metric; sortino: Metric; ambiguousTrades: number; gappedTrades: number
}
export interface Bucket { label: string; trades: number; netProfit: Dec; winRate: Metric }
export interface Analytics {
  monthly: { month: string; netProfit: Dec; returnPercent: Metric; trades: number }[]
  rDistribution: Bucket[]; durationDistribution: Bucket[]; bySession: Bucket[]; byWeekday: Bucket[]; bySide: Bucket[]; byRegime: Bucket[]; byInstrument: Bucket[]
}
export interface Condition { label: string; status: 'SATISFIED' | 'PENDING' | 'FAILED' | 'INVALIDATED'; detail: string }
export interface EntryContext { signalTime: number; conditions: Condition[]; indicatorValues: Record<string, number | null>; regime: string; news: NewsCheck | null }
export interface BacktestConfig {
  strategyId: string; params: Record<string, number>; symbol: string; from: number; to: number
  execution: Partial<ExecutionConfig>; limits: Partial<RiskLimits>; riskPercent: Dec; warmupDays: number
  rules?: RuleStrategySpec | null
  newsFilter?: NewsFilterConfig
}
export interface NewsFilterEntry { time: number; status: NewsStatus; reason: string; skipped: boolean; eventTime: number | null; eventTitle: string | null; eventCurrency: string | null }
export interface NewsFilterReport {
  config: NewsFilterConfig; currencies: string[]; entrySignals: number; blocked: number; notEvaluated: number; skippedNotEvaluated: number
  windowCoveragePercent: number; coverage: CalendarCoverage[]; entries: NewsFilterEntry[]
}
export interface BacktestResult {
  config: BacktestConfig & { execution: ExecutionConfig; limits: RiskLimits }; strategyName: string; strategyVersion: number; resolvedParams: Record<string, number>
  dataFingerprint: string
  coverage: { m1Bars: number; firstBar: number | null; lastBar: number | null; barsWithAsk: number; unexpectedGaps: number; largestGapMinutes: number; requestedFrom: number; requestedTo: number }
  trades: Trade[]; entryContexts: Record<string, EntryContext>; equity: { time: number; balance: Dec; equity: Dec }[]
  metrics: Metrics; analytics: Analytics; warnings: string[]
  log: { time: number; state: string; action: string; conditions: Condition[] }[]
  rejectedOrders: string[]; assumptions: string[]; newsFilter: NewsFilterReport | null
}
export type ValidationMode = 'NONE' | 'IN_OUT_OF_SAMPLE' | 'WALK_FORWARD' | 'SENSITIVITY'
export interface BacktestRequest { name: string; config: BacktestConfig; validation: { mode: ValidationMode; inSamplePercent: number; folds: number; parameters?: string[] } }
export interface BacktestRun { id: string; name: string; request: BacktestRequest; status: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED'; progress: number; error: string | null; summary: Metrics | null; createdAt: number; finishedAt: number | null }
export interface SegmentResult { label: string; from: number; to: number; kind: string; metrics: Metrics | null; trades: number; parameter: string | null; value: number | null; changePercent: number | null; note?: string | null }
export interface BacktestDetail { run: BacktestRun; result: BacktestResult | null; segments: SegmentResult[] }

export const strategyApi = {
  strategies: () => request<StrategyDef[]>('GET', '/strategies'),
  configs: () => request<StrategyConfig[]>('GET', '/strategy-configs'),
  saveConfig: (c: Partial<StrategyConfig> & { name: string; strategyId: string; params: Record<string, number>; spec?: RuleStrategySpec | null }) => request<StrategyConfig>('POST', '/strategy-configs', c),
  deleteConfig: (id: string) => request('DELETE', `/strategy-configs/${id}`),
  backtests: () => request<BacktestRun[]>('GET', '/backtests'),
  startBacktest: (r: BacktestRequest) => request<BacktestRun>('POST', '/backtests', r),
  backtest: (id: string) => request<BacktestDetail>('GET', `/backtests/${id}`),
  cancelBacktest: (id: string) => request('POST', `/backtests/${id}/cancel`),
  deleteBacktest: (id: string) => request('DELETE', `/backtests/${id}`),
}

export interface AssistantSignal { time: number; decision: { kind: 'enter'; side: Side; stopLoss: number; takeProfit: number | null }; conditions: Condition[] }
export interface AssistantResponse { strategyName: string; entryTimeframe: Timeframe; evaluatedAt: number | null; state: string; conditions: Condition[]; signals: AssistantSignal[] }
export const assistantApi = {
  evaluate: (replayId: string, strategyId: string, params: Record<string, number>, rules?: RuleStrategySpec | null) =>
    request<AssistantResponse>('POST', `/replays/${replayId}/assistant`, { strategyId, params, rules }),
}

export interface PatternView { type: string; bias: 'BULLISH' | 'BEARISH' | 'NEUTRAL'; status: 'DEVELOPING' | 'CONFIRMED' | 'INVALIDATED'; detectedAt: number; statusAt: number; confirmationLevel: number | null; invalidationLevel: number | null; explanation: string; pointTimes: number[] }
export const patternApi = {
  list: (symbol: string, timeframe: Timeframe, to?: number) => request<PatternView[]>('POST', `/market/${symbol}/patterns`, { view: { timeframe, indicators: [] }, to }),
}

// ---------------------------------------------------------------------------------- visual strategy rules

export type PriceField = 'OPEN' | 'HIGH' | 'LOW' | 'CLOSE'
export type CompareOp = 'GT' | 'GTE' | 'LT' | 'LTE'
export type Operand =
  | { kind: 'price'; field: PriceField; timeframe: Timeframe | null; barsAgo: number }
  | { kind: 'indicator'; id: string; params: Record<string, number>; output: string; timeframe: Timeframe | null; barsAgo: number }
  | { kind: 'const'; value: number }
export type Cond =
  | { kind: 'all'; conditions: Cond[] }
  | { kind: 'any'; conditions: Cond[] }
  | { kind: 'not'; condition: Cond }
  | { kind: 'compare'; left: Operand; op: CompareOp; right: Operand }
  | { kind: 'crossAbove'; left: Operand; right: Operand }
  | { kind: 'crossBelow'; left: Operand; right: Operand }
  | { kind: 'session'; choice: number }
  | { kind: 'structure'; bullish: boolean; timeframe: Timeframe | null; left: number; right: number }
export type StopRule = { kind: 'atr'; multiple: number; period: number } | { kind: 'swing'; left: number; right: number; bufferAtr: number }
export interface RuleSide { condition: Cond; stop: StopRule; rewardRisk: number; riskPercent: number | null }
export interface RuleStrategySpec {
  formatVersion: 1; name: string; entryTimeframe: Timeframe
  long: RuleSide | null; short: RuleSide | null; exitLong: Cond | null; exitShort: Cond | null
}
export const RULE_BUILDER_ID = 'rule-builder'
export const SESSION_CHOICES = ['Any time', 'London', 'New York', 'London or New York', 'London/New York overlap', 'Asian']

// ---------------------------------------------------------------------------------- live market (Phase 5)

export type ConnectionState = 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'RECONNECTING'
export interface SymbolLiveStatus {
  symbol: string; bid: number | null; ask: number | null; spread: number | null; typicalSpread: number | null
  quoteTime: number | null; quoteAgeMs: number | null; stale: boolean; marketOpen: boolean; forming: ChartBar | null; lastBarTime: number | null
}
export interface LiveStatus {
  provider: string | null; providerName: string | null; simulated: boolean; state: ConnectionState; now: number; connectedSince: number | null
  reconnects: number; lastError: string | null; staleAfterMs: number; symbols: SymbolLiveStatus[]; events: { time: number; message: string; error: boolean }[]
}
export interface LiveSettings { provider: string; environment: 'demo' | 'live'; accountId: number | null }
export interface CredentialStatus { store: string; secure: boolean; clientId: boolean; clientSecret: boolean; accessToken: boolean; refreshToken: boolean; telegramBotToken: boolean }
export interface ScannerEntry { id: string; name: string; strategyId: string; params: Record<string, number>; rules: RuleStrategySpec | null; symbols: string[]; enabled: boolean }
export interface ScannerSettings {
  enabled: boolean; entries: ScannerEntry[]; accountCurrency: string; equity: Dec; riskPercent: Dec; leverage: Dec; commissionPerLotPerSide: Dec
  lookbackDays: number; expiryMinutes: number; maxQuoteAgeSeconds: number; maxSpreadMultiple: number; maxSpread: Record<string, number>
  maxEntryDeviationR: number; maxDailyLossPercent: Dec; telegram: boolean; telegramChatId: string; newsFilter: NewsFilterConfig
}
export type SetupStatus = 'CONFIRMED' | 'EXPIRED' | 'INVALIDATED'
export interface TradeSetup {
  id: string; symbol: string; side: Side; strategyKey: string; strategyName: string; detectedAt: number; bidAtDetection: number; askAtDetection: number
  proposedEntry: number; stopLoss: number; takeProfit: number | null; sizing: SizingResult | null; spreadAtDetection: number; typicalSpread: number | null
  expiresAt: number; invalidationConditions: string[]; conditions: Condition[]; warnings: string[]; status: SetupStatus; statusReason: string; statusChangedAt: number
}
export interface WatchRow { entryId: string; entryName: string; symbol: string; evaluatedAt: number; state: string; conditions: Condition[] }
export interface AppNotification { id: number; time: number; kind: string; title: string; body: string; setupId: string | null; telegram: string | null }
export interface LiveTradeRecord {
  id: string; setupId: string | null; symbol: string; side: Side; lots: Dec; entryPrice: Dec; entryTime: number; stopLoss: Dec | null; takeProfit: Dec | null
  exitPrice: Dec | null; exitTime: number | null; commission: Dec; swap: Dec; notes: string; strategyName: string; entryReason: string
}
export interface BrokerView {
  connected: boolean; error: string | null
  account: { accountId: number; broker: string; live: boolean; currency: string; balance: Dec; leverage: string; accountType: string } | null
  positions: { id: number; symbol: string; side: Side; lots: Dec; price: number | null; stopLoss: number | null; takeProfit: number | null; openedAt: number | null; swap: Dec; commission: Dec }[]
  orders: { id: number; symbol: string; side: Side; type: string; lots: Dec; price: number | null; stopLoss: number | null; takeProfit: number | null; createdAt: number | null }[]
  specs: { symbol: string; brokerSymbol: string; digits: number; pipSize: Dec; contractSize: Dec | null; minLots: Dec | null; lotStep: Dec | null }[]
}

export const liveApi = {
  status: () => request<LiveStatus>('GET', '/live/status'),
  settings: () => request<LiveSettings>('GET', '/live/settings'),
  saveSettings: (s: LiveSettings) => request<LiveSettings>('PUT', '/live/settings', s),
  credentials: () => request<CredentialStatus>('GET', '/live/credentials'),
  saveCredentials: (c: Partial<Record<'clientId' | 'clientSecret' | 'accessToken' | 'refreshToken' | 'telegramBotToken', string>> & { clear?: string[] }) =>
    request<CredentialStatus>('PUT', '/live/credentials', c),
  authUrl: () => request<{ url: string; redirectUri: string }>('GET', '/live/ctrader/auth-url'),
  connect: () => request<LiveStatus>('POST', '/live/connect'),
  simulate: (from: number, speed: number) => request<LiveStatus>('POST', '/live/simulate', { from, speed }),
  disconnect: () => request<LiveStatus>('POST', '/live/disconnect'),
  scanner: () => request<ScannerSettings>('GET', '/live/scanner'),
  saveScanner: (s: ScannerSettings) => request<ScannerSettings>('PUT', '/live/scanner', s),
  watch: () => request<WatchRow[]>('GET', '/live/watch'),
  setups: () => request<TradeSetup[]>('GET', '/live/setups'),
  setupCheck: (id: string) => request<string[]>('GET', `/live/setups/${id}/check`),
  dismiss: (id: string) => request('POST', `/live/setups/${id}/dismiss`),
  notifications: (after: number) => request<AppNotification[]>('GET', `/live/notifications?after=${after}`),
  testTelegram: () => request<{ result: string }>('POST', '/live/telegram/test'),
  broker: () => request<BrokerView>('GET', '/live/broker'),
  trades: () => request<LiveTradeRecord[]>('GET', '/live/trades'),
  openTrade: (t: Partial<LiveTradeRecord> & { symbol: string; side: Side; lots: Dec; entryPrice: Dec; entryTime: number }) =>
    request<LiveTradeRecord>('POST', '/live/trades', { id: '', commission: '0', swap: '0', notes: '', strategyName: '', entryReason: '', ...t }),
  closeTrade: (id: string, body: { exitPrice: Dec; exitTime: number; commission: Dec; swap: Dec; notes?: string }) => request<LiveTradeRecord>('POST', `/live/trades/${id}/close`, body),
}

// ---------------------------------------------------------------------------------- live paper trading

export type PaperStatus = 'ACTIVE' | 'STOPPING' | 'STOPPED'
export type PaperFeed = 'simulated' | 'live'
export interface PaperStrategy { name: string; strategyId: string; params: Record<string, number>; rules?: RuleStrategySpec | null }
export interface PaperConfig {
  symbol: string; execution: ExecutionConfig; limits: RiskLimits; riskPercent: Dec; strategy: PaperStrategy | null; lookbackDays: number; newsFilter: NewsFilterConfig
}
export interface PaperAccountMeta { id: string; name: string; symbol: string; feed: PaperFeed; provider: string; startedAt: number; createdAt: number }
export interface PaperSummary {
  meta: PaperAccountMeta; status: PaperStatus; strategyName: string | null; lastBarTime: number | null
  balance: Dec; equity: Dec; openPositions: number; trades: number; netProfit: Dec
}
export type PaperCommand =
  | { kind: 'submit'; request: OrderRequest }
  | { kind: 'cancel'; orderId: number }
  | { kind: 'modify'; positionId: number; stopLoss: Dec | null; takeProfit: Dec | null }
  | { kind: 'close'; positionId: number; lots: Dec | null }
  | { kind: 'strategy'; decision: { kind: string; side?: Side }; source: string; reason: string }
  | { kind: 'note'; text: string }
  | { kind: 'stop'; reason: string }
export interface PaperActionResult { seq: number; requestedAt: number; appliedAt: number; kind: string; ok: boolean; message: string }
export interface PaperState {
  meta: PaperAccountMeta; config: PaperConfig; status: PaperStatus; simulated: boolean; feedConnected: boolean; feedNote: string | null
  feedTime: number; firstBarTime: number; lastBarTime: number | null; barsProcessed: number; recoveredBars: number
  account: AccountSnapshot; positions: { position: Position; unrealizedPnl: Dec }[]; orders: PendingOrder[]
  queued: { seq: number; requestedAt: number; at: number; command: PaperCommand }[]
  results: PaperActionResult[]; trades: Trade[]; events: ExecutionEvent[]
  gaps: { from: number; to: number; marketMinutes: number }[]
  watch: { evaluatedAt: number; state: string; conditions: Condition[] } | null
  quote: { bid: number; ask: number; time: number } | null
  warnings: string[]
}
export interface PaperPerformance { equity: { time: number; balance: Dec; equity: Dec }[]; metrics: Metrics; from: number; to: number }
export interface CreatePaperAccount {
  name: string; symbol: string; execution: Partial<ExecutionConfig>; limits: Partial<RiskLimits>; riskPercent: Dec
  strategy: PaperStrategy | null; lookbackDays: number; newsFilter: NewsFilterConfig
}

export const paperApi = {
  list: () => request<PaperSummary[]>('GET', '/paper'),
  create: (r: CreatePaperAccount) => request<PaperState>('POST', '/paper', r),
  state: (id: string) => request<PaperState>('GET', `/paper/${id}`),
  performance: (id: string) => request<PaperPerformance>('GET', `/paper/${id}/performance`),
  remove: (id: string) => request('DELETE', `/paper/${id}`),
  submit: (id: string, o: OrderRequest) => request<PaperState>('POST', `/paper/${id}/orders`, o),
  cancel: (id: string, orderId: number) => request<PaperState>('POST', `/paper/${id}/orders/${orderId}/cancel`),
  modify: (id: string, positionId: number, stopLoss: Dec | null, takeProfit: Dec | null) => request<PaperState>('POST', `/paper/${id}/positions/${positionId}/modify`, { stopLoss, takeProfit }),
  close: (id: string, positionId: number, lots?: Dec | null) => request<PaperState>('POST', `/paper/${id}/positions/${positionId}/close`, { lots: lots ?? null }),
  stop: (id: string) => request<PaperState>('POST', `/paper/${id}/stop`),
}

// ------------------------------------------------------------------------------------ economic calendar

export type Impact = 'LOW' | 'MEDIUM' | 'HIGH'
export const IMPACTS: Impact[] = ['LOW', 'MEDIUM', 'HIGH']
export type EventCategory = 'NFP' | 'CPI' | 'PPI' | 'FOMC' | 'RATE_DECISION' | 'GDP' | 'OTHER'
export const EVENT_CATEGORIES: EventCategory[] = ['NFP', 'CPI', 'PPI', 'FOMC', 'RATE_DECISION', 'GDP', 'OTHER']
export const CATEGORY_LABEL: Record<EventCategory, string> = { NFP: 'NFP', CPI: 'CPI', PPI: 'PPI', FOMC: 'FOMC', RATE_DECISION: 'Rate decision', GDP: 'GDP', OTHER: 'Other' }
export interface EconomicEvent {
  time: number; currency: string; title: string; impact: Impact; category: EventCategory; allDay: boolean
  actual: string | null; forecast: string | null; previous: string | null; importId: string; source: string
}
export interface CalendarCoverage { id: string; source: string; label: string; from: number; to: number; currencies: string[]; minImpact: Impact; importedAt: number; events: number }
export interface CalendarImportResult { coverage: CalendarCoverage; inserted: number; duplicates: number; skipped: number; errors: string[]; notes: string[] }
export interface CalendarProviderInfo { id: string; name: string; description: string; url: string; autoRefresh: boolean; lastFetch: number | null; lastResult: string | null; lastError: string | null }
export type UnavailablePolicy = 'ALLOW_AND_FLAG' | 'SKIP_ENTRY'
export interface NewsFilterConfig {
  enabled: boolean; minutesBefore: number; minutesAfter: number; minImpact: Impact; categories: EventCategory[]; currencies: string[]; whenUnavailable: UnavailablePolicy
}
export const DEFAULT_NEWS_FILTER: NewsFilterConfig = { enabled: false, minutesBefore: 30, minutesAfter: 30, minImpact: 'HIGH', categories: [], currencies: [], whenUnavailable: 'ALLOW_AND_FLAG' }
export type NewsStatus = 'DISABLED' | 'CLEAR' | 'BLOCKED' | 'NOT_EVALUATED'
export interface NewsCheck { status: NewsStatus; reason: string; event: EconomicEvent | null; currencies: string[] }
export interface SymbolNews { symbol: string; currencies: string[]; check: NewsCheck; next: EconomicEvent | null }
export interface LiveNews { now: number; filter: NewsFilterConfig; symbols: SymbolNews[]; upcoming: EconomicEvent[] }
export interface SessionInterval { name: string; from: number; to: number }

export const calendarApi = {
  events: (from: number, to: number, currencies: string[] = [], minImpact: Impact = 'LOW') =>
    request<EconomicEvent[]>('GET', `/calendar/events?from=${from}&to=${to}&minImpact=${minImpact}${currencies.length ? `&currencies=${currencies.join(',')}` : ''}`),
  imports: () => request<CalendarCoverage[]>('GET', '/calendar/imports'),
  deleteImport: (id: string) => request('DELETE', `/calendar/imports/${id}`),
  importCsv: (file: File, o: { tz: string; from?: string; to?: string; currencies?: string; minImpact?: Impact | '' }) =>
    file.text().then(text => request<CalendarImportResult>('POST', `/calendar/imports/csv?${new URLSearchParams({
      tz: o.tz, filename: file.name, from: o.from ?? '', to: o.to ?? '', minImpact: o.minImpact ?? '', ...(o.currencies ? { currencies: o.currencies } : {}),
    })}`, text, true)),
  providers: () => request<CalendarProviderInfo[]>('GET', '/calendar/providers'),
  fetch: (id: string) => request<CalendarImportResult>('POST', `/calendar/providers/${id}/fetch`),
  autoRefresh: (id: string, enabled: boolean) => request<CalendarProviderInfo[]>('PUT', `/calendar/providers/${id}/auto-refresh`, { enabled }),
  check: (symbol: string, time: number, filter: NewsFilterConfig) => request<NewsCheck>('POST', '/calendar/check', { symbol, time, filter }),
  live: () => request<LiveNews>('GET', '/calendar/live'),
  sessions: (from: number, to: number) => request<SessionInterval[]>('GET', `/sessions/timeline?from=${from}&to=${to}`),
}
