package dev.yveskalume.yvedge.server.data

import dev.yveskalume.yvedge.core.market.DataValidator
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.deduplicate
import dev.yveskalume.yvedge.server.db.BarStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

@Serializable
enum class JobStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

@Serializable
data class ImportJob(
    val id: String,
    val kind: String,
    val symbol: String,
    val description: String,
    val status: JobStatus,
    val done: Int,
    val total: Int,
    val inserted: Int,
    val duplicates: Int,
    val skipped: Int,
    val messages: List<String>,
    val startedAt: Long,
    val finishedAt: Long? = null,
)

/**
 * Background import jobs with progress, cancellation and retry. Jobs live in memory; the data
 * they write is persisted immediately, so an interrupted download resumes from the days already
 * cached when retried.
 */
class ImportJobs(private val scope: CoroutineScope, private val bars: BarStore, private val providers: List<HistoricalDataProvider>) {
    private val jobs = ConcurrentHashMap<String, ImportJob>()
    private val handles = ConcurrentHashMap<String, Job>()
    private val restarts = ConcurrentHashMap<String, () -> ImportJob>()

    fun list(): List<ImportJob> = jobs.values.sortedByDescending { it.startedAt }
    fun get(id: String): ImportJob? = jobs[id]

    fun cancel(id: String): Boolean {
        val h = handles[id] ?: return false
        h.cancel()
        return true
    }

    fun retry(id: String): ImportJob? = restarts[id]?.invoke()

    fun importCsv(symbol: String, text: String, zone: ZoneId, fileName: String): ImportJob {
        val job = newJob("csv", symbol, "CSV import of $fileName", total = 3)
        launch(job.id) {
            val parsed = CsvImporter.parse(text, zone)
            update(job.id) { it.copy(done = 1, skipped = parsed.skippedLines, messages = it.messages + "Detected layout: ${parsed.detectedFormat}" + parsed.errors) }
            CsvImporter.checkResolution(parsed.bars)?.let { throw IllegalArgumentException(it) }
            if (parsed.bars.isEmpty()) throw IllegalArgumentException("No valid rows found")
            store(job.id, symbol, parsed.bars, "csv:$fileName")
            update(job.id) { it.copy(done = 3) }
        }
        restarts[job.id] = { importCsv(symbol, text, zone, fileName) }
        return job
    }

    fun download(providerId: String, symbol: String, from: LocalDate, to: LocalDate, refresh: Boolean = false): ImportJob {
        val provider = providers.firstOrNull { it.id == providerId } ?: throw IllegalArgumentException("Unknown provider $providerId")
        require(provider.supports(symbol)) { "${provider.name} does not support $symbol" }
        require(!to.isBefore(from)) { "End date is before start date" }
        val today = LocalDate.now(ZoneId.of("UTC"))
        val end = if (to.isBefore(today)) to else today.minusDays(1)
        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(end) }.toList()
        require(days.size <= 3660) { "Please download at most 10 years at a time" }
        val job = newJob(providerId, symbol, "${provider.name}: $symbol $from to $end", total = days.size)
        launch(job.id) {
            var cached = 0
            for ((i, day) in days.withIndex()) {
                coroutineContext.ensureActive()
                val key = day.toString()
                if (!refresh && bars.providerDayDone(provider.id, symbol, key)) {
                    cached++
                } else {
                    val dayBars = provider.fetchDay(symbol, day)
                    if (dayBars.isNotEmpty()) store(job.id, symbol, dayBars, provider.id, quiet = true)
                    bars.markProviderDay(provider.id, symbol, key, dayBars.size)
                }
                update(job.id) { it.copy(done = i + 1) }
            }
            if (cached > 0) update(job.id) { it.copy(messages = it.messages + "$cached day(s) were already cached and skipped") }
        }
        restarts[job.id] = { download(providerId, symbol, from, to, refresh) }
        return job
    }

    private fun store(id: String, symbol: String, input: List<MarketBar>, source: String, quiet: Boolean = false) {
        val (unique, dupInFile) = deduplicate(input)
        val report = DataValidator.validate(unique)
        val badTimes = report.issues.filter { it.severity == dev.yveskalume.yvedge.core.market.IssueSeverity.ERROR }.map { it.time }.toSet()
        val valid = unique.filter { it.time !in badTimes }
        val result = bars.insert(symbol, valid, source)
        update(id) { j ->
            val msgs = buildList {
                if (dupInFile > 0) add("$dupInFile duplicate row(s) in the input were ignored")
                if (badTimes.isNotEmpty()) add("${badTimes.size} bar(s) failed validation and were skipped: " + report.issues.take(5).joinToString("; ") { it.message })
                val missing = report.gaps.filter { !it.expectedClosure }
                if (!quiet && missing.isNotEmpty()) add("${missing.size} gap(s) of 5+ minutes outside the usual weekend closure")
            }
            j.copy(inserted = j.inserted + result.inserted, duplicates = j.duplicates + result.duplicates + dupInFile,
                skipped = j.skipped + badTimes.size, messages = j.messages + msgs)
        }
    }

    private fun newJob(kind: String, symbol: String, description: String, total: Int): ImportJob {
        val job = ImportJob(UUID.randomUUID().toString(), kind, symbol, description, JobStatus.RUNNING, 0, total, 0, 0, 0, emptyList(), System.currentTimeMillis())
        jobs[job.id] = job
        return job
    }

    private fun launch(id: String, block: suspend () -> Unit) {
        handles[id] = scope.launch {
            try {
                block()
                update(id) { it.copy(status = JobStatus.COMPLETED, finishedAt = System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                update(id) { it.copy(status = JobStatus.CANCELLED, finishedAt = System.currentTimeMillis(), messages = it.messages + "Cancelled; data downloaded so far is kept") }
            } catch (e: Exception) {
                update(id) { it.copy(status = JobStatus.FAILED, finishedAt = System.currentTimeMillis(), messages = it.messages + (e.message ?: e.toString())) }
            } finally {
                handles.remove(id)
            }
        }
    }

    private fun update(id: String, f: (ImportJob) -> ImportJob) {
        jobs.computeIfPresent(id) { _, j -> f(j) }
    }
}
