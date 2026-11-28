package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.server.db.JournalTrade
import java.time.Instant

object Journal {
    private val columns = listOf(
        "key", "source", "source_name", "symbol", "side", "lots", "entry_time_utc", "entry_price", "exit_time_utc", "exit_price",
        "stop_loss", "take_profit", "gross_pnl", "commission", "swap", "net_pnl", "risk_amount", "r_multiple", "exit_reason",
        "ambiguous", "gapped", "session", "entry_reason", "exit_note", "followed_plan", "tags", "notes", "mistakes",
    )

    fun toCsv(trades: List<JournalTrade>): String = buildString {
        appendLine(columns.joinToString(","))
        for (j in trades) {
            val t = j.trade
            val row = listOf(
                j.key, j.source, j.sourceName, t.symbol, t.side.name, t.lots.toPlainString(),
                Instant.ofEpochMilli(t.entryTime).toString(), t.entryPrice.toPlainString(),
                Instant.ofEpochMilli(t.exitTime).toString(), t.exitPrice.toPlainString(),
                t.stopLoss?.toPlainString() ?: "", t.takeProfit?.toPlainString() ?: "",
                t.grossPnl.toPlainString(), t.commission.toPlainString(), t.swap.toPlainString(), t.netPnl.toPlainString(),
                t.riskAmount?.toPlainString() ?: "", t.rMultiple?.toPlainString() ?: "", t.exitReason.name,
                t.ambiguous.toString(), t.gapped.toString(), j.session, t.entryReason, t.exitNote,
                j.journal.followedPlan?.toString() ?: "", j.journal.tags.joinToString(";"), j.journal.notes, j.journal.mistakes,
            )
            appendLine(row.joinToString(",") { escape(it) })
        }
    }

    private fun escape(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
