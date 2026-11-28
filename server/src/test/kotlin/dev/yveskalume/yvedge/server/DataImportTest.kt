package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.server.data.CsvImporter
import dev.yveskalume.yvedge.server.data.DukascopyProvider
import dev.yveskalume.yvedge.server.data.HttpFetcher
import kotlinx.coroutines.runBlocking
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DataImportTest {

    /** Builds a synthetic Dukascopy .bi5 file: records (sec, open, close, low, high, volume). */
    private fun bi5(vararg records: IntArray, volumes: List<Float> = records.map { 1f }): ByteArray {
        val raw = ByteArrayOutputStream()
        DataOutputStream(raw).use { out ->
            records.forEachIndexed { i, r ->
                out.writeInt(r[0]); out.writeInt(r[1]); out.writeInt(r[2]); out.writeInt(r[3]); out.writeInt(r[4]); out.writeFloat(volumes[i])
            }
        }
        val bytes = raw.toByteArray()
        val compressed = ByteArrayOutputStream()
        LZMAOutputStream(compressed, LZMA2Options(), bytes.size.toLong()).use { it.write(bytes) }
        return compressed.toByteArray()
    }

    @Test
    fun `decodes Dukascopy candles with open-close-low-high ordering`() {
        val day = Instant.parse("2024-01-03T00:00:00Z").toEpochMilli()
        val file = bi5(intArrayOf(36000, 109362, 109350, 109348, 109367))
        val c = DukascopyProvider.decodeCandles(file, day, 100_000.0).single()
        assertEquals(day + 36_000_000, c.time)
        assertEquals(1.09362, c.open)
        assertEquals(1.09367, c.high)
        assertEquals(1.09348, c.low)
        assertEquals(1.0935, c.close)
    }

    @Test
    fun `provider merges ask, drops closed-market flat bars and retries on 429`() = runBlocking {
        var calls = 0
        val bid = bi5(intArrayOf(0, 110000, 110010, 109990, 110020), intArrayOf(60, 110010, 110010, 110010, 110010), volumes = listOf(5f, 0f))
        val ask = bi5(intArrayOf(0, 110002, 110012, 109992, 110022), intArrayOf(60, 110012, 110012, 110012, 110012), volumes = listOf(5f, 0f))
        val fetcher = HttpFetcher { url ->
            calls++
            when {
                calls == 1 -> 429 to ByteArray(0)
                url.endsWith("BID_candles_min_1.bi5") -> 200 to bid
                else -> 200 to ask
            }
        }
        val provider = DukascopyProvider(baseUrl = "http://test", pauseMillis = 0, http = fetcher)
        val bars = provider.fetchDay("EURUSD", LocalDate.of(2024, 1, 3))
        assertEquals(1, bars.size, "the flat zero-volume minute is dropped")
        assertEquals(1.10002, bars[0].ask!!.open)
        assertEquals(3, calls)
    }

    @Test
    fun `parses common CSV layouts`() {
        val iso = CsvImporter.parse("time,open,high,low,close,volume\n2024-01-03T10:00:00Z,1.1,1.2,1.0,1.15,10\n")
        assertEquals(1, iso.bars.size)
        assertEquals(Instant.parse("2024-01-03T10:00:00Z").toEpochMilli(), iso.bars[0].time)

        val mt4 = CsvImporter.parse("2024.01.03,10:00,1.1,1.2,1.0,1.15,10\n2024.01.03,10:01,1.15,1.2,1.1,1.12,4")
        assertEquals(2, mt4.bars.size)
        assertEquals(Instant.parse("2024-01-03T10:01:00Z").toEpochMilli(), mt4.bars[1].time)

        val duka = CsvImporter.parse("Gmt time,Open,High,Low,Close,Volume\n03.01.2024 10:00:00.000,1.1,1.2,1.0,1.15,10")
        assertEquals(Instant.parse("2024-01-03T10:00:00Z").toEpochMilli(), duka.bars[0].time)

        val withAsk = CsvImporter.parse("timestamp;bid_open;bid_high;bid_low;bid_close;ask_open;ask_high;ask_low;ask_close\n1704276000;1.1;1.2;1.0;1.15;1.1001;1.2001;1.0001;1.1501")
        assertNotNull(withAsk.bars[0].ask)
        assertEquals(1.1001, withAsk.bars[0].ask!!.open)

        val local = CsvImporter.parse("time,open,high,low,close\n2024-07-03 10:00,1,1,1,1", ZoneId.of("Europe/London"))
        assertEquals(Instant.parse("2024-07-03T09:00:00Z").toEpochMilli(), local.bars[0].time, "BST is UTC+1 in July")

        val bad = CsvImporter.parse("time,open,high,low,close\nnot-a-date,1,1,1,1\n2024-01-03T10:00:00Z,1,1,1,1")
        assertEquals(1, bad.skippedLines)
        assertTrue(bad.errors.single().startsWith("Line 2"))
    }

    @Test
    fun `rejects non-M1 data`() {
        val rows = (0 until 20).joinToString("\n") { "${1704276000 + it * 300},1,1,1,1" }
        val parsed = CsvImporter.parse(rows)
        assertNotNull(CsvImporter.checkResolution(parsed.bars))
        val m1 = CsvImporter.parse((0 until 20).joinToString("\n") { "${1704276000 + it * 60},1,1,1,1" })
        assertNull(CsvImporter.checkResolution(m1.bars))
    }
}
