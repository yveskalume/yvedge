# Build a local-first Trading Research Lab

## 1. Project vision
name : YvEdge

Build a professional, local-first trading research and simulation platform that allows me to learn trading, analyze financial markets, develop custom technical indicators, experiment with trading strategies, and evaluate their historical performance.

The application should combine some of the useful capabilities of TradingView, FX Replay, and a quantitative strategy research platform.

The primary objective is to determine whether trading strategies have a measurable statistical edge before risking real money.

This is initially a personal tool, but its architecture should allow it to evolve into a commercial product later.

## 2. Core constraints

- Target zero recurring infrastructure costs.
- Run entirely on my local computer.
- No mandatory paid APIs.
- No mandatory cloud services.
- No authentication for the initial version.
- No subscriptions or external AI dependencies.
- No real-money trading in the initial version.
- Prefer mature open-source libraries instead of reinventing existing solutions.
- Keep the architecture simple, maintainable, and extensible.
- Do not introduce unnecessary abstractions or premature modularization.
- Do not assume that any trading strategy is profitable without empirical evidence.

## 3. Technology stack

Use the following technologies as the starting point:

### Backend

- Kotlin/JVM
- Ktor
- Kotlin Coroutines
- Kotlin Serialization
- Gradle Kotlin DSL
- TA4J for technical indicators and strategy evaluation where appropriate
- SQLite for application persistence

### Frontend

- TypeScript
- React
- Vite
- TradingView Lightweight Charts
- Tailwind CSS
- Lucide icons

### Testing

- Kotest or JUnit for Kotlin
- Vitest for frontend logic
- Playwright for critical end-to-end workflows

Serve the compiled frontend from the local backend in production so that the entire application can run as a single local service.

Use current stable and compatible dependency versions. Verify their official documentation and licenses before integrating them.

If an existing library cannot accurately support a required trading simulation behavior, implement that specific behavior rather than forcing the library to fit.

## 4. Market data

Initially support:

- XAU/USD
- EUR/USD

Use Dukascopy as the initial historical market data source, subject to its applicable usage terms.

Support downloading and importing historical data without requiring a paid subscription.

### Data import

Implement:

- CSV import.
- Historical data downloader through a replaceable provider.
- Import progress reporting.
- Cancellation and retry.
- Duplicate detection.
- Data validation.
- Missing-data detection.
- Local caching.
- Incremental historical updates.

Allow the user to select an instrument, date range, and data granularity.

Do not download the entire available history automatically. Let the user control download size.

### Supported timeframes

- M1
- M5
- M15
- M30
- H1
- H2
- H4
- D1
- W1

Use M1 as the initial canonical candle resolution and aggregate higher timeframes locally.

Where tick-level data is available, allow it to be imported for more accurate execution simulations.

All timestamps must be stored in UTC. Allow users to configure their display timezone.

Each instrument must have configurable specifications:

- Symbol
- Price precision
- Tick size
- Pip size
- Contract size
- Minimum order quantity
- Quantity increment
- Base currency
- Quote currency
- Trading hours

Do not hardcode assumptions about lot sizes or pip values across all instruments.

### Market data abstraction

Design a market data provider interface that can later support additional sources, including broker APIs and real-time feeds.

The historical data source should not be tightly coupled to the charting, strategy, or execution engines.

## 5. Trading workspace

Create a professional trading workspace inspired by modern financial analysis applications.

The main workspace should include:

### Top toolbar

- Instrument selector
- Timeframe selector
- Date range selector
- Indicator selector
- Replay controls
- Chart settings
- Workspace settings

### Left toolbar

Chart drawing tools:

- Horizontal lines
- Vertical lines
- Trend lines
- Rectangles
- Support and resistance zones
- Fibonacci retracement
- Long position measurement
- Short position measurement
- Crosshair
- Text annotations
- Drawing removal

Persist drawings locally.

### Main chart

Support:

- Candlestick charts
- Line charts
- Volume histograms where available
- Indicator overlays
- Separate indicator panels
- Zooming and panning
- Crosshair
- OHLC information
- Buy and sell markers
- Entry, stop-loss, and take-profit levels
- Risk/reward visualization
- Historical replay

Use Lightweight Charts as the rendering engine. Implement missing drawing functionality through its supported extension mechanisms.

### Right panel

Provide:

- Watchlist
- Instrument information
- Market structure analysis
- Active trading signals
- Indicator values
- Position sizing calculator
- Order entry panel

### Bottom panel

Provide tabs for:

- Open positions
- Pending orders
- Trade history
- Trading journal
- Strategy tester
- Performance statistics

The panels should be collapsible to maximize chart space.

## 6. Technical indicator engine

Build an extensible indicator system.

Indicators should be independent of the chart rendering implementation and reusable across manual analysis, historical replay, and automated backtesting.

### Trend indicators

- Simple Moving Average (SMA)
- Exponential Moving Average (EMA)
- Weighted Moving Average (WMA)
- MACD
- ADX
- Supertrend

### Momentum indicators

- RSI
- Stochastic Oscillator
- Rate of Change
- CCI
- Williams %R

### Volatility indicators

- ATR
- Bollinger Bands
- Keltner Channels
- Donchian Channels

### Volume indicators

- Volume
- OBV
- VWAP, when supported by the available data

Clearly distinguish actual traded volume from tick volume or unavailable volume.

### Market structure indicators

Implement custom indicators for:

- Swing highs
- Swing lows
- Higher highs (HH)
- Higher lows (HL)
- Lower highs (LH)
- Lower lows (LL)
- Support and resistance
- Breakouts
- Retests
- Break of Structure (BOS)
- Change of Character (CHoCH)

Define precise and configurable rules for these concepts. Avoid subjective or ambiguous implementations.

### Custom indicator system

Allow developers to implement custom indicators through a Kotlin interface.

Each indicator should declare:

- Name
- Description
- Configurable parameters
- Required market data
- Warm-up period
- Output series
- Visualization type

Indicators may produce:

- Numeric series
- Price levels
- Zones
- Boolean conditions
- Trading signals
- Chart annotations

Support configurable colors, visibility, and indicator parameters.

Do not implement a custom scripting language in the initial version.

## 7. Chart pattern detection

Implement an optional chart pattern detection engine capable of identifying potential patterns.

Start with:

- Double Top
- Double Bottom
- Triple Top
- Triple Bottom
- Head and Shoulders
- Inverse Head and Shoulders
- Ascending Triangle
- Descending Triangle
- Symmetrical Triangle
- Bull Flag
- Bear Flag
- Rising Wedge
- Falling Wedge
- Rectangles
- Bullish and bearish engulfing
- Hammer
- Shooting Star
- Doji

Each pattern detector should provide:

- Pattern type
- Directional bias
- Detected price points
- Formation start and end
- Confirmation level
- Invalidation level
- Current detection status
- Explanation of why the pattern was detected

Distinguish between a developing pattern and a confirmed pattern.

If a confidence score is provided, explain how it is calculated. Do not present an arbitrary heuristic score as a statistical probability of success.

Visualize detected patterns directly on the chart.

## 8. Historical market replay

Market replay is one of the most important features.

Allow users to select a historical date and replay the market as if it were happening in real time.

Features:

- Select a replay start date.
- Hide all future candles.
- Advance one candle at a time.
- Play and pause.
- Adjustable replay speed.
- Jump to a specific date.
- Restart a session.
- Switch timeframes without exposing future information.
- Create and close simulated positions.
- Place pending orders.
- Configure stop loss and take profit.
- Display unrealized profit and loss.
- Save and resume replay sessions.

All chart indicators and automated signals must be evaluated using only information available at the current replay timestamp.

When switching from M15 to H1, do not expose the completed H1 candle before that hour has actually ended.

If an incomplete higher-timeframe candle is shown, construct it exclusively from the data that has already been revealed.

Keep simulation time independent of the system clock.

## 9. Trading simulation engine

Implement a realistic paper trading engine.

Allow the user to configure:

- Initial account balance
- Account currency
- Leverage
- Commission
- Spread
- Slippage
- Financing or swap fees where applicable
- Margin requirements

Support:

- Long positions
- Short positions
- Market orders
- Limit orders
- Stop orders
- Stop loss
- Take profit
- Partial position closure
- Manual position closure

Track:

- Balance
- Equity
- Used margin
- Free margin
- Unrealized profit and loss
- Realized profit and loss
- Available buying power

The simulation should account for trading costs and instrument-specific contract specifications.

Use bid and ask prices when available.

When only OHLC candles are available, explicitly document the execution assumptions.

If both stop loss and take profit are touched within the same candle and execution order cannot be determined, use lower-resolution data where possible. Otherwise, apply a configurable conservative assumption and mark the result as ambiguous.

Handle price gaps realistically. A stop-loss order must not be assumed to always execute at its requested price.

## 10. Risk management

Implement a dedicated risk management calculator and engine.

The user should be able to specify:

- Account balance or equity
- Risk percentage
- Entry price
- Stop-loss price
- Target risk/reward ratio
- Instrument

Automatically calculate:

- Monetary risk
- Position quantity
- Lot size
- Required margin
- Estimated loss
- Estimated profit
- Take-profit price
- Risk/reward ratio
- Estimated transaction costs

Support configurable safeguards:

- Maximum risk per trade
- Maximum daily loss
- Maximum number of trades per day
- Maximum simultaneous positions
- Maximum total exposure
- Maximum leverage

If the minimum position size exceeds the configured risk budget, explain why the trade cannot be opened under the current risk constraints.

Never silently increase the position size to satisfy broker constraints.

## 11. Automated strategy engine

Create an extensible strategy engine that evaluates market data and produces trading decisions.

A strategy should be able to access:

- Closed historical candles
- Current market price when available
- Technical indicator values
- Market structure
- Multiple timeframes
- Current positions
- Account state
- Instrument specifications
- Current simulation time

A strategy may return:

- Enter long
- Enter short
- Exit position
- Modify stop loss
- Modify take profit
- Hold
- No action

Separate strategy decisions from order execution.

The same strategy implementation should be usable in:

- Historical backtesting
- Market replay
- Paper trading
- Future broker integrations

Strategy decisions should include a human-readable explanation.

For example:

- H1 trend is bullish.
- Price is above EMA 50.
- M15 resistance was broken.
- A retest has been confirmed.
- Risk/reward ratio satisfies the configured minimum.

This explanation should help beginners understand why a signal was generated.

## 12. Initial trading strategies

Implement the following as reference strategies, not as guaranteed profitable systems.

### Strategy A: EMA crossover

Parameters:

- Fast EMA period: 20
- Slow EMA period: 50
- ATR period: 14
- Stop-loss ATR multiplier: configurable
- Risk/reward ratio: configurable

Long signal when the fast EMA crosses above the slow EMA on a closed candle.

Short signal when the fast EMA crosses below the slow EMA on a closed candle.

### Strategy B: Breakout and Retest

This is the primary strategy I want to research.

Default configuration:

- Instruments: EUR/USD and XAU/USD
- Trend timeframe: H1
- Entry timeframe: M15
- Trend indicator: EMA 50
- Risk per trade: 0.5%
- Target risk/reward ratio: 1:2
- Maximum trades per day: 2

For long positions:

1. The latest closed H1 candle is above EMA 50.
2. EMA 50 has a positive slope over a configurable number of closed candles.
3. Identify a confirmed M15 resistance level using historical swing highs.
4. A closed M15 candle breaks above the resistance by a configurable minimum distance.
5. Price returns to the breakout zone within a configurable number of candles.
6. A bullish confirmation candle closes above the zone.
7. Open a position at the next available executable price.
8. Place the stop loss below the confirmed retest low with a configurable volatility buffer.
9. Set take profit according to the configured risk/reward ratio.

Implement the inverse rules for short positions.

Define objective parameters for:

- Swing detection lookback
- Swing confirmation delay
- Resistance clustering tolerance
- Minimum breakout distance
- Retest tolerance
- Maximum retest waiting period
- Confirmation candle requirements
- ATR buffer
- Signal expiration
- Trading sessions

Implement breakout and retest detection as a state machine, with explicit states such as:

- Waiting for breakout
- Breakout detected
- Waiting for retest
- Retest detected
- Waiting for confirmation
- Entry confirmed
- Invalidated
- Expired

Never use a swing point before the candles required to confirm it have actually closed.

### Strategy C: RSI mean reversion

Implement a configurable mean-reversion strategy using RSI and an optional market regime filter.

### Strategy D: Bollinger Bands breakout

Implement a configurable volatility breakout strategy.

All strategy parameters must be editable and persistable.

The initial goal is to compare strategies objectively, not to optimize them until historical results appear profitable.

## 13. Automated backtesting

Build a dedicated strategy tester.

Allow users to configure:

- Strategy
- Instrument
- Timeframe
- Historical period
- Starting capital
- Position sizing rules
- Trading costs
- Strategy parameters
- Trading session restrictions

The backtesting engine must process events chronologically.

Provide:

- Run progress
- Cancellation
- Estimated data coverage
- Execution logs
- Reproducible results
- Saved backtest configurations
- Historical backtest results

A backtest should be reproducible using the same data, configuration, strategy version, and execution model.

### Performance metrics

Calculate:

- Initial capital
- Final capital
- Net profit
- Gross profit
- Gross loss
- Total transaction costs
- Total return
- Win rate
- Loss rate
- Profit factor
- Average winning trade
- Average losing trade
- Average risk/reward ratio
- Expectancy per trade
- Maximum drawdown
- Maximum drawdown duration
- Maximum consecutive wins
- Maximum consecutive losses
- Long versus short performance
- Market exposure
- Sharpe ratio, when meaningful
- Sortino ratio, when meaningful

Handle undefined or statistically meaningless metrics explicitly instead of returning misleading values.

### Visual analytics

Display:

- Equity curve
- Balance curve
- Drawdown chart
- Monthly returns
- Profit/loss distribution
- Trade duration distribution
- Performance by instrument
- Performance by trading session
- Performance by day of the week
- Performance by market regime

Allow the user to click a historical trade and inspect its chart, entry conditions, exit conditions, and applicable indicator values.

## 14. Strategy comparison and validation

Allow users to compare multiple backtests side by side.

For example:

- Breakout and Retest on XAU/USD versus EUR/USD.
- EMA 20/50 versus EMA 50/200.
- M5 versus M15.
- Risk/reward 1:2 versus 1:3.
- London session versus New York session.

Implement chronological validation:

- In-sample testing
- Out-of-sample testing
- Walk-forward validation

Keep the validation dataset separate from the dataset used to develop and tune the strategy.

Add parameter sensitivity analysis in a later phase.

Add warnings for:

- Insufficient trade samples
- High drawdown
- Excessive transaction costs
- Overfitting risk
- Missing data
- Ambiguous execution
- Strategies that are highly sensitive to small parameter changes

Do not allow profitability to be the only criterion for ranking strategies.

## 15. Visual strategy builder

Eventually provide a no-code interface for creating strategies.

Users should be able to combine conditions using:

- AND
- OR
- NOT
- Comparisons
- Crossovers
- Crossunders
- Price conditions
- Indicator conditions
- Market structure conditions
- Timeframe conditions
- Time and session conditions

Example:

IF:

- H1 price is above EMA 50
- AND M15 RSI is above 50
- AND resistance breakout is confirmed
- AND retest is confirmed

THEN:

- Open long position
- Risk 0.5% of equity
- Use a risk/reward ratio of 1:2

Represent these strategies using a versioned, validated JSON configuration.

Support:

- Save
- Duplicate
- Edit
- Import
- Export
- Backtest

Use a typed expression model rather than evaluating arbitrary user-provided executable strings.

The strategy builder and coded strategies should use the same underlying execution engine.

## 16. Trading journal

Automatically record all simulated trades.

Each trade should include:

- Instrument
- Direction
- Strategy
- Entry timestamp
- Exit timestamp
- Entry price
- Exit price
- Stop loss
- Take profit
- Position size
- Risk amount
- Profit or loss
- Transaction costs
- Risk/reward ratio
- Result expressed in R multiples
- Entry reason
- Exit reason
- Trading session
- Notes
- Tags

Allow users to attach screenshots and manually record observations.

Support searching, filtering, sorting, and CSV export.

Provide a calendar view showing trading performance by day.

Allow users to review mistakes and distinguish strategy failures from failures to follow strategy rules.

## 17. Economic calendar and trading sessions

Display configurable market sessions:

- Asian session
- London session
- New York session
- Session overlaps

Account for daylight saving time.

Implement an optional economic calendar using a replaceable data provider or manual CSV import.

Important events include:

- NFP
- CPI
- PPI
- FOMC
- Interest rate decisions
- GDP releases

Allow strategies to exclude configurable periods before and after major announcements.

If reliable historical economic calendar data is unavailable, clearly indicate that the news filter could not be evaluated.

Do not scrape protected websites or bypass access restrictions.

## 18. User experience and design

The interface should feel like a mature financial research application.

Design principles:

- Dark and light themes.
- Neutral colors.
- Green and red reserved primarily for financial direction, gains, and losses.
- Compact and readable typography.
- Clear visual hierarchy.
- Dense but organized information.
- Keyboard shortcuts.
- Resizable panels.
- Responsive desktop layouts.
- No excessive rounded cards.
- No unnecessary gradients.
- No decorative marketing elements inside the trading workspace.
- No emojis.

Prioritize the chart and the data.

The primary navigation should include:

- Workspace
- Market Replay
- Strategies
- Backtesting
- Trading Journal
- Market Data
- Settings

Include polished loading, empty, error, and offline states.

Never present sample data as actual market data.

## 19. Architecture

Use a pragmatic modular architecture.

Keep the following responsibilities logically separated:

- Market data
- Indicators
- Market structure
- Pattern detection
- Strategy evaluation
- Risk management
- Order execution
- Market replay
- Backtesting
- Performance analytics
- Persistence
- HTTP API
- Frontend

Start with a simple project structure and extract separate Gradle modules only when justified.

Core trading logic must not depend on Ktor, SQLite, or the frontend.

Use dependency injection where useful, but avoid unnecessary frameworks and layers.

Prefer immutable domain models, explicit state transitions, and testable pure functions.

Represent financial amounts, prices, and quantities with appropriate precision. Floating-point arithmetic may be used for statistical indicator calculations where suitable, but financial execution calculations must have explicit rounding rules.

Design the execution engine around chronological market events.

The frontend must not be the source of truth for balances, positions, or backtesting results.

## 20. Critical correctness requirements

Trading simulation correctness is more important than feature count.

Explicitly prevent:

- Look-ahead bias
- Future candle leakage
- Repainting of confirmed historical signals
- Survivorship bias where relevant
- Overfitting
- Incorrect multi-timeframe synchronization
- Unrealistic order fills
- Ignored trading costs
- Incorrect contract sizes
- Incorrect currency conversion
- Incorrect timezone handling
- Invalid position sizing
- Optimistic intrabar execution assumptions

Never allow a strategy to access information from the future.

A strategy evaluated at a candle's close must not automatically receive that same closing price as an executable fill unless the execution model explicitly supports and justifies it.

Document all simulation assumptions.

## 21. Testing requirements

Write comprehensive tests for:

- Candle aggregation
- Market data validation
- Indicator calculations
- Indicator warm-up behavior
- Swing confirmation
- Multi-timeframe synchronization
- Strategy state machines
- Breakout detection
- Retest detection
- Position sizing
- Pip and tick calculations
- Currency conversion
- Order execution
- Stop-loss execution
- Take-profit execution
- Price gaps
- Trading costs
- Margin calculations
- Profit and loss calculations
- Drawdown
- Performance statistics
- Replay consistency
- Backtest determinism

Use small deterministic datasets where the correct expected results can be independently calculated.

Include tests that modify future candles and verify that past trading decisions remain unchanged.

Verify important indicator implementations against known reference datasets.

Add integration tests that cover the complete workflow:

Import data → Configure strategy → Run backtest → Inspect trade → Review performance.

## 22. Development roadmap

Implement the application incrementally.

### Phase 1 — Foundation and market workspace

- Project setup
- Local backend and frontend
- Historical CSV import
- Dukascopy data provider
- SQLite persistence
- Instrument specifications
- Candle aggregation
- Candlestick charts
- Timeframe switching
- EMA, SMA, RSI and ATR
- Basic drawing tools

### Phase 2 — Manual backtesting

- Historical replay
- Simulated account
- BUY and SELL orders
- Stop loss and take profit
- Position sizing calculator
- Trade history
- Basic trading journal

### Phase 3 — Automated backtesting

- Strategy interface
- Execution engine
- EMA crossover strategy
- Breakout and Retest strategy
- Strategy tester
- Performance metrics
- Equity and drawdown charts

### Phase 4 — Research tools

- Additional indicators
- Market structure detection
- Chart pattern detection
- Strategy comparison
- Out-of-sample validation
- Walk-forward testing
- Visual strategy builder
- Advanced journal

### Phase 5 — Live market analysis

- Optional broker demo API
- Real-time market data
- Market scanner
- Signal notifications
- Live paper trading
- Economic calendar integration

Real-money trading is explicitly outside the initial scope.

Do not begin Phase 5 until the earlier phases have been validated.

## 23. Deliverables

Provide:

- Working source code
- README with local setup instructions
- Architecture documentation
- Data source documentation
- Simulation assumptions
- Strategy documentation
- Automated tests
- Sample datasets
- Dependency and license documentation
- Instructions for developing custom indicators
- Instructions for developing custom strategies
- A list of known limitations

The application should be runnable locally with a documented command.

Avoid requiring Docker for normal local development unless it provides a clear benefit.

## 24. Instructions for the coding agent

Before writing implementation code:

1. Inspect the existing repository, if any.
2. Verify the capabilities and limitations of the selected libraries.
3. Validate the historical data acquisition approach and licensing constraints.
4. Create a concise technical specification.
5. Define the main domain models and execution semantics.
6. Create an implementation plan with testable milestones.
7. Identify assumptions and technical risks.

Then begin implementation.

Do not attempt to implement every feature simultaneously.

Build a working vertical slice first:

- Import EUR/USD or XAU/USD historical data.
- Display the candlestick chart.
- Add an EMA indicator.
- Replay historical candles without future leakage.
- Open a simulated position.
- Execute its stop loss or take profit.
- Calculate the resulting profit or loss.
- Persist and display the trade.

Run the tests and verify this complete workflow before expanding the application.

Do not stop at producing a plan, mockup, or architecture document. Deliver working, tested software incrementally.

When a feature is incomplete, identify it explicitly instead of hiding it behind placeholder implementations.

Maintain an AGENTS.md file containing architectural conventions, financial correctness requirements, testing instructions, and project-specific development guidance.

Make technical decisions based on simplicity, correctness, maintainability, and cost.

The ultimate objective is to build a trustworthy environment for researching trading strategies, not an application that merely makes historical trading results look profitable.


## Live Trading Assistant and Broker Integration

The application must not be limited to historical research and simulation. It should also become a real-time trading decision-support tool that helps users identify, evaluate, and manually execute trading opportunities on external trading platforms.

### Real-time market data

Implement a replaceable live market data provider supporting:

- Real-time bid and ask prices.
- Live candle updates.
- Historical candle synchronization.
- Multiple timeframes.
- Connection monitoring.
- Automatic reconnection.
- Missing-data recovery.
- Market session awareness.
- Spread monitoring.
- Stale data detection.

Initially investigate cTrader Open API, OANDA, and MetaTrader 5 as potential integrations.

Prioritize official APIs that provide market data through free demo accounts without requiring a paid market data subscription.

Verify regional availability, licensing requirements, and API limitations before selecting a provider.

### Live market scanner

Continuously evaluate enabled strategies against live market data.

The scanner should support:

- XAU/USD and EUR/USD.
- Multiple strategies running simultaneously.
- Multi-timeframe analysis.
- Technical indicator conditions.
- Chart pattern detection.
- Support and resistance analysis.
- Breakout and retest detection.
- Market structure analysis.
- Economic event filters where reliable data is available.

Distinguish between developing setups, confirmed signals, expired signals, and invalidated signals.

Do not generate confirmed signals from incomplete candles unless explicitly required by the strategy.

### Trade opportunity analysis

When a strategy detects an opportunity, generate a structured trade setup containing:

- Instrument
- Direction: BUY or SELL
- Strategy name
- Detection timestamp
- Market price at detection
- Proposed entry price or entry range
- Stop-loss price
- Take-profit price
- Position size
- Monetary risk
- Estimated reward
- Risk/reward ratio
- Current spread
- Estimated transaction costs
- Required margin
- Signal expiration
- Invalidation conditions
- Entry conditions and explanations
- Relevant chart annotations
- Applicable warnings

Recalculate position size and risk using the user's actual broker specifications and current executable bid/ask prices.

Never present a historical signal as a current trading opportunity.

### Explainable trading decisions

Every trading signal should explain why it was generated.

Display each strategy condition independently, including whether it is satisfied, pending, or invalidated.

Also explain why the application recommends waiting when a valid setup has not been confirmed.

Do not invent confidence percentages or probabilities of success.

If historical performance is displayed, include the sample size, testing period, transaction costs, and out-of-sample results.

### Signal notifications

Support:

- In-app notifications
- Desktop notifications
- Optional Telegram notifications
- Configurable notification preferences
- Duplicate signal prevention
- Signal expiration notifications
- Setup invalidation notifications

Notifications should only be generated from sufficiently recent market data.

### Manual execution workflow

Allow users to review a detected opportunity and manually reproduce the trade on their preferred external trading platform.

Provide:

- Copyable trade parameters.
- Entry, stop-loss, and take-profit visualization.
- Position sizing using broker-specific contract specifications.
- Manual trade confirmation.
- Actual execution price recording.
- Manual trade closure recording.
- Automatic journal entries.

The application should remain useful even when the user's broker does not provide an execution API.

### Broker integration

Design a broker adapter interface supporting:

- Account information
- Account balance and equity
- Instrument specifications
- Market data
- Open positions
- Pending orders
- Execution history
- Margin requirements

Implement read-only broker connectivity first.

Keep simulated accounts and real-money accounts strictly separated.

Use the operating system's secure credential storage where possible. Never expose broker credentials in frontend code or logs.

### Trading safety

Do not enable automatic real-money execution by default.

Reject or invalidate trade setups when:

- Market data is stale.
- The market is closed.
- The spread exceeds the configured threshold.
- The signal has expired.
- The current price has moved too far from the proposed entry.
- The position size exceeds the configured risk budget.
- Available margin is insufficient.
- Required instrument specifications are missing.
- Daily loss limits have been reached.

Do not assume that stop-loss orders guarantee a maximum loss.

Any future real-money execution feature must require explicit opt-in, separate credentials, order reconciliation, duplicate-order prevention, strict risk limits, and an emergency stop mechanism.

### Architecture requirements

Reuse the same strategy engine across historical backtesting, market replay, live paper trading, and live market scanning.

Avoid implementing separate versions of the same trading strategy.

Keep market data, strategy evaluation, risk management, and order execution independent.

The live trading assistant must not depend on an LLM or a paid AI service.

The objective is to provide transparent and reproducible trading assistance, not to promise profitable trades.

Prioritize live market scanning and manual execution assistance after the core backtesting engine has been validated. Automated real-money execution remains outside the initial scope.
