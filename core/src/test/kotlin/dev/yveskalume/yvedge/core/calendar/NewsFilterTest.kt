package dev.yveskalume.yvedge.core.calendar

import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.TradingSessions
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Hand-checkable calendar cases. All events here are SYNTHETIC test fixtures, not market data. */
class NewsFilterTest {
    private fun at(s: String) = Instant.parse(s).toEpochMilli()
    private fun ev(time: String, currency: String = "USD", title: String = "Synthetic NFP", impact: Impact = Impact.HIGH, allDay: Boolean = false) =
        EconomicEvent(at(time), currency, title, impact, EventClassifier.category(title), allDay)

    private fun cov(from: String, to: String, vararg currencies: String, minImpact: Impact = Impact.LOW) =
        CalendarCoverage("c-$from", "test", "synthetic", at(from), at(to), currencies.toList(), minImpact, 0, 0)

    private val week = cov("2024-01-07T00:00:00Z", "2024-01-14T00:00:00Z", "USD", "EUR")
    private val nfp = ev("2024-01-12T13:30:00Z")
    private val cal = CalendarData(listOf(nfp, ev("2024-01-10T09:00:00Z", "EUR", "Synthetic GDP", Impact.MEDIUM)), listOf(week))
    private val filter = NewsFilterConfig(enabled = true, minutesBefore = 30, minutesAfter = 15)

    @Test
    fun `blackout runs from minutes before to minutes after the event, end exclusive`() {
        val s = { time: String -> cal.check(at(time), filter, Instrument.EURUSD).status }
        assertEquals(NewsStatus.CLEAR, s("2024-01-12T12:59:00Z"))
        assertEquals(NewsStatus.BLOCKED, s("2024-01-12T13:00:00Z"))
        assertEquals(NewsStatus.BLOCKED, s("2024-01-12T13:30:00Z"))
        assertEquals(NewsStatus.BLOCKED, s("2024-01-12T13:44:59Z"))
        assertEquals(NewsStatus.CLEAR, s("2024-01-12T13:45:00Z"))
        val c = cal.check(at("2024-01-12T13:10:00Z"), filter, Instrument.EURUSD)
        assertEquals(nfp, c.event)
        assertTrue(c.reason.contains("USD Synthetic NFP at 2024-01-12 13:30 UTC"), c.reason)
    }

    @Test
    fun `impact, category and currency select which events matter`() {
        val gdpTime = at("2024-01-10T09:00:00Z")
        assertEquals(NewsStatus.CLEAR, cal.check(gdpTime, filter, Instrument.EURUSD).status, "medium impact ignored at HIGH")
        assertEquals(NewsStatus.BLOCKED, cal.check(gdpTime, filter.copy(minImpact = Impact.MEDIUM), Instrument.EURUSD).status)
        assertEquals(NewsStatus.CLEAR, cal.check(gdpTime, filter.copy(minImpact = Impact.MEDIUM, categories = listOf(EventCategory.NFP)), Instrument.EURUSD).status)
        // XAU/USD only cares about USD: the EUR release does not block it.
        assertEquals(NewsStatus.CLEAR, cal.check(gdpTime, filter.copy(minImpact = Impact.MEDIUM), Instrument.XAUUSD).status)
        assertEquals(listOf("USD"), NewsFilter.currencies(filter, Instrument.XAUUSD))
        assertEquals(listOf("EUR", "USD"), NewsFilter.currencies(filter, Instrument.EURUSD))
        assertEquals(NewsStatus.BLOCKED, cal.check(gdpTime, filter.copy(minImpact = Impact.MEDIUM, currencies = listOf("EUR")), Instrument.XAUUSD).status)
    }

    @Test
    fun `all-day events never block`() {
        val c = CalendarData(listOf(ev("2024-01-09T00:00:00Z", title = "Bank Holiday", impact = Impact.HIGH, allDay = true)), listOf(week))
        assertEquals(NewsStatus.CLEAR, c.check(at("2024-01-09T00:10:00Z"), filter, Instrument.EURUSD).status)
    }

    @Test
    fun `without coverage the filter is not evaluated rather than clear`() {
        val outside = at("2024-01-20T10:00:00Z")
        val c = cal.check(outside, filter, Instrument.EURUSD)
        assertEquals(NewsStatus.NOT_EVALUATED, c.status)
        assertTrue(c.reason.contains("EUR, USD"), c.reason)
        // Window straddling the end of the coverage is not covered either.
        assertEquals(NewsStatus.NOT_EVALUATED, cal.check(at("2024-01-13T23:50:00Z"), filter, Instrument.EURUSD).status)
        // Only USD covered: EUR/USD cannot be evaluated, XAU/USD can.
        val usdOnly = CalendarData(emptyList(), listOf(cov("2024-01-07T00:00:00Z", "2024-01-14T00:00:00Z", "USD")))
        assertEquals(NewsStatus.NOT_EVALUATED, usdOnly.check(at("2024-01-10T10:00:00Z"), filter, Instrument.EURUSD).status)
        assertEquals(NewsStatus.CLEAR, usdOnly.check(at("2024-01-10T10:00:00Z"), filter, Instrument.XAUUSD).status)
        // A calendar listing only high-impact events cannot vouch for medium ones.
        val highOnly = CalendarData(emptyList(), listOf(cov("2024-01-07T00:00:00Z", "2024-01-14T00:00:00Z", "USD", minImpact = Impact.HIGH)))
        assertEquals(NewsStatus.CLEAR, highOnly.check(at("2024-01-10T10:00:00Z"), filter, Instrument.XAUUSD).status)
        assertEquals(NewsStatus.NOT_EVALUATED, highOnly.check(at("2024-01-10T10:00:00Z"), filter.copy(minImpact = Impact.MEDIUM), Instrument.XAUUSD).status)
    }

    @Test
    fun `a known event blocks even where another currency is not covered`() {
        val usdOnly = CalendarData(listOf(nfp), listOf(cov("2024-01-07T00:00:00Z", "2024-01-14T00:00:00Z", "USD")))
        assertEquals(NewsStatus.BLOCKED, usdOnly.check(at("2024-01-12T13:30:00Z"), filter, Instrument.EURUSD).status)
    }

    @Test
    fun `adjacent coverage periods join and the policy decides what NOT_EVALUATED means`() {
        val two = CalendarData(emptyList(), listOf(cov("2024-01-07T00:00:00Z", "2024-01-14T00:00:00Z", "USD"), cov("2024-01-14T00:00:00Z", "2024-01-21T00:00:00Z", "USD")))
        assertEquals(NewsStatus.CLEAR, two.check(at("2024-01-14T00:00:00Z"), filter, Instrument.XAUUSD).status)
        assertEquals(100.0, two.coveredPercent(listOf("USD"), at("2024-01-08T00:00:00Z"), at("2024-01-20T00:00:00Z"), Impact.HIGH), 1e-9)
        assertEquals(50.0, two.coveredPercent(listOf("USD"), at("2024-01-17T00:00:00Z"), at("2024-01-25T00:00:00Z"), Impact.HIGH), 1e-9)
        assertEquals(0.0, two.coveredPercent(listOf("USD", "EUR"), at("2024-01-08T00:00:00Z"), at("2024-01-20T00:00:00Z"), Impact.HIGH), 1e-9)
        val missing = CalendarData.EMPTY.check(at("2024-01-10T00:00:00Z"), filter, Instrument.XAUUSD)
        assertEquals(false, missing.blocksEntry(filter))
        assertEquals(true, missing.blocksEntry(filter.copy(whenUnavailable = UnavailablePolicy.SKIP_ENTRY)))
        assertEquals(NewsStatus.DISABLED, cal.check(at("2024-01-12T13:30:00Z"), filter.copy(enabled = false), Instrument.EURUSD).status)
    }

    @Test
    fun `events are classified from their titles`() {
        val cases = mapOf(
            "Non-Farm Employment Change" to EventCategory.NFP, "Nonfarm Payrolls" to EventCategory.NFP,
            "Core CPI m/m" to EventCategory.CPI, "CPI Flash Estimate y/y" to EventCategory.CPI, "German Prelim CPI m/m" to EventCategory.CPI,
            "PPI m/m" to EventCategory.PPI, "Core PPI m/m" to EventCategory.PPI,
            "FOMC Statement" to EventCategory.FOMC, "Federal Funds Rate" to EventCategory.FOMC, "FOMC Meeting Minutes" to EventCategory.FOMC,
            "Main Refinancing Rate" to EventCategory.RATE_DECISION, "Official Bank Rate" to EventCategory.RATE_DECISION, "BOJ Policy Rate" to EventCategory.RATE_DECISION,
            "Advance GDP q/q" to EventCategory.GDP, "Retail Sales m/m" to EventCategory.OTHER, "Unemployment Claims" to EventCategory.OTHER,
        )
        for ((title, expected) in cases) assertEquals(expected, EventClassifier.category(title), title)
    }

    @Test
    fun `duplicate events from overlapping imports are listed once`() {
        val c = CalendarData(listOf(nfp.copy(importId = "a"), nfp.copy(importId = "b", title = "SYNTHETIC NFP")), listOf(week))
        assertEquals(1, c.events.size)
        assertEquals(1, c.between(at("2024-01-12T00:00:00Z"), at("2024-01-13T00:00:00Z")).size)
        assertEquals(0, c.between(at("2024-01-12T13:30:00Z") + 1, at("2024-01-13T00:00:00Z")).size)
    }

    @Test
    fun `sessions follow daylight saving time in their own zone`() {
        // Winter: London 08:00-17:00 UTC; summer (BST): 07:00-16:00 UTC. New York 13:00/12:00 UTC opens.
        val winter = TradingSessions.timeline(at("2024-01-10T00:00:00Z"), at("2024-01-11T00:00:00Z"))
        val london = winter.first { it.name == "London" && it.from >= at("2024-01-10T00:00:00Z") }
        assertEquals(at("2024-01-10T08:00:00Z"), london.from)
        assertEquals(at("2024-01-10T17:00:00Z"), london.to)
        val overlap = winter.first { it.name == "London/New York overlap" }
        assertEquals(at("2024-01-10T13:00:00Z"), overlap.from)
        assertEquals(at("2024-01-10T17:00:00Z"), overlap.to)
        val summer = TradingSessions.timeline(at("2024-07-10T00:00:00Z"), at("2024-07-11T00:00:00Z"))
        assertEquals(at("2024-07-10T07:00:00Z"), summer.first { it.name == "London" }.from)
        assertEquals(at("2024-07-10T12:00:00Z"), summer.first { it.name == "New York" }.from)
        // Weekends have no sessions (Saturday 2024-01-13).
        assertTrue(TradingSessions.timeline(at("2024-01-13T00:00:00Z"), at("2024-01-14T00:00:00Z")).none { it.name == "London" })
    }
}
