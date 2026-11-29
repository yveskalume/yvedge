package dev.yveskalume.yvedge.core.execution

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Event-driven paper trading engine for one instrument. Bars must be fed in chronological order
 * with [onBar]; nothing here reads the system clock.
 *
 * Execution semantics (full list in doc/SIMULATION.md):
 * - Orders submitted at simulation time T are never filled at a price from before T. Market
 *   orders and manual closes fill at the OPEN of the next bar (buy at ask, sell at bid), plus
 *   adverse slippage.
 * - Long positions exit at bid, short positions exit at ask. Without ask data, ask = bid +
 *   [ExecutionConfig.fallbackSpread] and trades are tagged [AskSource.MODELED_SPREAD].
 * - Stops that are gapped through fill at the bar open (worse than requested). Limits and take
 *   profits gapped through fill at the open (better), as a real limit order would.
 * - If stop loss and take profit are both reachable inside one bar, the
 *   [ExecutionConfig.ambiguityPolicy] decides, and the trade is flagged ambiguous.
 * - A pending order filled inside a bar may have its stop loss hit in the same bar (conservative,
 *   flagged ambiguous); its take profit is never taken in the fill bar because the intrabar path
 *   is unknown.
 * - Money is BigDecimal, rounded half-even to 2 decimals when it is booked.
 */
class SimulatedBroker(
    val instrument: Instrument,
    val config: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
) {
    private val barMillis = Timeframe.M1.millis
    private val mc = MathContext.DECIMAL64

    /** Current simulation time: close time of the last processed bar. */
    var time: Long = Long.MIN_VALUE
        private set
    var balance: BigDecimal = config.initialBalance.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        private set
    var lastBar: MarketBar? = null
        private set

    private val _positions = mutableListOf<Position>()
    private val _pending = mutableListOf<PendingOrder>()
    private val queuedMarket = mutableListOf<PendingOrder>()
    private val queuedCloses = mutableListOf<CloseRequest>()
    private val _trades = mutableListOf<Trade>()
    private val _events = mutableListOf<ExecutionEvent>()

    val positions: List<Position> get() = _positions.toList()
    val pendingOrders: List<PendingOrder> get() = _pending.toList() + queuedMarket.toList()
    val trades: List<Trade> get() = _trades.toList()
    val events: List<ExecutionEvent> get() = _events.toList()

    private var nextId = 1L
    private var currentDay = Long.MIN_VALUE
    private var dayStartBalance = balance
    private var dayRealized = BigDecimal.ZERO
    private var entriesToday = 0

    private data class CloseRequest(val positionId: Long, val lots: BigDecimal?, val reason: ExitReason, val note: String)

    // ---------------------------------------------------------------- commands

    fun submit(request: OrderRequest): SubmitResult {
        val req = normalize(request)
        val reasons = validateNew(req, referenceEntry(req))
        if (reasons.isNotEmpty()) {
            log(EventType.ORDER_REJECTED, "Order rejected: ${reasons.joinToString("; ")}")
            return SubmitResult.Rejected(reasons)
        }
        val order = PendingOrder(nextId++, req, time)
        if (req.type == OrderType.MARKET) queuedMarket += order else _pending += order
        log(EventType.ORDER_ACCEPTED, "Accepted ${describe(req)}", orderId = order.id)
        return SubmitResult.Accepted(order.id)
    }

    fun cancelOrder(orderId: Long): Boolean {
        val removed = _pending.removeIf { it.id == orderId } || queuedMarket.removeIf { it.id == orderId }
        if (removed) log(EventType.ORDER_CANCELLED, "Order $orderId cancelled", orderId = orderId)
        return removed
    }

    /** Changes protective levels. They apply from the next bar. Returns rejection reasons, if any. */
    fun modifyPosition(positionId: Long, stopLoss: BigDecimal?, takeProfit: BigDecimal?): List<String> {
        val idx = _positions.indexOfFirst { it.id == positionId }
        if (idx < 0) return listOf("Position $positionId not found")
        val pos = _positions[idx]
        val sl = stopLoss?.let { instrument.roundPrice(it) }
        val tp = takeProfit?.let { instrument.roundPrice(it) }
        val bar = lastBar
        val reasons = mutableListOf<String>()
        if (bar != null) {
            val exitRef = exitPrice(pos.side, bar, Candle::close)
            if (pos.side == Side.BUY) {
                if (sl != null && sl >= exitRef) reasons += "Stop loss must be below the current bid ${exitRef.toPlainString()}"
                if (tp != null && tp <= exitRef) reasons += "Take profit must be above the current bid ${exitRef.toPlainString()}"
            } else {
                if (sl != null && sl <= exitRef) reasons += "Stop loss must be above the current ask ${exitRef.toPlainString()}"
                if (tp != null && tp >= exitRef) reasons += "Take profit must be below the current ask ${exitRef.toPlainString()}"
            }
        }
        if (reasons.isNotEmpty()) return reasons
        _positions[idx] = pos.copy(stopLoss = sl, takeProfit = tp)
        log(EventType.POSITION_MODIFIED, "Position $positionId: SL=${sl?.toPlainString() ?: "none"} TP=${tp?.toPlainString() ?: "none"}", positionId = positionId)
        return emptyList()
    }

    /** Queues a close at the next bar open. [lots] = null closes the whole position. */
    fun requestClose(positionId: Long, lots: BigDecimal? = null, reason: ExitReason = ExitReason.MANUAL, note: String = ""): List<String> {
        val pos = _positions.firstOrNull { it.id == positionId } ?: return listOf("Position $positionId not found")
        if (lots != null) {
            if (lots <= BigDecimal.ZERO || lots > pos.lots) return listOf("Close quantity must be between 0 and ${pos.lots.toPlainString()} lots")
            if (lots.remainder(instrument.quantityStep).signum() != 0) return listOf("Close quantity must be a multiple of ${instrument.quantityStep.toPlainString()} lots")
            val remaining = pos.lots - lots
            if (remaining.signum() > 0 && remaining < instrument.minQuantity) {
                return listOf("Remaining quantity ${remaining.toPlainString()} would be below the minimum ${instrument.minQuantity.toPlainString()} lots")
            }
        }
        queuedCloses += CloseRequest(positionId, lots, reason, note)
        return emptyList()
    }

    /** Closes everything at the last bar's close (used at the end of a backtest). */
    fun closeAllAtLastPrice(reason: ExitReason = ExitReason.END_OF_DATA) {
        val bar = lastBar ?: return
        for (pos in _positions.toList()) {
            close(pos, pos.lots, exitPrice(pos.side, bar, Candle::close), bar, time, reason, ambiguous = false, gapped = false, note = "Closed at last available price")
        }
        _pending.clear(); queuedMarket.clear(); queuedCloses.clear()
    }

    // ---------------------------------------------------------------- bar processing

    fun onBar(bar: MarketBar) {
        require(bar.time % barMillis == 0L) { "Bar time must be minute-aligned" }
        require(time == Long.MIN_VALUE || bar.time >= time) {
            "Bars must be chronological: got ${bar.time} at simulation time $time"
        }
        rollDay(bar.time)
        applySwaps(bar.time)

        val bid = bar.bid
        val ask = askCandle(bar)

        // 1. Manual / strategy closes at the open.
        for (req in queuedCloses.toList()) {
            val pos = _positions.firstOrNull { it.id == req.positionId } ?: continue
            val price = exitPrice(pos.side, bar, Candle::open, slip = true)
            close(pos, req.lots ?: pos.lots, price, bar, bar.time, req.reason, ambiguous = false, gapped = false, note = req.note.ifEmpty { "Closed at next bar open" })
        }
        queuedCloses.clear()

        // 2. Market orders at the open.
        for (order in queuedMarket.toList()) {
            val price = if (order.request.side == Side.BUY) adverse(Side.BUY, instrument.roundPrice(ask.open)) else adverse(Side.SELL, instrument.roundPrice(bid.open))
            openPosition(order, price, bar, intrabar = false)
        }
        queuedMarket.clear()

        // 3. Protective exits for positions that existed at the open.
        for (pos in _positions.toList()) {
            if (pos.filledIntrabar && pos.entryTime == bar.time) continue
            evaluateExits(pos, bar)
        }
        _positions.replaceAll { if (it.filledIntrabar) it.copy(filledIntrabar = false) else it }

        // 4. Pending orders: expire, then trigger.
        for (order in _pending.toList()) {
            val exp = order.request.expiresAt
            if (exp != null && exp <= bar.time) {
                _pending.remove(order)
                log(EventType.ORDER_EXPIRED, "Order ${order.id} expired", orderId = order.id)
                continue
            }
            val fill = triggerPrice(order.request, bid, ask) ?: continue
            _pending.remove(order)
            val pos = openPosition(order, fill, bar, intrabar = true) ?: continue
            conservativeEntryBarStop(pos, bar)
        }

        lastBar = bar
        time = bar.time + barMillis
        checkStopOut(bar)
    }

    // ---------------------------------------------------------------- state

    fun snapshot(): AccountSnapshot {
        val bar = lastBar
        val unrealized = if (bar == null) BigDecimal.ZERO else _positions.fold(BigDecimal.ZERO) { acc, p ->
            acc + money(pnlQuote(p.side, p.entryPrice, exitPrice(p.side, bar, Candle::close), p.lots), bar)
        }
        val used = if (bar == null) BigDecimal.ZERO else usedMargin(bar)
        val equity = balance + unrealized
        val free = equity - used
        val realized = _trades.fold(BigDecimal.ZERO) { acc, t -> acc + t.netPnl }
        return AccountSnapshot(
            time = time,
            currency = config.accountCurrency,
            balance = balance,
            equity = equity.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
            unrealizedPnl = unrealized.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
            realizedPnl = realized.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
            usedMargin = used.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
            freeMargin = free.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
            marginLevel = if (used.signum() == 0) null else equity.divide(used, 4, RoundingMode.HALF_EVEN),
            buyingPower = (free.max(BigDecimal.ZERO) * config.leverage).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN),
        )
    }

    /** Unrealized P&L of one position at the last close, in account currency. */
    fun unrealized(position: Position): BigDecimal {
        val bar = lastBar ?: return BigDecimal.ZERO
        return money(pnlQuote(position.side, position.entryPrice, exitPrice(position.side, bar, Candle::close), position.lots), bar)
            .setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
    }

    /** Current executable bid/ask (last close). */
    fun quote(): Pair<BigDecimal, BigDecimal>? {
        val bar = lastBar ?: return null
        return instrument.roundPrice(bar.bid.close) to instrument.roundPrice(askCandle(bar).close)
    }

    // ---------------------------------------------------------------- internals

    private fun normalize(r: OrderRequest) = r.copy(
        price = r.price?.let { instrument.roundPrice(it) },
        stopLoss = r.stopLoss?.let { instrument.roundPrice(it) },
        takeProfit = r.takeProfit?.let { instrument.roundPrice(it) },
    )

    private fun referenceEntry(req: OrderRequest): BigDecimal? {
        if (req.type != OrderType.MARKET) return req.price
        val bar = lastBar ?: return null
        return if (req.side == Side.BUY) instrument.roundPrice(askCandle(bar).close) else instrument.roundPrice(bar.bid.close)
    }

    /** Returns human-readable reasons why the order cannot be accepted. Empty = OK. */
    private fun validateNew(req: OrderRequest, entry: BigDecimal?): List<String> {
        val reasons = mutableListOf<String>()
        if (req.lots < instrument.minQuantity) {
            reasons += "Quantity ${req.lots.toPlainString()} lots is below the minimum ${instrument.minQuantity.toPlainString()} lots"
        } else if (req.lots.remainder(instrument.quantityStep).signum() != 0) {
            reasons += "Quantity ${req.lots.toPlainString()} lots is not a multiple of ${instrument.quantityStep.toPlainString()} lots"
        }
        if (req.type != OrderType.MARKET && req.price == null) reasons += "${req.type} orders need a price"
        if (limits.requireStopLoss && req.stopLoss == null) reasons += "A stop loss is required by the risk settings"

        val bar = lastBar
        if (req.type != OrderType.MARKET && req.price != null && bar != null) {
            val bidNow = instrument.roundPrice(bar.bid.close)
            val askNow = instrument.roundPrice(askCandle(bar).close)
            when {
                req.side == Side.BUY && req.type == OrderType.LIMIT && req.price >= askNow -> reasons += "Buy limit must be below the current ask ${askNow.toPlainString()}"
                req.side == Side.BUY && req.type == OrderType.STOP && req.price <= askNow -> reasons += "Buy stop must be above the current ask ${askNow.toPlainString()}"
                req.side == Side.SELL && req.type == OrderType.LIMIT && req.price <= bidNow -> reasons += "Sell limit must be above the current bid ${bidNow.toPlainString()}"
                req.side == Side.SELL && req.type == OrderType.STOP && req.price >= bidNow -> reasons += "Sell stop must be below the current bid ${bidNow.toPlainString()}"
            }
        }
        if (entry != null) reasons += protectiveLevelProblems(req.side, entry, req.stopLoss, req.takeProfit)
        if (reasons.isNotEmpty()) return reasons
        reasons += riskProblems(req, entry, extraQueued = true, bar = lastBar)
        return reasons
    }

    private fun protectiveLevelProblems(side: Side, entry: BigDecimal, sl: BigDecimal?, tp: BigDecimal?): List<String> {
        val r = mutableListOf<String>()
        if (side == Side.BUY) {
            if (sl != null && sl >= entry) r += "Stop loss ${sl.toPlainString()} must be below the entry ${entry.toPlainString()}"
            if (tp != null && tp <= entry) r += "Take profit ${tp.toPlainString()} must be above the entry ${entry.toPlainString()}"
        } else {
            if (sl != null && sl <= entry) r += "Stop loss ${sl.toPlainString()} must be above the entry ${entry.toPlainString()}"
            if (tp != null && tp >= entry) r += "Take profit ${tp.toPlainString()} must be below the entry ${entry.toPlainString()}"
        }
        return r
    }

    private fun riskProblems(req: OrderRequest, entry: BigDecimal?, extraQueued: Boolean, bar: MarketBar?): List<String> {
        val r = mutableListOf<String>()
        val queued = if (extraQueued) queuedMarket.size else 0
        limits.maxOpenPositions?.let { if (_positions.size + queued >= it) r += "Maximum of $it simultaneous positions reached" }
        limits.maxTradesPerDay?.let { if (entriesToday + queued >= it) r += "Maximum of $it trades per day reached" }
        limits.maxTotalLots?.let { max ->
            val total = _positions.fold(req.lots) { a, p -> a + p.lots }
            if (total > max) r += "Total exposure ${total.toPlainString()} lots would exceed the maximum ${max.toPlainString()} lots"
        }
        val snap = snapshot()
        limits.maxDailyLossPercent?.let { pct ->
            val dayPnl = dayRealized + snap.unrealizedPnl
            val limit = (dayStartBalance * pct).divide(HUNDRED, mc)
            if (dayPnl.negate() >= limit) r += "Daily loss limit of ${pct.toPlainString()}% reached"
        }
        if (entry != null && bar != null) {
            val margin = marginFor(req.lots, entry, bar)
            if (margin > snap.freeMargin) {
                r += "Insufficient free margin: requires ${margin.setScale(2, RoundingMode.HALF_EVEN).toPlainString()} ${config.accountCurrency}, available ${snap.freeMargin.toPlainString()}"
            }
            limits.maxRiskPerTradePercent?.let { pct ->
                val sl = req.stopLoss
                if (sl != null && snap.equity.signum() > 0) {
                    val risk = riskAmount(req.lots, entry, sl, bar)
                    val riskPct = (risk * HUNDRED).divide(snap.equity, mc)
                    if (riskPct > pct) r += "Risk ${riskPct.setScale(2, RoundingMode.HALF_EVEN).toPlainString()}% of equity exceeds the maximum ${pct.toPlainString()}% per trade"
                }
            }
            limits.maxEffectiveLeverage?.let { maxLev ->
                val notional = _positions.fold(money(req.lots * instrument.contractSize * entry, bar)) { a, p ->
                    a + money(p.lots * instrument.contractSize * p.entryPrice, bar)
                }
                if (snap.equity.signum() > 0 && notional.divide(snap.equity, mc) > maxLev) {
                    r += "Effective leverage would exceed ${maxLev.toPlainString()}x"
                }
            }
        }
        return r
    }

    private fun openPosition(order: PendingOrder, price: BigDecimal, bar: MarketBar, intrabar: Boolean): Position? {
        val req = order.request
        val problems = protectiveLevelProblems(req.side, price, req.stopLoss, req.takeProfit) +
            riskProblems(req, price, extraQueued = false, bar = bar)
        if (problems.isNotEmpty()) {
            log(EventType.ORDER_REJECTED, "Order ${order.id} not filled at ${price.toPlainString()}: ${problems.joinToString("; ")}", orderId = order.id)
            return null
        }
        val commission = (config.commissionPerLotPerSide * req.lots).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        balance -= commission
        val spread = instrument.roundPrice(askCandle(bar).open) - instrument.roundPrice(bar.bid.open)
        val pos = Position(
            id = order.id,
            side = req.side,
            lots = req.lots,
            entryPrice = price,
            entryTime = bar.time,
            stopLoss = req.stopLoss,
            takeProfit = req.takeProfit,
            initialStopLoss = req.stopLoss,
            initialLots = req.lots,
            entryCommission = commission,
            swap = BigDecimal.ZERO.setScale(MONEY_SCALE),
            spreadAtEntry = spread,
            askSource = if (bar.ask != null) AskSource.DATA else AskSource.MODELED_SPREAD,
            source = req.source,
            reason = req.reason,
            filledIntrabar = intrabar,
        )
        _positions += pos
        entriesToday++
        log(EventType.ORDER_FILLED, "${req.side} ${req.lots.toPlainString()} ${instrument.symbol} filled at ${price.toPlainString()}${if (intrabar) " (intrabar)" else " (bar open)"}", orderId = order.id, positionId = pos.id)
        return pos
    }

    private fun evaluateExits(pos: Position, bar: MarketBar) {
        val c = exitCandle(pos.side, bar)
        val sl = pos.stopLoss
        val tp = pos.takeProfit
        val long = pos.side == Side.BUY
        val open = instrument.roundPrice(c.open)

        // Gap at the open.
        if (sl != null && (if (long) open <= sl else open >= sl)) {
            close(pos, pos.lots, adverse(pos.side.opposite(), open), bar, bar.time, ExitReason.STOP_LOSS, false, gapped = open.compareTo(sl) != 0, note = "Stop loss; bar opened beyond the stop")
            return
        }
        if (tp != null && (if (long) open >= tp else open <= tp)) {
            close(pos, pos.lots, open, bar, bar.time, ExitReason.TAKE_PROFIT, false, false, note = "Take profit; bar opened beyond the target")
            return
        }
        val slHit = sl != null && (if (long) instrument.roundPrice(c.low) <= sl else instrument.roundPrice(c.high) >= sl)
        val tpHit = tp != null && (if (long) instrument.roundPrice(c.high) >= tp else instrument.roundPrice(c.low) <= tp)
        when {
            slHit && tpHit -> {
                val slFirst = config.ambiguityPolicy == AmbiguityPolicy.STOP_LOSS_FIRST
                if (slFirst) close(pos, pos.lots, adverse(pos.side.opposite(), sl!!), bar, bar.time, ExitReason.STOP_LOSS, true, false, "Stop loss and take profit both inside the bar; assumed stop loss first")
                else close(pos, pos.lots, tp!!, bar, bar.time, ExitReason.TAKE_PROFIT, true, false, "Stop loss and take profit both inside the bar; assumed take profit first")
            }
            slHit -> close(pos, pos.lots, adverse(pos.side.opposite(), sl!!), bar, bar.time, ExitReason.STOP_LOSS, false, false, "Stop loss")
            tpHit -> close(pos, pos.lots, tp!!, bar, bar.time, ExitReason.TAKE_PROFIT, false, false, "Take profit")
        }
    }

    /** A position filled intrabar: the stop may have been hit later in the same bar. */
    private fun conservativeEntryBarStop(pos: Position, bar: MarketBar) {
        val sl = pos.stopLoss ?: return
        val c = exitCandle(pos.side, bar)
        val hit = if (pos.side == Side.BUY) instrument.roundPrice(c.low) <= sl else instrument.roundPrice(c.high) >= sl
        if (hit) {
            close(pos, pos.lots, adverse(pos.side.opposite(), sl), bar, bar.time, ExitReason.STOP_LOSS, ambiguous = true, gapped = false,
                note = "Stop loss reachable in the same bar as the entry; intrabar order unknown, assumed hit")
        }
    }

    private fun triggerPrice(req: OrderRequest, bid: Candle, ask: Candle): BigDecimal? {
        val p = req.price ?: return null
        return when (req.side) {
            Side.BUY -> {
                val o = instrument.roundPrice(ask.open)
                when (req.type) {
                    OrderType.LIMIT -> if (instrument.roundPrice(ask.low) <= p) o.min(p) else null
                    OrderType.STOP -> if (instrument.roundPrice(ask.high) >= p) adverse(Side.BUY, o.max(p)) else null
                    OrderType.MARKET -> null
                }
            }
            Side.SELL -> {
                val o = instrument.roundPrice(bid.open)
                when (req.type) {
                    OrderType.LIMIT -> if (instrument.roundPrice(bid.high) >= p) o.max(p) else null
                    OrderType.STOP -> if (instrument.roundPrice(bid.low) <= p) adverse(Side.SELL, o.min(p)) else null
                    OrderType.MARKET -> null
                }
            }
        }
    }

    private fun close(
        pos: Position, lots: BigDecimal, price: BigDecimal, bar: MarketBar, at: Long, reason: ExitReason,
        ambiguous: Boolean, gapped: Boolean, note: String,
    ) {
        val closeLots = lots.min(pos.lots)
        val fraction = closeLots.divide(pos.lots, mc)
        val entryCommission = (pos.entryCommission * fraction).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        val swap = (pos.swap * fraction).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        val exitCommission = (config.commissionPerLotPerSide * closeLots).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        val gross = money(pnlQuote(pos.side, pos.entryPrice, price, closeLots), bar, price).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
        val net = gross - entryCommission - exitCommission + swap
        balance += gross - exitCommission
        dayRealized += net

        val risk = pos.initialStopLoss?.let { riskAmount(closeLots, pos.entryPrice, it, bar).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN) }
        val r = risk?.takeIf { it.signum() > 0 }?.let { net.divide(it, 2, RoundingMode.HALF_EVEN) }

        val trade = Trade(
            id = (_trades.size + 1).toLong(),
            positionId = pos.id,
            symbol = instrument.symbol,
            side = pos.side,
            lots = closeLots,
            entryTime = pos.entryTime,
            entryPrice = pos.entryPrice,
            exitTime = at,
            exitPrice = price,
            stopLoss = pos.initialStopLoss,
            takeProfit = pos.takeProfit,
            grossPnl = gross,
            commission = entryCommission + exitCommission,
            swap = swap,
            netPnl = net,
            riskAmount = risk,
            rMultiple = r,
            exitReason = reason,
            ambiguous = ambiguous,
            gapped = gapped,
            spreadAtEntry = pos.spreadAtEntry,
            askSource = pos.askSource,
            source = pos.source,
            entryReason = pos.reason,
            exitNote = note,
        )
        _trades += trade
        val remaining = pos.lots - closeLots
        val idx = _positions.indexOfFirst { it.id == pos.id }
        if (remaining.signum() == 0) {
            _positions.removeAt(idx)
        } else {
            _positions[idx] = pos.copy(
                lots = remaining,
                entryCommission = pos.entryCommission - entryCommission,
                swap = pos.swap - swap,
            )
        }
        log(EventType.POSITION_CLOSED, "Closed ${closeLots.toPlainString()} lots of position ${pos.id} at ${price.toPlainString()} ($reason): net ${net.toPlainString()} ${config.accountCurrency}", positionId = pos.id)
    }

    private fun applySwaps(barTime: Long) {
        // Rollover boundaries in (previous bar open, this bar open]: a position that is open when the
        // bar starting at the boundary begins is charged.
        val prevOpen = lastBar?.time ?: return
        if (_positions.isEmpty()) return
        val rolloverOffset = config.rolloverHourUtc * 3_600_000L
        var boundary = Math.floorDiv(prevOpen - rolloverOffset, DAY) * DAY + rolloverOffset
        if (boundary <= prevOpen) boundary += DAY
        while (boundary <= barTime) {
            for (i in _positions.indices) {
                val p = _positions[i]
                val perLot = if (p.side == Side.BUY) config.swapLongPerLot else config.swapShortPerLot
                if (perLot.signum() == 0) continue
                val amount = (perLot * p.lots).setScale(MONEY_SCALE, RoundingMode.HALF_EVEN)
                balance += amount
                _positions[i] = p.copy(swap = p.swap + amount)
                log(EventType.SWAP, "Financing ${amount.toPlainString()} ${config.accountCurrency} on position ${p.id}", positionId = p.id)
            }
            boundary += DAY
        }
    }

    private fun checkStopOut(bar: MarketBar) {
        if (_positions.isEmpty()) return
        val used = usedMargin(bar)
        if (used.signum() == 0) return
        // Conservative: evaluate equity at the worst price of the bar for each position.
        val worst = _positions.fold(balance) { acc, p ->
            val px = if (p.side == Side.BUY) instrument.roundPrice(bar.bid.low) else instrument.roundPrice(askCandle(bar).high)
            acc + money(pnlQuote(p.side, p.entryPrice, px, p.lots), bar)
        }
        if (worst.divide(used, mc) < config.stopOutLevel) {
            log(EventType.STOP_OUT, "Margin level fell below ${config.stopOutLevel.toPlainString()}; closing all positions at the worst bar price")
            for (p in _positions.toList()) {
                val px = if (p.side == Side.BUY) instrument.roundPrice(bar.bid.low) else instrument.roundPrice(askCandle(bar).high)
                close(p, p.lots, px, bar, bar.time, ExitReason.STOP_OUT, ambiguous = true, gapped = false, note = "Stop-out at the worst price of the bar (approximation)")
            }
        }
    }

    private fun rollDay(barTime: Long) {
        val day = Math.floorDiv(barTime, DAY)
        if (day != currentDay) {
            currentDay = day
            dayStartBalance = balance
            dayRealized = BigDecimal.ZERO
            entriesToday = 0
        }
    }

    private fun usedMargin(bar: MarketBar): BigDecimal = _positions.fold(BigDecimal.ZERO) { acc, p ->
        acc + marginFor(p.lots, instrument.roundPrice(bar.bid.close), bar)
    }

    fun marginFor(lots: BigDecimal, price: BigDecimal, bar: MarketBar? = lastBar): BigDecimal {
        val notional = lots * instrument.contractSize * price
        return money(notional, bar, price).divide(config.leverage, mc)
    }

    /** Loss at the stop plus round-trip commission, in account currency. */
    fun riskAmount(lots: BigDecimal, entry: BigDecimal, stop: BigDecimal, bar: MarketBar? = lastBar): BigDecimal {
        val distance = (entry - stop).abs()
        val loss = money(distance * lots * instrument.contractSize, bar, stop)
        val commission = config.commissionPerLotPerSide * lots * BigDecimal(2)
        return loss + commission
    }

    private fun pnlQuote(side: Side, entry: BigDecimal, exit: BigDecimal, lots: BigDecimal): BigDecimal =
        (exit - entry) * BigDecimal(side.sign) * lots * instrument.contractSize

    /** Converts an amount in the instrument's quote currency into the account currency. */
    private fun money(amountInQuote: BigDecimal, bar: MarketBar?, rateHint: BigDecimal? = null): BigDecimal {
        val acc = config.accountCurrency
        val quote = instrument.quoteCurrency
        if (acc == quote) return amountInQuote
        if (acc == instrument.baseCurrency) {
            val rate = rateHint ?: bar?.let { instrument.roundPrice(it.bid.close) }
                ?: throw ConversionUnavailableException("No ${instrument.symbol} price available to convert $quote to $acc")
            return amountInQuote.divide(rate, mc)
        }
        config.staticRates[quote + acc]?.let { return amountInQuote * it }
        config.staticRates[acc + quote]?.let { return amountInQuote.divide(it, mc) }
        throw ConversionUnavailableException("No conversion rate from $quote to $acc. Add a static rate ${quote}${acc} in the account settings.")
    }

    private fun askCandle(bar: MarketBar): Candle = bar.ask ?: bar.bid.let {
        val s = config.fallbackSpread.toDouble()
        Candle(it.time, it.open + s, it.high + s, it.low + s, it.close + s, it.volume)
    }

    private fun exitCandle(side: Side, bar: MarketBar): Candle = if (side == Side.BUY) bar.bid else askCandle(bar)

    private fun exitPrice(side: Side, bar: MarketBar, field: (Candle) -> Double, slip: Boolean = false): BigDecimal {
        val p = instrument.roundPrice(field(exitCandle(side, bar)))
        return if (slip) adverse(side.opposite(), p) else p
    }

    /** Applies adverse slippage for an order executing on [side]. */
    private fun adverse(side: Side, price: BigDecimal): BigDecimal {
        if (config.slippage.signum() == 0) return price
        return instrument.roundPrice(if (side == Side.BUY) price + config.slippage else price - config.slippage)
    }

    private fun describe(r: OrderRequest) = buildString {
        append("${r.side} ${r.type} ${r.lots.toPlainString()} ${instrument.symbol}")
        r.price?.let { append(" @ ${it.toPlainString()}") }
        r.stopLoss?.let { append(" SL ${it.toPlainString()}") }
        r.takeProfit?.let { append(" TP ${it.toPlainString()}") }
    }

    private fun log(type: EventType, message: String, orderId: Long? = null, positionId: Long? = null) {
        _events += ExecutionEvent(time, type, message, orderId, positionId)
    }

    companion object {
        const val MONEY_SCALE = 2
        private const val DAY = 86_400_000L
        private val HUNDRED = BigDecimal(100)
    }
}

fun Side.opposite(): Side = if (this == Side.BUY) Side.SELL else Side.BUY
