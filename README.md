# YvEdge

A local-first trading research lab: import historical FX and gold data, chart it with
indicators and drawings, replay the market bar by bar without seeing the future, paper trade
with realistic costs, backtest rule-based strategies and judge them on out-of-sample data.

It runs entirely on your computer as one local service. No account, no cloud, no paid API,
no real-money trading.

> YvEdge is a research tool. Nothing in it is investment advice, and a profitable backtest is
> not evidence of a future edge. See `doc/KNOWN_LIMITATIONS.md`.

## Requirements

- JDK 21 or newer on the PATH to start Gradle (Gradle downloads the exact JDK it needs).
- Node.js 20+ and npm (only to build the web UI).

## Run it

```bash
cd web && npm install && npm run build && cd ..
./gradlew :server:run
```

Open <http://127.0.0.1:8787>. Data is stored in `./data/yvedge.db` (SQLite). Change the
location with `YVEDGE_DATA=/path`, the port with `YVEDGE_PORT=9000`. The server only listens
on 127.0.0.1 because there is no authentication.

`./run.sh` does the same thing in one step.

### First steps

1. **Market Data**: download EUR/USD or XAU/USD M1 bid/ask candles from Dukascopy for a date
   range you choose, or import an M1 CSV. A synthetic sample file for trying the app offline is
   in `samples/` (clearly labelled synthetic; do not draw conclusions from it).
2. **Workspace**: chart any timeframe from M1 to W1, add indicators (19 including market
   structure and pattern detection), draw levels.
3. **Market Replay**: pick a start date, step candle by candle or play, and trade with market,
   limit and stop orders, stop loss and take profit. A strategy assistant explains what a chosen
   strategy sees on the revealed candles. Sessions are saved and resumable.
4. **Strategies / Backtesting**: configure a reference strategy, run it over a period with
   in-sample/out-of-sample or walk-forward validation, inspect every trade.
5. **Live** (optional): connect a free cTrader demo account (setup in `doc/DATA_SOURCES.md`) or
   run the simulated feed over stored history. The scanner evaluates your strategies on each
   closed candle and proposes setups with entry, stop, target, size and the reasons, blocked
   when data is stale, the spread is wide or the market is closed. YvEdge never places orders:
   you trade at your broker and record the fill. Notifications in-app, on the desktop and on
   Telegram.
6. **Paper Trading** (optional, needs a connected feed): start a simulated account that trades on
   live minutes, by hand or with a strategy that trades automatically using the backtest engine.
   Orders take effect at the next minute and fill at its open; the account survives restarts and
   its trades go to the journal as "paper". Accounts on the simulated feed are labelled so.
7. **Calendar** (optional): import an economic calendar CSV or fetch this week's events, see
   the trading sessions in your time zone, and turn on the news filter in a backtest or the
   scanner to skip entries around scheduled releases. Periods without calendar data are reported
   as "not evaluated", never as "no news".
8. **Trading Journal**: every simulated trade is recorded; add notes, tags, screenshots and
   whether you followed your rules. Export to CSV.

## Development

```bash
./gradlew test                         # Kotlin unit and API tests
cd web && npm test && npx tsc --noEmit # UI unit tests and type check
cd web && npm run dev                  # UI with hot reload on :5173 (start the server too)
./gradlew :server:installDist && (cd web && npx playwright test --trace off)  # browser E2E
```

See `AGENTS.md` for conventions and correctness rules.

## Documentation

| Document | Contents |
|---|---|
| `doc/PRODUCT.md` | Product requirements |
| `doc/ARCHITECTURE.md` | Modules, data flow, domain model, API |
| `doc/SIMULATION.md` | Execution model and every simulation assumption |
| `doc/DATA_SOURCES.md` | Dukascopy and CSV import, cTrader live setup, economic calendar, formats, terms |
| `doc/STRATEGIES.md` | Reference strategies and their exact rules |
| `doc/CUSTOM_INDICATORS.md` | Writing an indicator |
| `doc/CUSTOM_STRATEGIES.md` | Writing a strategy |
| `doc/DECISIONS.md` | Judgement calls made during implementation |
| `doc/DEPENDENCIES.md` | Libraries, versions and licenses |
| `doc/KNOWN_LIMITATIONS.md` | What is missing or approximated |
| `doc/STATUS.md` | Roadmap status per phase |
