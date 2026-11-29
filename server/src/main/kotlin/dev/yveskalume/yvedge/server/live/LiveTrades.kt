package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.live.LiveTradeRecord
import dev.yveskalume.yvedge.core.live.LiveTrades
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.TradeStore
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import java.math.BigDecimal
import java.util.UUID

/**
 * Trades the user executed MANUALLY at their broker. Kept apart from simulated trades: own
 * table, and journal source "live". Closing one computes P&L from the instrument specification.
 */
class LiveTradesService(private val db: Database, private val instruments: InstrumentStore, private val journal: TradeStore, private val currency: () -> String) {

    fun list(): List<LiveTradeRecord> = db.read { c ->
        c.query("SELECT data FROM live_trades ORDER BY created_at DESC") { AppJson.decodeFromString(LiveTradeRecord.serializer(), it.getString(1)) }
    }

    fun get(id: String) = list().firstOrNull { it.id == id }

    fun open(r: LiveTradeRecord, now: Long): LiveTradeRecord {
        val inst = instruments.get(r.symbol) ?: throw IllegalArgumentException("Unknown instrument ${r.symbol}")
        require(r.lots.signum() > 0) { "Lots must be positive" }
        require(r.entryPrice.signum() > 0) { "Entry price must be positive" }
        require(r.exitPrice == null) { "Record the entry first, then close the trade" }
        val rec = r.copy(id = UUID.randomUUID().toString(), entryPrice = inst.roundPrice(r.entryPrice),
            stopLoss = r.stopLoss?.let { inst.roundPrice(it) }, takeProfit = r.takeProfit?.let { inst.roundPrice(it) })
        db.transaction { c -> c.update("INSERT INTO live_trades(id, created_at, data) VALUES (?,?,?)", rec.id, now, AppJson.encodeToString(LiveTradeRecord.serializer(), rec)) }
        return rec
    }

    fun close(id: String, exitPrice: BigDecimal, exitTime: Long, commission: BigDecimal, swap: BigDecimal, notes: String?): LiveTradeRecord {
        val r = get(id) ?: throw dev.yveskalume.yvedge.server.NotFoundException("Live trade $id not found")
        require(r.exitPrice == null) { "This trade is already closed" }
        require(exitTime >= r.entryTime) { "The exit cannot be before the entry" }
        val inst = instruments.get(r.symbol)!!
        val closed = r.copy(exitPrice = inst.roundPrice(exitPrice), exitTime = exitTime, commission = commission, swap = swap, notes = notes ?: r.notes)
        val trade = LiveTrades.toTrade(closed, inst, currency(), list().size.toLong())
        db.transaction { c -> c.update("UPDATE live_trades SET data = ? WHERE id = ?", AppJson.encodeToString(LiveTradeRecord.serializer(), closed), id) }
        journal.replaceAll(SOURCE, id, "Live (manual at broker)", listOf(trade))
        return closed
    }

    /** Realised net P&L of manual live trades closed on the UTC day of [now]. */
    fun realisedToday(now: Long): BigDecimal {
        val day = Math.floorDiv(now, 86_400_000L)
        return journal.list(source = SOURCE).filter { Math.floorDiv(it.trade.exitTime, 86_400_000L) == day }.fold(BigDecimal.ZERO) { a, j -> a + j.trade.netPnl }
    }

    companion object { const val SOURCE = "live" }
}
