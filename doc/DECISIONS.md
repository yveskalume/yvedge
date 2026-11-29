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
20. **Phase 5 started before formal validation of phases 1-4** because the user asked for live
    data. Scope is the manual-execution live assistant; live paper trading and the economic
    calendar are left for later.
21. **cTrader Open API is the first live provider.** It is free with a demo account; OANDA's API
    access was too expensive for the user and MT5's API is Windows-only. The protocol is
    implemented directly with Spotware's `.proto` files rather than an unofficial SDK.
22. **Read-only by construction.** OAuth asks for the `accounts` scope only, and the provider has
    no code path that sends order messages. The user places trades at the broker and records the
    fill in YvEdge.
23. **Setups only from fresh signals.** A setup is created only when the signal candle closed at
    most 2 minutes ago, so gap recovery or a restart never produces alerts for old signals.
24. **Proposed entry is the current bid (sell) or ask (buy)** at detection, not the signal
    candle's close, so risk and size reflect a price that can actually be traded.
25. **Staleness threshold scales with the clock rate**: base seconds + 2 s x rate. A real feed
    gets 2 s of slack; the simulator at x600 would otherwise flag every quote as stale.
26. **Typical spread = median of the last 600 quotes** (at least 20 needed); setups are blocked
    when the current spread exceeds a configurable multiple of it.
27. **Recovered history is bid-only.** cTrader trend bars carry one side; storing them with a
    missing ask is more honest than inventing a spread.
28. **Credentials prefer the OS keychain** through its command-line tool, avoiding a native
    dependency; the owner-only JSON file is the fallback and the UI labels it as not secure.
29. **Economic calendar from CSV files plus one optional weekly feed.** No free source with
    reliable history and clear terms was found, so backtests rely on calendar CSV files the user
    provides. The Forex Factory weekly JSON export is offered for live use only (it has no
    history), is opt-in, fetched on request or every 6 hours, and never more than once per 5
    minutes. No website is scraped.
30. **Coverage is declared per import, and absence of evidence is not evidence of absence.** Each
    import records the period, currencies and minimum impact it lists completely (defaults: first
    to last event day, currencies and lowest impact present in the file). The news filter is NOT
    EVALUATED outside coverage instead of assuming no news. Deleting an import deletes its events
    and its coverage together so the filter never trusts a period whose events are gone.
31. **Unevaluated news filter takes the entry and flags it by default.** Skipping would silently
    turn missing data into a different strategy; flagging keeps the result comparable with an
    unfiltered run and the warning makes the gap visible. "Skip entry" is available.
32. **The news filter only gates new entries.** Closing or tightening open positions before news
    is a different rule with its own costs; it is not modelled yet.
33. **All-day and tentative events never block.** Without a time there is no defensible window;
    blocking whole days would be a guess. They stay visible on the Calendar page.
34. **A blackout invalidates a confirmed live setup.** Other transient conditions (stale data, wide
    spread) only block entry, but a scheduled blackout usually lasts longer than a setup's expiry.
35. **Ambiguous numeric dates in calendar CSVs are read month-first** (the US export convention)
    unless a first component above 12 shows the file is day-first; the import says which was used.
36. **Live paper trading reuses the simulated broker on completed M1 bars**, not a separate
    quote-level engine. Results are then directly comparable with backtests and replay, and the
    execution rules stay in one place. The cost is minute resolution: stops are checked once a
    minute and equity is marked at minute closes.
37. **Every paper command takes effect at the next minute boundary.** Applying it to the minute in
    progress would let a market order fill at that minute's open, a price that was already visible
    when the order was given. Waiting for the next minute is conservative (up to a minute late)
    and keeps the account a deterministic function of its bars and commands.
38. **A paper account stores its own bars and commands** and is rebuilt from them on restart,
    like replay sessions. Its bars live in `paper_bars`, not the market bar store, so the
    "simulated data is never stored as market data" rule holds for accounts on the simulated feed.
39. **One instrument per paper account.** The simulated broker is single-instrument; a
    multi-instrument account would need shared margin and currency conversion across instruments.
    Several accounts can run side by side.
40. **Paper accounts are bound to the feed kind they were created on.** Mixing simulated-feed and
    live minutes in one account would make its results meaningless; it pauses instead.
41. **Strategy decision handling was moved out of the backtester into `DecisionExecutor`**, shared
    by backtests and paper accounts, so a strategy cannot trade differently in the two.

