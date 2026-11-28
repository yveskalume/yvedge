# Decisions log

Judgement calls made where `PRODUCT.md` left room, with the reasoning. Newest last.

1. **Replaced the Compose Multiplatform starter** with Ktor + React as `PRODUCT.md` specifies
   (confirmed by the owner before work started).
2. **Two Gradle modules (`core`, `server`)** plus `web/`. The split enforces "core trading logic
   must not depend on Ktor, SQLite or the frontend" at compile time; finer modules were not
   justified yet.
3. **Own indicator implementations, TA4J as a test oracle.** Incremental, look-ahead-safe
   evaluation over our candle model is simpler with small pure functions; TA4J cross-checks
   SMA/EMA/RSI/ATR in tests. TA4J is pinned to 0.22.6 because 0.22.7+ require Java 25.
4. **EMA seeding = SMA of the first N values; RSI/ATR = Wilder smoothing seeded with a simple
   average** (TradingView convention). Values are `null` during warm-up.
5. **Candle prices are doubles, money is BigDecimal.** Feeds have fixed decimals; prices are
   rounded to the tick grid (half-even) before execution maths. Money is booked at 2 decimals
   half-even.
6. **Bid and ask stored per minute.** Dukascopy provides both, so fills use real spreads; ask is
   modelled from a configured spread only when missing, and the trade records which.
7. **Market orders fill at the next M1 open**, including manual replay orders, so the user can
   never trade at a price already shown.
8. **Ambiguous bars default to stop-first**, and an intrabar pending fill never takes its target in
   the same bar. Both are flagged. Tick data would resolve them; tick import is not built yet.
9. **D1 starts at 00:00 UTC, W1 on Sunday 00:00 UTC.** Simple and transparent. Many FX platforms
   use a 17:00 New York day; that convention may be added as an option later.
10. **Weekend gap heuristic**: a gap starting Friday >= 19:00 UTC and ending Sunday or before
    Monday 02:00 UTC is an expected closure; other gaps of 5+ minutes are reported (the daily gold
    break shows up and is explained in the UI).
11. **Replay sessions persist as config + actions + cursor** and are rebuilt deterministically,
    instead of serialising broker state. One source of truth, trivially reproducible.
12. **Strategy tolerances are ATR multiples** (Breakout and Retest) so one parameter set works on
    instruments with very different pip values.
13. **Short side of Breakout and Retest mirrors prices** and runs the long code, so the two sides
    cannot drift apart.
14. **Strategy state machines start at the window start** (no trading state carried from warm-up);
    indicators are warm from `warmupDays` of earlier data.
15. **Walk-forward = consecutive independent windows with fixed parameters.** There is no
    optimiser in this version, so there is nothing to re-fit per window; segments show stability.
16. **R multiple includes commission in the risk** so a clean stop is exactly -1R.
17. **Server binds to 127.0.0.1** because there is no authentication.
18. **TradingView attribution**: the Lightweight Charts license requires crediting TradingView with
    a link; the chart attribution logo is kept on and an About panel links to tradingview.com.
19. **No Dukascopy data is committed.** Its redistribution terms were not verifiable; the repo
    ships a clearly labelled synthetic sample instead.
