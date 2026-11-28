package dev.yveskalume.yvedge.server.data

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.MarketBar
import kotlinx.coroutines.delay
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Replaceable source of historical M1 data. Implementations fetch one UTC day at a time so
 * downloads can be cached, resumed and cancelled at day granularity.
 */
interface HistoricalDataProvider {
    val id: String
    val name: String
    fun supports(symbol: String): Boolean

    /** M1 bars whose open time falls on [day] (UTC). Empty when the market was closed. */
    suspend fun fetchDay(symbol: String, day: LocalDate): List<MarketBar>
}

class ProviderException(message: String, val retryable: Boolean) : Exception(message)

/**
 * Dukascopy public historical datafeed (datafeed.dukascopy.com). Free, no account. Usage is
 * subject to Dukascopy's terms; see doc/DATA_SOURCES.md. Requests are made one at a time with a
 * pause between them, and 429/5xx responses back off exponentially.
 *
 * File format (per UTC day and side): `{SYMBOL}/{YYYY}/{MM-1}/{DD}/{BID|ASK}_candles_min_1.bi5`,
 * LZMA-compressed, 24-byte big-endian records: seconds-from-midnight (int), open, close, low,
 * high (int, price x point divisor), volume (float).
 */
class DukascopyProvider(
    private val baseUrl: String = "https://datafeed.dukascopy.com/datafeed",
    private val pauseMillis: Long = 350,
    private val maxAttempts: Int = 8,
    private val maxBackoffMillis: Long = 60_000,
    private val http: HttpFetcher = JavaHttpFetcher(),
) : HistoricalDataProvider {
    override val id = "dukascopy"
    override val name = "Dukascopy historical datafeed"

    /** Price divisor per symbol (Dukascopy point value). */
    private val divisors = mapOf("EURUSD" to 100_000.0, "XAUUSD" to 1_000.0)

    override fun supports(symbol: String) = symbol in divisors

    override suspend fun fetchDay(symbol: String, day: LocalDate): List<MarketBar> {
        val divisor = divisors[symbol] ?: throw ProviderException("$symbol is not supported by Dukascopy in this version", retryable = false)
        val path = "%s/%04d/%02d/%02d".format(symbol, day.year, day.monthValue - 1, day.dayOfMonth)
        val dayStart = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val bid = decodeCandles(get("$baseUrl/$path/BID_candles_min_1.bi5"), dayStart, divisor)
        delay(pauseMillis)
        val ask = decodeCandles(get("$baseUrl/$path/ASK_candles_min_1.bi5"), dayStart, divisor).associateBy { it.time }
        delay(pauseMillis)
        return bid.filter { isTraded(it) }.map { b -> MarketBar(b, ask[b.time]?.takeIf { isTraded(it) }) }
    }

    /** Dukascopy fills closed-market minutes with flat zero-volume candles; those are not data. */
    private fun isTraded(c: Candle) = !(c.volume == 0.0 && c.open == c.high && c.high == c.low && c.low == c.close)

    private suspend fun get(url: String): ByteArray {
        var wait = 1_000L
        repeat(maxAttempts) { attempt ->
            val (status, body) = try {
                http.get(url)
            } catch (e: Exception) {
                if (attempt == maxAttempts - 1) throw ProviderException("Network error for $url: ${e.message}", retryable = true)
                delay(wait); wait = (wait * 2).coerceAtMost(maxBackoffMillis)
                return@repeat
            }
            when {
                status == 200 -> return body
                status == 404 -> return ByteArray(0)
                status == 429 || status >= 500 -> {
                    if (attempt == maxAttempts - 1) throw ProviderException("Dukascopy returned HTTP $status for $url after $maxAttempts attempts", retryable = true)
                    delay(wait); wait = (wait * 2).coerceAtMost(maxBackoffMillis)
                }
                else -> throw ProviderException("Dukascopy returned HTTP $status for $url", retryable = false)
            }
        }
        throw ProviderException("Failed to download $url", retryable = true)
    }

    companion object {
        fun decodeCandles(compressed: ByteArray, dayStart: Long, divisor: Double): List<Candle> {
            if (compressed.isEmpty()) return emptyList()
            val raw = LZMAInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
            if (raw.size % 24 != 0) throw ProviderException("Unexpected Dukascopy record size (${raw.size} bytes)", retryable = false)
            val out = ArrayList<Candle>(raw.size / 24)
            DataInputStream(ByteArrayInputStream(raw)).use { input ->
                try {
                    while (true) {
                        val sec = input.readInt()
                        val o = input.readInt() / divisor
                        val c = input.readInt() / divisor
                        val l = input.readInt() / divisor
                        val h = input.readInt() / divisor
                        val v = input.readFloat().toDouble()
                        out += Candle(dayStart + sec * 1000L, round(o, divisor), round(h, divisor), round(l, divisor), round(c, divisor), v)
                    }
                } catch (_: EOFException) {
                }
            }
            return out
        }

        private fun round(x: Double, divisor: Double) = Math.round(x * divisor) / divisor
    }
}

fun interface HttpFetcher {
    /** Returns HTTP status and body. */
    fun get(url: String): Pair<Int, ByteArray>
}

class JavaHttpFetcher : HttpFetcher {
    private val client = HttpClient.newBuilder()
        .proxy(ProxySelector.getDefault())
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    override fun get(url: String): Pair<Int, ByteArray> {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .header("User-Agent", "YvEdge/0.1 (local research tool)")
            .GET().build()
        val res = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
        return res.statusCode() to res.body()
    }
}
