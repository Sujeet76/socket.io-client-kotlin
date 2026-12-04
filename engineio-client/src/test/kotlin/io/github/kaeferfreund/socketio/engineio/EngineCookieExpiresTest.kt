package io.github.kaeferfreund.socketio.engineio

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.random.Random

/**
 * `Expires` parsing moved from `java.time` (Android API 26) to [CookieExpires]. These pin the
 * result against the `java.time` parser it replaced, for the formats servers send and its edges.
 */
class EngineCookieExpiresTest {
    /** The parser before the change. */
    private fun javaTimeExpires(text: String): Long? {
        val formats =
            listOf(
                DateTimeFormatter.RFC_1123_DATE_TIME,
                DateTimeFormatter.ofPattern("EEE, dd-MMM-yyyy HH:mm:ss zzz", Locale.US),
                DateTimeFormatter.ofPattern("EEE, dd-MMM-yy HH:mm:ss zzz", Locale.US),
                DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US),
            )
        for (format in formats) {
            try {
                return ZonedDateTime.parse(text, format).toInstant().toEpochMilli()
            } catch (e: DateTimeParseException) {
                // next
            }
        }
        return null
    }

    private fun expires(text: String): Long? = EngineCookie.parse("a=b; Expires=$text", 0L)!!.expiresAtMillis

    @Test
    fun matchesJavaTimeForTheFormatsServersSend() {
        val mismatches = SAMPLES.filter { javaTimeExpires(it) != expires(it) }.map { "$it: java.time=${javaTimeExpires(it)} now=${expires(it)}" }
        assertEquals(emptyList<String>(), mismatches)
    }

    /** Random dates in both formats, most with the right weekday, across zones and daylight-saving changes. */
    @Test
    fun matchesJavaTimeForRandomDates() {
        val random = Random(1123)
        val days = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val offsets = listOf("GMT", "+0000", "+0530", "-0800", "+1800", "+02")
        val fixedZones = listOf("GMT", "UTC", "Z", "+05:30", "GMT-08:00")
        // Before about 1900 java.time gives a region its local mean time, TimeZone its standard offset.
        val regionZones =
            listOf(
                "Europe/Berlin", "America/New_York", "Australia/Sydney", "Asia/Kolkata", "America/Sao_Paulo", "MET", "PRC",
                "PST", "EDT", "AKST", "AST", "NDT", "WET", "CET", "EEST", "SAST", "KST", "JST", "NZDT", "ACDT", "CT",
            )
        val mismatches = mutableListOf<String>()
        repeat(40_000) {
            val year = if (random.nextInt(4) == 0) random.nextInt(0, 10_000) else random.nextInt(1960, 2100)
            val month = random.nextInt(12)
            val day = random.nextInt(1, 32)
            val hour = if (random.nextInt(20) == 0) 24 else random.nextInt(24)
            val minute = if (hour == 24 && random.nextBoolean()) 0 else random.nextInt(60)
            val second = if (hour == 24 && random.nextBoolean()) 0 else random.nextInt(60)
            // The weekday of the date as java.time resolves it, so most samples are valid.
            val resolved =
                runCatching { LocalDate.of(year, month + 1, 1).let { it.withDayOfMonth(minOf(day, it.lengthOfMonth())) } }.getOrNull()
            val weekday = if (resolved != null && random.nextInt(8) != 0) days[resolved.dayOfWeek.value % 7] else days[random.nextInt(7)]
            val time = "%02d:%02d:%02d".format(Locale.ROOT, hour, minute, second)
            val text =
                if (random.nextBoolean()) {
                    "$weekday, $day ${months[month]} $year $time ${offsets[random.nextInt(offsets.size)]}"
                } else {
                    val yearText = if (random.nextBoolean() && year in 2000..2099) "%02d".format(Locale.ROOT, year % 100) else "%04d".format(Locale.ROOT, year)
                    val zones = if (year in 1970..2099) fixedZones + regionZones else fixedZones
                    "$weekday, %02d-${months[month]}-$yearText $time ${zones[random.nextInt(zones.size)]}".format(Locale.ROOT, day)
                }
            if (javaTimeExpires(text) != expires(text)) mismatches += "$text: java.time=${javaTimeExpires(text)} now=${expires(text)}"
        }
        assertEquals(emptyList<String>(), mismatches.take(20))
    }

    /**
     * A full weekday name, as RFC 850 writes it: `java.time`'s `EEE` read only short names, so such
     * a cookie never expired. [CookieExpires] reads both, like `new Date()` in the JavaScript
     * client this library follows.
     */
    @Test
    fun readsFullWeekdayNamesLikeJavaScript() {
        assertEquals(1_623_233_894_000L, expires("Wednesday, 09-Jun-2021 10:18:14 GMT"))
        // 2094-11-06: a two-digit year still means 2000 to 2099, as `java.time` read it, and the
        // weekday must match the date (the 1994 date's "Sunday" does not).
        assertEquals(3_939_871_777_000L, expires("Saturday, 06-Nov-94 08:49:37 GMT"))
        assertEquals(null, expires("Sunday, 06-Nov-94 08:49:37 GMT"))
    }

    /** Only ASCII digits: on Android `\d` matches any Unicode digit, which `toInt()` cannot read. */
    @Test
    fun nonAsciiDigitsGiveNoExpiry() {
        assertEquals(null, expires("Wed, \uD835\uDFCE\uD835\uDFD7 Jun 2021 10:18:14 GMT"))
        assertEquals(null, expires("Wed, \u0660\u0669 Jun 2021 10:18:14 GMT"))
        assertEquals(null, expires("Wed, 09-Jun-2021 10:18:14 GMT+\u0660\u0662:00"))
    }

    @Test
    fun maxAgeIsRelativeToTheClock() {
        assertEquals(1_000_000L + 10_000L, EngineCookie.parse("a=b; Max-Age=10", 1_000_000L)!!.expiresAtMillis)
        // Outside the range of java.time.Instant: never expires, as before.
        assertEquals(null, EngineCookie.parse("a=b; Max-Age=9223372036854775807", 0L)!!.expiresAtMillis)
        assertEquals(null, EngineCookie.parse("a=b; Max-Age=-99999999999999999", 0L)!!.expiresAtMillis)
        // Inside it but past epoch milliseconds: clamped, so a huge negative Max-Age still expires.
        assertEquals(Long.MIN_VALUE, EngineCookie.parse("a=b; Max-Age=-10000000000000000", 0L)!!.expiresAtMillis)
        assertEquals(Long.MAX_VALUE, EngineCookie.parse("a=b; Max-Age=10000000000000000", 0L)!!.expiresAtMillis)
    }

    @Test
    fun aHugeNegativeMaxAgeDeletesTheCookie() {
        val jar = EngineCookieJar()
        jar.parseCookies(listOf("a=1"))
        jar.parseCookies(listOf("a=1; Max-Age=-10000000000000000"))
        assertEquals(null, jar.cookieHeader())
    }

    private companion object {
        /** Valid dates first, then ones neither parser reads. */
        val SAMPLES =
            listOf(
                "Tue, 01 Jul 2025 10:01:11 GMT",
                "Thu, 01 Jan 1970 00:00:00 GMT",
                "Fri, 31 Dec 2027 23:59:59 GMT",
                "Wed, 9 Jun 2021 10:18:14 GMT",
                "9 Jun 2021 10:18:14 GMT",
                "Wed, 09 Jun 2021 10:18 GMT",
                "Wed, 09 Jun 2021 10:18:14 +0200",
                "Wed, 09 Jun 2021 10:18:14 -0530",
                "Wed, 09-Jun-2021 10:18:14 GMT",
                "Wed, 09-Jun-21 10:18:14 GMT",
                "Sun, 06-Nov-94 08:49:37 GMT",
                "wed, 09 jun 2021 10:18:14 gmt",
                "Wed, 09-Jun-2021 10:18:14 PST",
                "Wed, 09-Jun-2021 10:18:14 UTC",
                "Wed, 09 Jun 12021 10:18:14 GMT",
                "Wed, 09 Jun 2021 9:5:3 GMT",
                "9 Jun 21 10:18:14 GMT",
                // java.time's lenient RFC 1123 digit counts and smart resolution.
                "Wed, 009 Jun 2021 10:18:14 GMT",
                "Wed, 9 Jun 202 10:18:14 GMT",
                "Wed, 9 Jun 2021 1:2:3 GMT",
                "Wed, 9 Jun 2021 010:18:14 GMT",
                "Wed, 9 Jun 2021 10:18:1 GMT",
                "WED, 9 JUN 2021 10:18:14 GMT",
                "Wed, 9 Jun 2021 10:18:14 +02",
                "Wed, 9 Jun 2021 10:18:14 +1800",
                "Wed, 09 Jun 2021 10:18:14 -1800",
                "Wed, 9 Jun 2021 24:00:00 GMT",
                "Wed, 09-Jun-2021 24:00:00 GMT",
                "Thu, 10-Jun-2021 24:00:00 GMT",
                "Wed, 09-Jun-21 24:00:00 GMT",
                "Wed, 31 Jun 2021 10:18:14 GMT",
                "Wed, 31-Jun-2021 10:18:14 GMT",
                "Sun, 31 Feb 2021 10:18:14 GMT",
                "Sun, 28-Feb-2021 10:18:14 GMT",
                "Sat, 1 Jan 0 00:00:00 GMT",
                "Sat, 30 Mar 2024 24:00:00 +0100",
                "Sat, 30-Mar-2024 24:00:00 Europe/Berlin",
                "Sun, 31-Mar-2024 02:30:00 Europe/Berlin",
                "Sun, 27-Oct-2024 02:30:00 Europe/Berlin",
                // RFC 850 zones.
                "Wed, 09-Jun-2021 10:18:14 Z",
                "Wed, 09-Jun-2021 10:18:14 GMT0",
                "Wed, 09-Jun-2021 10:18:14 GMT+02:00",
                "Wed, 09-Jun-2021 10:18:14 GMT+02:00:30",
                "Wed, 09-Jun-2021 10:18:14 UTC+02:00",
                "Wed, 09-Jun-2021 10:18:14 UT+02:00",
                "Wed, 09-Jun-2021 10:18:14 +02:00",
                "Wed, 09-Jun-2021 10:18:14 -05:00",
                "Wed, 09-Jun-2021 10:18:14 +02:00:30",
                "Wed, 09-Jun-2021 10:18:14 GMT+18:00",
                "Wed, 09-Jun-2021 10:18:14 Europe/Berlin",
                "Wed, 09-Jun-2021 10:18:14 America/New_York",
                "Wed, 09-Jun-2021 10:18:14 Asia/Kolkata",
                "Wed, 09-Jun-2021 10:18:14 US/Pacific",
                "Wed, 09-Jun-2021 10:18:14 EST5EDT",
                "Wed, 09-Jun-2021 10:18:14 SystemV/EST5",
                "Sat, 09-Jan-2021 10:18:14 Australia/Sydney",
                "Wed, 09-Jun-2021 10:18:14 PDT",
                "Sat, 09-Jan-2021 10:18:14 PST",
                "Wed, 09-Jun-2021 10:18:14 EST",
                "Sat, 09-Jan-2021 10:18:14 EDT",
                "Wed, 09-Jun-2021 10:18:14 MST",
                "Wed, 09-Jun-2021 10:18:14 CST",
                "Wed, 09-Jun-2021 10:18:14 AKDT",
                "Wed, 09-Jun-2021 10:18:14 HST",
                "Wed, 09-Jun-2021 10:18:14 WET",
                "Wed, 09-Jun-2021 10:18:14 CET",
                "Sat, 09-Jan-2021 10:18:14 CEST",
                "Wed, 09-Jun-2021 10:18:14 EEST",
                "Wed, 09-Jun-2021 10:18:14 MSK",
                "Wed, 09-Jun-2021 10:18:14 JST",
                "Wed, 09-Jun-2021 10:18:14 AEST",
                "Sat, 09-Jan-2021 10:18:14 AEDT",
                "Wed, 09-Jun-2021 10:18:14 KST",
                "Wed, 09-Jun-2021 10:18:14 SGT",
                "Wed, 09-Jun-2021 10:18:14 HKT",
                "Wed, 09-Jun-2021 10:18:14 NZST",
                "Sat, 09-Jan-2021 10:18:14 NZDT",
                "Wed, 09-Jun-2021 10:18:14 SAST",
                "Wed, 09-Jun-2021 10:18:14 AWST",
                "Sat, 09-Jan-2021 10:18:14 ACDT",
                "Wed, 09-Jun-2021 10:18:14 WIB",
                "Wed, 09-Jun-2021 10:18:14 PKT",
                "Wed, 09-Jun-2021 10:18:14 AST",
                "Wed, 09-Jun-2021 10:18:14 ADT",
                "Wed, 09-Jun-2021 10:18:14 NST",
                "Wed, 09-Jun-2021 10:18:14 NDT",
                "Wed, 09-Jun-2021 10:18:14 PT",
                "Wed, 09-Jun-2021 10:18:14 ET",
                "Wed, 09-Jun-2021 10:18:14 CT",
                "Mon, 09-Jun-1975 10:18:14 AKDT",
                "Mon, 09-Jun-1980 10:18:14 WEST",
                "Thu, 09-Jun-1977 10:18:14 EEST",
                "Wed, 09-Jun-2021 10:18:14 MET",
                "Wed, 09-Jun-2021 10:18:14 UCT",
                "Wed, 09-Jun-2021 10:18:14 PRC",
                "Wed, 09-Jun-2021 10:18:14 ROK",
                // Invalid: both give no expiry, so the cookie never expires.
                "Wed, 09-Jun-12021 10:18:14 GMT",
                "Wed, 09 Jun 2021 10:18:14 PST",
                "Wed, 09 Jun 2021 10:18:14 UTC",
                "Wed, 09 Jun 2021 10:18:14 GMT+02:00",
                "Wed, 09 June 2021 10:18:14 GMT",
                "Wed, 9-Jun-2021 10:18:14 GMT",
                "wed, 09-jun-2021 10:18:14 GMT",
                "Wed, 09 Jun 2021 10:18:14 GMT x",
                "Wed, 09 Jun 2021 10:18:14 +1900",
                "Wed, 09 Jun 2021 10:18:14 +02:00",
                "Wed, 09 Jun 2021 10:18:14 +020",
                "Wed, 09 Jun 2021 10:18:14 +1860",
                "Wed, 09 Jun 2021 10:18:14 Z",
                "Wed,  9 Jun 2021 10:18:14 GMT",
                "Wed,9 Jun 2021 10:18:14 GMT",
                "Wednesday, 9 Jun 2021 10:18:14 GMT",
                "Wed, 9 Jun 0 10:18:14 GMT",
                "Wed, 0 Jun 2021 10:18:14 GMT",
                "Wed, 31 Feb 2021 10:18:14 GMT",
                "Fri, 29-Feb-2021 10:18:14 GMT",
                "Thu, 30 Jun 2021 24:00:00 GMT",
                "Wed, 9 Jun 2021 24:00:01 GMT",
                "Wed, 9 Jun 2021 10:60:00 GMT",
                "Wed, 09-Jun-2021 10:18:14 +0200",
                "Wed, 09-Jun-2021 10:18:14 +02",
                "Wed, 09-Jun-2021 10:18:14 GMT+2",
                "Wed, 09-Jun-2021 10:18:14 GMT+0200",
                "Wed, 09-Jun-2021 10:18:14 GMT+19",
                "Wed, 09-Jun-2021 10:18:14 UTC0",
                "Wed, 09-Jun-2021 10:18:14 gmt",
                "Wed, 09-Jun-2021 10:18:14 z",
                "Wed, 09-Jun-2021 10:18:14 europe/berlin",
                "Wed, 09-Jun-2021 10:18:14 Etc/GMT+2",
                "Wed, 09-Jun-2021 10:18:14 Pacific Standard Time",
                "Wed, 09-Jun-2021 10:18:14 XYZ",
                "Wed, 09-Jun-2021 1:18:14 GMT",
                "Thu, 09 Jun 2021 10:18:14 GMT",
                "Wed, 09 Jun 2021 10:18:60 GMT",
                "",
                "soon",
                "Wed, 32 Jun 2021 10:18:14 GMT",
                "Wed, 09 Jun 2021 25:18:14 GMT",
                "Wed, 09 Jun 2021 10:18:14",
                "Wed Jun 9 10:18:14 2021",
                "2021-06-09T10:18:14Z",
            )
    }
}
