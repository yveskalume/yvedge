package dev.yveskalume.yvedge.server.calendar

import dev.yveskalume.yvedge.core.calendar.EconomicEvent
import dev.yveskalume.yvedge.core.calendar.EventClassifier
import dev.yveskalume.yvedge.core.calendar.Impact
import dev.yveskalume.yvedge.core.calendar.NewsFilter
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.NotFoundException
import dev.yveskalume.yvedge.server.db.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap

/** A replaceable source of economic calendar data. Implementations return one complete period. */
interface EconomicCalendarProvider {
    val id: String
    val name: String
    val description: String
    val url: String
    fun fetch(): CalendarBatch
}

/**
 * The weekly calendar export Forex Factory publishes as JSON (this week's events only, times in
 * US Eastern time). Useful for the live scanner; it has no history, so it cannot back a backtest.
 */
class ForexFactoryWeeklyProvider(
    override val url: String = DEFAULT_URL,
    private val get: (String) -> String = ::httpGet,
) : EconomicCalendarProvider {
    override val id = "forexfactory-week"
    override val name = "Forex Factory weekly export"
    override val description = "This week's events from the public JSON export at nfs.faireconomy.media. No history: use CSV files for backtests. " +
        "Check the site's terms before use; YvEdge fetches it only when you ask or every 6 hours when auto-refresh is on."

    override fun fetch(): CalendarBatch = parse(get(url))

    fun parse(json: String): CalendarBatch {
        val items = AppJson.parseToJsonElement(json) as? JsonArray ?: throw IllegalArgumentException("Unexpected calendar format (expected a JSON array)")
        val events = items.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val currency = s("country")?.uppercase()?.takeIf { it in NewsFilter.CALENDAR_CURRENCIES } ?: return@mapNotNull null
            val title = s("title") ?: return@mapNotNull null
            val time = s("date")?.let { OffsetDateTime.parse(it) } ?: return@mapNotNull null
            val rawImpact = s("impact")?.lowercase() ?: "low"
            val holiday = rawImpact == "holiday"
            val impact = when (rawImpact) { "high" -> Impact.HIGH; "medium" -> Impact.MEDIUM; else -> Impact.LOW }
            EconomicEvent(
                time = if (holiday) time.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else time.toInstant().toEpochMilli(),
                currency = currency, title = title, impact = impact, category = EventClassifier.category(title), allDay = holiday,
                actual = s("actual"), forecast = s("forecast"), previous = s("previous"), source = id,
            )
        }
        require(events.isNotEmpty()) { "The calendar feed returned no events" }
        // The export covers one Sunday-to-Saturday week in New York time.
        val first = Instant.ofEpochMilli(events.minOf { it.time }).atZone(NY).toLocalDate()
        val start = first.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).atStartOfDay(NY)
        val from = start.toInstant().toEpochMilli()
        val to = maxOf(start.plusWeeks(1).toInstant().toEpochMilli(), events.maxOf { it.time } + 60_000L)
        return CalendarBatch(id, "Week of ${start.toLocalDate()}", from, to, events.map { it.currency }.distinct().sorted(), Impact.LOW, events)
    }

    companion object {
        const val DEFAULT_URL = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"
        private val NY = ZoneId.of("America/New_York")
        private val client by lazy { HttpClient.newBuilder().proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build() }

        fun httpGet(url: String): String {
            val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("User-Agent", "YvEdge/0.1 (local research tool)").GET().build()
            val res = client.send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) throw IllegalStateException("Calendar feed returned HTTP ${res.statusCode()}")
            return res.body()
        }
    }
}

@Serializable
data class CalendarProviderInfo(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val autoRefresh: Boolean,
    val lastFetch: Long? = null,
    val lastResult: String? = null,
    val lastError: String? = null,
)

@Serializable
private data class CalendarSettings(val autoRefresh: List<String> = emptyList())

/** CSV imports and provider fetches into the [CalendarStore]. */
class CalendarService(
    val store: CalendarStore,
    private val settings: KeyValueStore,
    private val providers: List<EconomicCalendarProvider>,
    scope: CoroutineScope?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class FetchState(val at: Long, val result: String?, val error: String?)
    private val lastFetch = ConcurrentHashMap<String, FetchState>()

    init {
        scope?.launch {
            delay(15_000)
            while (isActive) {
                for (p in providers.filter { it.id in config().autoRefresh }) {
                    val last = lastFetch[p.id]?.at ?: 0
                    if (clock() - last >= REFRESH_MS) runCatching { fetch(p.id) }
                }
                delay(60_000)
            }
        }
    }

    private fun config(): CalendarSettings = settings.get(KEY)?.let { AppJson.decodeFromJsonElement(CalendarSettings.serializer(), it) } ?: CalendarSettings()

    fun providers(): List<CalendarProviderInfo> {
        val auto = config().autoRefresh
        return providers.map { p ->
            val f = lastFetch[p.id]
            CalendarProviderInfo(p.id, p.name, p.description, p.url, p.id in auto, f?.at, f?.result, f?.error)
        }
    }

    fun setAutoRefresh(id: String, enabled: Boolean): List<CalendarProviderInfo> {
        provider(id)
        val current = config().autoRefresh
        val next = if (enabled) (current + id).distinct() else current - id
        settings.put(KEY, AppJson.encodeToJsonElement(CalendarSettings.serializer(), CalendarSettings(next)))
        return providers()
    }

    /** Fetches one provider now. Refuses to call the same feed twice within [MIN_INTERVAL_MS]. */
    fun fetch(id: String): CalendarImportResult {
        val p = provider(id)
        val now = clock()
        lastFetch[id]?.let { require(now - it.at >= MIN_INTERVAL_MS) { "${p.name} was fetched less than ${MIN_INTERVAL_MS / 60_000} minutes ago; try again later" } }
        return try {
            val r = store.save(p.fetch(), now, replaceSameWindow = true)
            lastFetch[id] = FetchState(now, "${r.inserted} events, ${r.coverage.label}", null)
            r
        } catch (e: Exception) {
            lastFetch[id] = FetchState(now, null, e.message ?: e.toString())
            throw IllegalStateException("${p.name}: ${e.message ?: e}", e)
        }
    }

    /**
     * Imports a calendar CSV. The covered period defaults to the first to the last event day (UTC)
     * and the covered currencies to those present; pass them explicitly when the file is a
     * complete export of a longer period or of currencies that had no events.
     */
    fun importCsv(text: String, zone: ZoneId, filename: String, from: LocalDate?, to: LocalDate?, currencies: List<String>?, minImpact: Impact?): CalendarImportResult {
        val parsed = CalendarCsv.parse(text, zone, source = "csv")
        if (parsed.events.isEmpty()) throw IllegalArgumentException("No events imported. ${parsed.errors.take(5).joinToString(" ")}".trim())
        val notes = parsed.notes.toMutableList()
        val day = 86_400_000L
        val start = from?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli() ?: (parsed.events.minOf { it.time } / day * day)
        val end = to?.plusDays(1)?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli() ?: (parsed.events.maxOf { it.time } / day * day + day)
        require(end > start) { "The covered period ends before it starts" }
        if (from == null || to == null) notes += "Covered period inferred from the first and last event day (UTC); set it explicitly if the file covers more."
        val covered = currencies?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }?.ifEmpty { null } ?: parsed.events.map { it.currency }.distinct().sorted()
        covered.forEach { require(it.matches(Regex("[A-Z]{3}"))) { "Invalid currency '$it'" } }
        val impact = minImpact ?: parsed.events.minOf { it.impact }
        if (impact > Impact.LOW) notes += "The file lists no event below ${impact.name.lowercase()} impact, so it only vouches for ${impact.name.lowercase()}-impact news."
        val outside = parsed.events.count { it.time < start || it.time >= end }
        if (outside > 0) notes += "$outside event(s) lie outside the covered period; they are stored and still block entries."
        val r = store.save(CalendarBatch("csv", filename, start, end, covered, impact, parsed.events))
        return r.copy(skipped = parsed.skipped, errors = parsed.errors, notes = notes)
    }

    private fun provider(id: String) = providers.firstOrNull { it.id == id } ?: throw NotFoundException("Unknown calendar provider $id")

    companion object {
        const val KEY = "calendar"
        const val MIN_INTERVAL_MS = 5 * 60_000L
        const val REFRESH_MS = 6 * 3_600_000L
    }
}
