package io.github.kaeferfreund.socketio.engineio

import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.SimpleTimeZone
import java.util.TimeZone

/**
 * Reads a cookie's `Expires` date as the `java.time` parser it replaced did (`java.time` needs
 * Android API 26), with one addition: RFC 850 dates may name the weekday in full, as RFC 850
 * writes it and as `new Date()` in JavaScript reads it.
 *
 * - RFC 1123, case-insensitive and lenient about digit counts, as `RFC_1123_DATE_TIME`:
 *   `[Wed, ]9 Jun 2021 10:18[:14] GMT`, any year from 0, and `GMT`, `+HH` or `+HHMM`.
 * - RFC 850, case-sensitive: `Wed, 09-Jun-2021 10:18:14 GMT` or `Wednesday, 09-Jun-21 …`, a
 *   two-digit day, a four-digit year or a two-digit one (2000 to 2099), and a zone: `GMT`, `UTC`,
 *   `UT`, `Z`, an offset (`+02:00`, `GMT+02:00`), a region id (`Europe/Berlin`), or one of the
 *   abbreviations in [ABBREVIATIONS].
 *
 * Resolved as `java.time`'s smart resolver did: day 29 to 31 past the end of the month means its
 * last day, and `24:00:00` means midnight of the next day. A weekday must match the date.
 * Anything else gives `null`, a cookie that never expires, as `new Date(invalid)` never compares
 * as expired in JavaScript. Where this is narrower than `java.time` (signed years, years past
 * 292 million, ambiguous abbreviations such as `IST` or `BST` that `java.time` resolved from the
 * JDK's own zone names), the result is that same `null`. Before about 1900 a region's offset is
 * its standard one where `java.time` used local mean time.
 */
internal object CookieExpires {
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private val SHORT_DAYS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val FULL_DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")

    private val RFC_1123 =
        Regex(
            "(?:(${SHORT_DAYS.joinToString("|")}), )?([0-9]{1,9}) (${MONTHS.joinToString("|")}) ([0-9]{1,9}) " +
                "([0-9]{1,9}):([0-9]{1,9})(?::([0-9]{1,9}))? (GMT|[+-][0-9]{2}(?:[0-9]{2})?)",
            RegexOption.IGNORE_CASE,
        )
    private val RFC_850 =
        Regex(
            "(${(SHORT_DAYS + FULL_DAYS).joinToString("|")}), ([0-9]{2})-(${MONTHS.joinToString("|")})-([0-9]{4}|[0-9]{2}) " +
                "([0-9]{2}):([0-9]{2}):([0-9]{2}) (\\S+)",
        )
    private val OFFSET = Regex("(?:GMT|UTC|UT)?([+-])([0-9]{2}):([0-9]{2})(?::([0-9]{2}))?")

    /**
     * Platform zone ids `java.time` did not read as the same zone: `Etc/GMT±n`, and the legacy
     * three-letter ids it rejected or resolved elsewhere (`IST` was not Asia/Kolkata to it).
     */
    private val NOT_REGION_IDS = Regex("Etc/GMT[+-]?[0-9]+")
    private val LEGACY_IDS =
        setOf(
            "ACT", "AGT", "ART", "BET", "BST", "CNT", "CTT", "ECT", "IET", "IST", "MIT",
            "NET", "PLT", "PNT", "PRT", "SST", "VST",
        )
    private val availableIds: Set<String> by lazy { TimeZone.getAvailableIDs().toHashSet() }

    /**
     * Abbreviations, each as the region `java.time` read it: the ones JavaScript's `Date` knows,
     * and the common ones elsewhere. Left out: names that mean several zones (`IST`, `BST`, `ACST`,
     * `MT`), which `java.time` resolved by the JDK's own zone names.
     */
    private val ABBREVIATIONS =
        mapOf(
            "PST" to "America/Los_Angeles", "PDT" to "America/Los_Angeles",
            "MST" to "America/Denver", "MDT" to "America/Denver",
            "CST" to "America/Chicago", "CDT" to "America/Chicago",
            "EST" to "America/New_York", "EDT" to "America/New_York",
            "AKST" to "America/Juneau", "AKDT" to "America/Juneau",
            "HST" to "Pacific/Honolulu",
            "AST" to "America/Halifax", "ADT" to "America/Halifax",
            "NST" to "America/St_Johns", "NDT" to "America/St_Johns",
            "PT" to "America/Los_Angeles", "ET" to "America/New_York", "CT" to "America/Chicago",
            "WET" to "Atlantic/Canary", "WEST" to "Atlantic/Canary",
            "CET" to "Europe/Paris", "CEST" to "Europe/Paris",
            "EET" to "Europe/Bucharest", "EEST" to "Europe/Bucharest",
            "SAST" to "Africa/Johannesburg",
            "MSK" to "Europe/Moscow",
            "PKT" to "Asia/Karachi",
            "WIB" to "Asia/Jakarta",
            "SGT" to "Asia/Singapore",
            "HKT" to "Asia/Hong_Kong",
            "KST" to "Asia/Seoul",
            "JST" to "Asia/Tokyo",
            "AWST" to "Australia/Perth",
            "ACDT" to "Australia/Adelaide",
            "AEST" to "Australia/Sydney", "AEDT" to "Australia/Sydney",
            "NZST" to "Pacific/Auckland", "NZDT" to "Pacific/Auckland",
        )

    private val UTC: TimeZone = SimpleTimeZone(0, "UTC")
    private const val MAX_OFFSET_HOURS = 18
    private const val TWO_DIGIT_YEAR_BASE = 2000
    private const val TWO_DIGITS = 2
    private const val SMART_DAYS_FROM = 29
    private const val MIDNIGHT_HOUR = 24
    private const val DAY_MILLIS = 86_400_000L

    fun parse(text: String): Long? = parseRfc1123(text) ?: parseRfc850(text)

    private fun parseRfc1123(text: String): Long? {
        // Groups: weekday, day, month, year, hour, minute, second, zone.
        val g = (RFC_1123.matchEntire(text) ?: return null).groupValues
        val zone = offsetZone(g[8]) ?: return null
        return epochMillis(
            zone = zone,
            year = g[4].toInt(),
            month = MONTHS.indexOfFirst { it.equals(g[3], ignoreCase = true) },
            day = g[2].toInt(),
            time = Triple(g[5].toInt(), g[6].toInt(), g[7].ifEmpty { "0" }.toInt()),
            weekday = if (g[1].isEmpty()) null else SHORT_DAYS.indexOfFirst { it.equals(g[1], ignoreCase = true) },
        )
    }

    private fun parseRfc850(text: String): Long? {
        // Groups: weekday, day, month, year, hour, minute, second, zone.
        val g = (RFC_850.matchEntire(text) ?: return null).groupValues
        val zone = namedZone(g[8]) ?: return null
        val year = if (g[4].length == TWO_DIGITS) TWO_DIGIT_YEAR_BASE + g[4].toInt() else g[4].toInt()
        // `yyyy` is the year of the era there, which starts at 1.
        if (year == 0) return null
        return epochMillis(
            zone = zone,
            year = year,
            month = MONTHS.indexOf(g[3]),
            day = g[2].toInt(),
            time = Triple(g[5].toInt(), g[6].toInt(), g[7].toInt()),
            weekday = SHORT_DAYS.indexOf(g[1]).takeIf { it >= 0 } ?: FULL_DAYS.indexOf(g[1]),
        )
    }

    /** RFC 1123's `GMT`, `+HH` or `+HHMM`, hours up to 18. */
    private fun offsetZone(text: String): TimeZone? {
        if (text.equals("GMT", ignoreCase = true)) return UTC
        val minutes = if (text.length > 3) text.substring(3, 5).toInt() else 0
        return fixedOffset(text[0], text.substring(1, 3).toInt(), minutes, 0)
    }

    private fun namedZone(name: String): TimeZone? {
        if (name == "GMT" || name == "UTC" || name == "UT" || name == "Z") return UTC
        OFFSET.matchEntire(name)?.let { m ->
            val (sign, hours, minutes) = m.destructured
            return fixedOffset(sign[0], hours.toInt(), minutes.toInt(), m.groupValues[4].ifEmpty { "0" }.toInt())
        }
        val id = ABBREVIATIONS[name] ?: name.takeUnless { it in LEGACY_IDS || NOT_REGION_IDS.matches(it) } ?: return null
        return if (id in availableIds) TimeZone.getTimeZone(id) else null
    }

    private fun fixedOffset(
        sign: Char,
        hours: Int,
        minutes: Int,
        seconds: Int,
    ): TimeZone? {
        if (hours > MAX_OFFSET_HOURS || minutes > 59 || seconds > 59) return null
        val total = ((hours * 60 + minutes) * 60 + seconds) * 1000
        if (hours == MAX_OFFSET_HOURS && total > MAX_OFFSET_HOURS * 3_600_000) return null
        return SimpleTimeZone(if (sign == '-') -total else total, "offset")
    }

    /**
     * The instant of a local date and time in [zone], resolved as `java.time`'s smart resolver
     * and `ZonedDateTime` did; `null` when the date or time does not exist or the weekday is wrong.
     */
    private fun epochMillis(
        zone: TimeZone,
        year: Int,
        month: Int,
        day: Int,
        time: Triple<Int, Int, Int>,
        weekday: Int?,
    ): Long? {
        val (hour, minute, second) = time
        val endOfDay = hour == MIDNIGHT_HOUR && minute == 0 && second == 0
        val calendar =
            GregorianCalendar(UTC, Locale.ROOT).apply {
                // Proleptic Gregorian, as java.time: no switch to the Julian calendar in 1582.
                gregorianChange = Date(Long.MIN_VALUE)
                isLenient = false
                clear()
                // Year 0 is 1 BC, as in java.time's proleptic year.
                if (year <= 0) set(Calendar.ERA, GregorianCalendar.BC)
                set(Calendar.YEAR, if (year <= 0) 1 - year else year)
                set(Calendar.MONTH, month)
            }
        val local =
            try {
                val lastDay = calendar.getActualMaximum(Calendar.DAY_OF_MONTH)
                calendar.set(Calendar.DAY_OF_MONTH, if (day in SMART_DAYS_FROM..31 && day > lastDay) lastDay else day)
                calendar.set(Calendar.HOUR_OF_DAY, if (endOfDay) 0 else hour)
                calendar.set(Calendar.MINUTE, minute)
                calendar.set(Calendar.SECOND, second)
                calendar.timeInMillis
            } catch (e: IllegalArgumentException) {
                // A field out of range: day 32, hour 25, second 60, a year past the calendar's range.
                return null
            }
        if (weekday != null && calendar.get(Calendar.DAY_OF_WEEK) - 1 != weekday) return null
        return atZone(if (endOfDay) local + DAY_MILLIS else local, zone)
    }

    /**
     * The instant of [local] (wall-clock milliseconds, as if in UTC) in [zone]. As `ZonedDateTime`:
     * in an overlap the earlier instant, in a gap the time moved later by the gap's length.
     */
    private fun atZone(
        local: Long,
        zone: TimeZone,
    ): Long {
        val before = zone.getOffset(local - DAY_MILLIS)
        val after = zone.getOffset(local + DAY_MILLIS)
        val valid = listOf(before, after).filter { zone.getOffset(local - it) == it }
        return local - (valid.maxOrNull() ?: before)
    }
}
