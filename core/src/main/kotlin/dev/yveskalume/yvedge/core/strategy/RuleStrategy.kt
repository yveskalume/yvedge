package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.indicator.AtrIndicator
import dev.yveskalume.yvedge.core.indicator.IndicatorRegistry
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Timeframe
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A no-code strategy: a typed, versioned expression tree. It is interpreted, never compiled or
 * evaluated as code, and runs on the same engine as the coded strategies.
 */
@Serializable
data class RuleStrategySpec(
    val formatVersion: Int = 1,
    val name: String,
    val entryTimeframe: Timeframe = Timeframe.M15,
    val long: RuleSide? = null,
    val short: RuleSide? = null,
    /** Optional: close an open position when this becomes true (evaluated on the entry timeframe). */
    val exitLong: Cond? = null,
    val exitShort: Cond? = null,
)

@Serializable
data class RuleSide(
    val condition: Cond,
    val stop: StopRule = StopRule.Atr(),
    /** Target = rewardRisk x stop distance. */
    val rewardRisk: Double = 2.0,
    /** Overrides the backtest's risk per trade when set. */
    val riskPercent: Double? = null,
)

@Serializable
enum class PriceField { OPEN, HIGH, LOW, CLOSE }

@Serializable
enum class CompareOp(val symbol: String) { GT(">"), GTE(">="), LT("<"), LTE("<=") }

@Serializable
sealed interface Operand {
    @Serializable @SerialName("price")
    data class Price(val field: PriceField = PriceField.CLOSE, val timeframe: Timeframe? = null, val barsAgo: Int = 0) : Operand

    @Serializable @SerialName("indicator")
    data class Ind(val id: String, val params: Map<String, Double> = emptyMap(), val output: String = "value", val timeframe: Timeframe? = null, val barsAgo: Int = 0) : Operand

    @Serializable @SerialName("const")
    data class Const(val value: Double) : Operand
}

@Serializable
sealed interface Cond {
    @Serializable @SerialName("all")
    data class All(val conditions: List<Cond>) : Cond

    @Serializable @SerialName("any")
    data class AnyOf(val conditions: List<Cond>) : Cond

    @Serializable @SerialName("not")
    data class Not(val condition: Cond) : Cond

    @Serializable @SerialName("compare")
    data class Compare(val left: Operand, val op: CompareOp, val right: Operand) : Cond

    /** left crosses above right on the latest closed bar: left[1] <= right[1] and left[0] > right[0]. */
    @Serializable @SerialName("crossAbove")
    data class CrossAbove(val left: Operand, val right: Operand) : Cond

    @Serializable @SerialName("crossBelow")
    data class CrossBelow(val left: Operand, val right: Operand) : Cond

    /** Session filter; [choice] indexes [SESSION_CHOICES]. */
    @Serializable @SerialName("session")
    data class Session(val choice: Int) : Cond

    /** Latest Break of Structure / Change of Character on [timeframe] points in [bullish] direction. */
    @Serializable @SerialName("structure")
    data class Structure(val bullish: Boolean, val timeframe: Timeframe? = null, val left: Int = 5, val right: Int = 3) : Cond
}

@Serializable
sealed interface StopRule {
    /** Stop at close -/+ multiple x ATR(period) of the entry timeframe. */
    @Serializable @SerialName("atr")
    data class Atr(val multiple: Double = 2.0, val period: Int = 14) : StopRule

    /** Stop beyond the latest confirmed swing low (long) / high (short) plus a buffer in ATR. */
    @Serializable @SerialName("swing")
    data class Swing(val left: Int = 5, val right: Int = 3, val bufferAtr: Double = 0.2) : StopRule
}

class RuleValidationException(val problems: List<String>) : IllegalArgumentException(problems.joinToString("; "))

/** Validates a spec and turns it into a [StrategyDefinition]. */
class RuleStrategy(val spec: RuleStrategySpec) : StrategyDefinition {
    override val id = ID
    override val name = spec.name
    override val description = "Visual strategy built from rules"
    override val version = spec.formatVersion
    override val parameters: List<ParameterSpec> = emptyList()

    init {
        val problems = validate(spec)
        if (problems.isNotEmpty()) throw RuleValidationException(problems)
    }

    override fun timeframes(params: Map<String, Double>): Set<Timeframe> {
        val out = mutableSetOf(spec.entryTimeframe)
        fun op(o: Operand) { when (o) { is Operand.Price -> o.timeframe?.let(out::add); is Operand.Ind -> o.timeframe?.let(out::add); is Operand.Const -> {} } }
        fun walk(c: Cond) {
            when (c) {
                is Cond.All -> c.conditions.forEach(::walk)
                is Cond.AnyOf -> c.conditions.forEach(::walk)
                is Cond.Not -> walk(c.condition)
                is Cond.Compare -> { op(c.left); op(c.right) }
                is Cond.CrossAbove -> { op(c.left); op(c.right) }
                is Cond.CrossBelow -> { op(c.left); op(c.right) }
                is Cond.Structure -> c.timeframe?.let(out::add)
                is Cond.Session -> {}
            }
        }
        listOfNotNull(spec.long?.condition, spec.short?.condition, spec.exitLong, spec.exitShort).forEach(::walk)
        return out
    }

    override fun entryTimeframe(params: Map<String, Double>) = spec.entryTimeframe

    override fun create(params: Map<String, Double>): StrategyInstance = StrategyInstance { ctx ->
        val eval = Evaluator(ctx, spec.entryTimeframe)
        val conditions = mutableListOf<Condition>()
        val decisions = mutableListOf<Decision>()
        for (pos in ctx.positions) {
            val exit = if (pos.side == Side.BUY) spec.exitLong else spec.exitShort
            if (exit != null) {
                val r = eval.eval(exit, "Exit ${if (pos.side == Side.BUY) "long" else "short"}: ")
                conditions += r.conditions
                if (r.value == true) decisions += Decision.Exit(pos.id, "Exit rule met")
            }
        }
        var state = "No signal"
        for ((side, rules) in listOf(Side.BUY to spec.long, Side.SELL to spec.short)) {
            if (rules == null) continue
            val label = if (side == Side.BUY) "Long" else "Short"
            val r = eval.eval(rules.condition, "$label: ")
            conditions += r.conditions
            if (r.value == true && ctx.positions.isEmpty() && decisions.none { it is Decision.Enter }) {
                val close = ctx.frame(spec.entryTimeframe).last()?.close ?: continue
                val stop = eval.stop(rules.stop, side, close)
                if (stop == null) {
                    conditions += Condition("$label: stop could be placed", ConditionStatus.FAILED, "no ATR or confirmed swing yet")
                    continue
                }
                val risk = kotlin.math.abs(close - stop)
                val target = if (side == Side.BUY) close + rules.rewardRisk * risk else close - rules.rewardRisk * risk
                decisions += Decision.Enter(side, stop, target, rules.riskPercent)
                state = "$label signal"
            }
        }
        Evaluation(decisions, conditions, state)
    }

    private class Result(val value: Boolean?, val conditions: List<Condition>)

    private class Evaluator(val ctx: StrategyContext, val entry: Timeframe) {
        fun eval(c: Cond, prefix: String): Result = when (c) {
            is Cond.All -> {
                val rs = c.conditions.map { eval(it, prefix) }
                Result(if (rs.any { it.value == false }) false else if (rs.all { it.value == true }) true else null, rs.flatMap { it.conditions })
            }
            is Cond.AnyOf -> {
                val rs = c.conditions.map { eval(it, prefix) }
                val v = if (rs.any { it.value == true }) true else if (rs.all { it.value == false }) false else null
                Result(v, listOf(Condition(prefix + "any of " + rs.size + " groups", status(v))) + rs.flatMap { it.conditions })
            }
            is Cond.Not -> {
                val r = eval(c.condition, prefix + "NOT ")
                Result(r.value?.not(), r.conditions)
            }
            is Cond.Compare -> {
                val a = value(c.left, 0); val b = value(c.right, 0)
                val v = if (a == null || b == null) null else when (c.op) { CompareOp.GT -> a > b; CompareOp.GTE -> a >= b; CompareOp.LT -> a < b; CompareOp.LTE -> a <= b }
                leaf(prefix + "${label(c.left)} ${c.op.symbol} ${label(c.right)}", v, "${fmt(a)} vs ${fmt(b)}")
            }
            is Cond.CrossAbove -> cross(c.left, c.right, true, prefix)
            is Cond.CrossBelow -> cross(c.left, c.right, false, prefix)
            is Cond.Session -> {
                val s = sessionCondition(ctx.time, c.choice.coerceIn(0, SESSION_CHOICES.lastIndex))
                Result(s.status == ConditionStatus.SATISFIED, listOf(s.copy(label = prefix + s.label)))
            }
            is Cond.Structure -> {
                val last = ctx.frame(c.timeframe ?: entry).structureBreaks(c.left, c.right).lastOrNull()
                val bullishNow = last?.let { it.position == dev.yveskalume.yvedge.core.indicator.AnnotationPosition.ABOVE }
                leaf(prefix + "latest ${c.timeframe ?: entry} structure break is ${if (c.bullish) "bullish" else "bearish"}",
                    bullishNow?.let { it == c.bullish }, last?.let { "${it.text} at %.5f".format(it.price) } ?: "no break yet")
            }
        }

        private fun cross(l: Operand, r: Operand, above: Boolean, prefix: String): Result {
            val a0 = value(l, 0); val a1 = value(l, 1); val b0 = value(r, 0); val b1 = value(r, 1)
            val v = if (a0 == null || a1 == null || b0 == null || b1 == null) null
            else if (above) a1 <= b1 && a0 > b0 else a1 >= b1 && a0 < b0
            return leaf(prefix + "${label(l)} crosses ${if (above) "above" else "below"} ${label(r)}", v, "${fmt(a1)}->${fmt(a0)} vs ${fmt(b1)}->${fmt(b0)}")
        }

        private fun leaf(label: String, v: Boolean?, detail: String) = Result(v, listOf(Condition(label, status(v), detail)))
        private fun status(v: Boolean?) = when (v) { true -> ConditionStatus.SATISFIED; false -> ConditionStatus.FAILED; null -> ConditionStatus.PENDING }

        fun value(o: Operand, extraBarsAgo: Int): Double? = when (o) {
            is Operand.Const -> o.value
            is Operand.Price -> ctx.frame(o.timeframe ?: entry).last(o.barsAgo + extraBarsAgo)?.let { field(it, o.field) }
            is Operand.Ind -> IndicatorRegistry.get(o.id)?.let { ctx.frame(o.timeframe ?: entry).value(it, o.params, o.output, o.barsAgo + extraBarsAgo) }
        }

        fun stop(rule: StopRule, side: Side, close: Double): Double? {
            val f = ctx.frame(entry)
            return when (rule) {
                is StopRule.Atr -> f.value(AtrIndicator, mapOf("period" to rule.period.toDouble()))?.let { if (side == Side.BUY) close - rule.multiple * it else close + rule.multiple * it }
                is StopRule.Swing -> {
                    val atr = f.value(AtrIndicator, mapOf("period" to 14.0)) ?: return null
                    val type = if (side == Side.BUY) SwingType.LOW else SwingType.HIGH
                    val s = f.confirmedSwings(rule.left, rule.right).lastOrNull { it.type == type } ?: return null
                    val stop = if (side == Side.BUY) s.price - rule.bufferAtr * atr else s.price + rule.bufferAtr * atr
                    if ((side == Side.BUY && stop >= close) || (side == Side.SELL && stop <= close)) null else stop
                }
            }
        }

        private fun field(c: Candle, f: PriceField) = when (f) { PriceField.OPEN -> c.open; PriceField.HIGH -> c.high; PriceField.LOW -> c.low; PriceField.CLOSE -> c.close }

        fun label(o: Operand): String = when (o) {
            is Operand.Const -> fmt(o.value)
            is Operand.Price -> "${o.timeframe ?: entry} ${o.field.name.lowercase()}${ago(o.barsAgo)}"
            is Operand.Ind -> "${o.timeframe ?: entry} ${o.id.uppercase()}(${o.params.values.joinToString(",") { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }})" +
                (if (o.output != "value") ".${o.output}" else "") + ago(o.barsAgo)
        }

        private fun ago(n: Int) = if (n == 0) "" else "[$n bars ago]"
        private fun fmt(x: Double?) = x?.let { if (kotlin.math.abs(it) >= 100) "%.2f".format(it) else "%.5f".format(it) } ?: "n/a"
    }

    companion object {
        const val ID = "rule-builder"
        private const val MAX_DEPTH = 6
        private const val MAX_NODES = 60

        fun validate(spec: RuleStrategySpec): List<String> {
            val problems = mutableListOf<String>()
            if (spec.formatVersion != 1) problems += "Unsupported rule format version ${spec.formatVersion}"
            if (spec.name.isBlank()) problems += "A name is required"
            if (spec.long == null && spec.short == null) problems += "Define rules for long entries, short entries or both"
            var nodes = 0
            fun op(o: Operand, where: String) {
                when (o) {
                    is Operand.Const -> if (!o.value.isFinite()) problems += "$where: constant must be a finite number"
                    is Operand.Price -> if (o.barsAgo !in 0..500) problems += "$where: bars ago must be between 0 and 500"
                    is Operand.Ind -> {
                        val ind = IndicatorRegistry.get(o.id)
                        if (ind == null) problems += "$where: unknown indicator '${o.id}'"
                        else if (ind.metadata.outputs.none { it.key == o.output }) problems += "$where: ${ind.metadata.name} has no output '${o.output}' (outputs: ${ind.metadata.outputs.joinToString { it.key }})"
                        else ind.metadata.parameters.forEach { p ->
                            val v = o.params[p.key]
                            if (v != null && (v < p.min || v > p.max)) problems += "$where: ${ind.metadata.name} ${p.label} must be between ${p.min} and ${p.max}"
                        }
                        if (o.barsAgo !in 0..500) problems += "$where: bars ago must be between 0 and 500"
                    }
                }
            }
            fun walk(c: Cond, depth: Int, where: String) {
                nodes++
                if (depth > MAX_DEPTH) { problems += "$where: conditions are nested more than $MAX_DEPTH levels"; return }
                when (c) {
                    is Cond.All -> { if (c.conditions.isEmpty()) problems += "$where: an AND group is empty"; c.conditions.forEach { walk(it, depth + 1, where) } }
                    is Cond.AnyOf -> { if (c.conditions.isEmpty()) problems += "$where: an OR group is empty"; c.conditions.forEach { walk(it, depth + 1, where) } }
                    is Cond.Not -> walk(c.condition, depth + 1, where)
                    is Cond.Compare -> { op(c.left, where); op(c.right, where) }
                    is Cond.CrossAbove -> { op(c.left, where); op(c.right, where) }
                    is Cond.CrossBelow -> { op(c.left, where); op(c.right, where) }
                    is Cond.Session -> if (c.choice !in SESSION_CHOICES.indices) problems += "$where: unknown session"
                    is Cond.Structure -> if (c.left !in 1..50 || c.right !in 1..50) problems += "$where: swing settings must be between 1 and 50"
                }
            }
            spec.long?.let { side(it, "Long", problems); walk(it.condition, 1, "Long") }
            spec.short?.let { side(it, "Short", problems); walk(it.condition, 1, "Short") }
            spec.exitLong?.let { walk(it, 1, "Exit long") }
            spec.exitShort?.let { walk(it, 1, "Exit short") }
            if (nodes > MAX_NODES) problems += "Too many conditions ($nodes > $MAX_NODES)"
            return problems
        }

        private fun side(s: RuleSide, where: String, problems: MutableList<String>) {
            if (!(s.rewardRisk > 0 && s.rewardRisk <= 20)) problems += "$where: reward:risk must be between 0 and 20"
            s.riskPercent?.let { if (!(it > 0 && it <= 10)) problems += "$where: risk % must be between 0 and 10" }
            when (val st = s.stop) {
                is StopRule.Atr -> if (!(st.multiple > 0) || st.period !in 2..200) problems += "$where: ATR stop needs a positive multiple and a period of 2-200"
                is StopRule.Swing -> if (st.left !in 1..50 || st.right !in 1..50 || st.bufferAtr < 0) problems += "$where: invalid swing stop settings"
            }
        }
    }
}
