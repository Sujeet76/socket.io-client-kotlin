package io.github.kaeferfreund.socketio.parser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlin.random.Random

/**
 * [IsoInstant] replaces `java.time` (Android API 26) in [SocketIOValue.of]; it must write exactly
 * what the `java.time` formatter it replaced writes.
 */
class IsoInstantTest {
    private val reference = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    private fun assertSameAsJavaTime(millis: Long) = assertEquals(reference.format(Instant.ofEpochMilli(millis)), IsoInstant.format(millis), "millis=$millis")

    @Test
    fun matchesJavaTimeAtTheEdges() {
        val edges =
            listOf(
                0L, -1L, 1L, 999L, -999L, 86_399_999L, 86_400_000L, -86_400_000L,
                951_782_400_000L, // 2000-02-29
                4_107_542_400_000L, // 2100-03-01, not a leap year
                253_402_300_799_999L, // 9999-12-31T23:59:59.999Z
                253_402_300_800_000L, // 10000-01-01
                -62_135_596_800_000L, // 0001-01-01
                -62_135_596_800_001L, // year 0
                -62_167_219_200_001L, // year -1
                Long.MAX_VALUE, Long.MIN_VALUE,
            )
        edges.forEach(::assertSameAsJavaTime)
    }

    @Test
    fun matchesJavaTimeForRandomTimes() {
        val random = Random(24)
        repeat(200_000) { assertSameAsJavaTime(random.nextLong()) }
        repeat(200_000) { assertSameAsJavaTime(random.nextLong(-62_167_219_200_000L, 253_402_300_800_000L)) }
    }

    @Test
    fun instantsAcrossTheWholeJavaTimeRangeMatch() {
        // The formatter goes through LocalDateTime, whose range is a little narrower than Instant's.
        val first = LocalDateTime.MIN.toEpochSecond(ZoneOffset.UTC)
        val last = LocalDateTime.MAX.toEpochSecond(ZoneOffset.UTC)
        val random = Random(26)
        val samples = listOf(Instant.ofEpochSecond(first), Instant.ofEpochSecond(last, 999_999_999), Instant.EPOCH, Instant.ofEpochSecond(-1, 999_999_999)) +
            List(100_000) { Instant.ofEpochSecond(random.nextLong(first, last + 1), random.nextLong(1_000_000_000)) }
        for (instant in samples) assertEquals(SocketIOValue.Text(reference.format(instant)), SocketIOValue.of(instant), "$instant")
    }

    /** Past year 999,999,999 the `java.time` formatter threw `DateTimeException` out of `emit`; now the date is written. */
    @Test
    fun instantsPastTheFormattersRangeAreWritten() {
        assertEquals(SocketIOValue.Text("+1000000000-12-31T23:59:59.999Z"), SocketIOValue.of(Instant.MAX))
        assertEquals(SocketIOValue.Text("-1000000000-01-01T00:00:00.000Z"), SocketIOValue.of(Instant.MIN))
    }

    /** With core library desugaring and a minSdk below 26, apps hand over `j$.time.Instant`. */
    @Test
    fun desugaredInstantsConvert() {
        assertEquals(SocketIOValue.Text("1999-12-31T23:59:59.123Z"), SocketIOValue.of(`j$`.time.Instant(946_684_799L, 123_456_789)))
        val first = LocalDateTime.MIN.toEpochSecond(ZoneOffset.UTC)
        val last = LocalDateTime.MAX.toEpochSecond(ZoneOffset.UTC)
        val random = Random(8)
        repeat(50_000) {
            // Whole seconds, whole milliseconds and full nanoseconds: toString() writes 0, 3, 6 or 9 fraction digits.
            val second = random.nextLong(first, last + 1)
            val nano = listOf(0, random.nextInt(1_000) * 1_000_000, random.nextInt(1_000_000_000))[it % 3]
            val expected = reference.format(Instant.ofEpochSecond(second, nano.toLong()))
            assertEquals(SocketIOValue.Text(expected), SocketIOValue.of(`j$`.time.Instant(second, nano)), "$second.$nano")
        }
        assertEquals(SocketIOValue.Text("+1000000000-12-31T23:59:59.999Z"), SocketIOValue.of(`j$`.time.Instant(Instant.MAX.epochSecond, 999_999_999)))
        assertEquals(SocketIOValue.Text("-1000000000-01-01T00:00:00.000Z"), SocketIOValue.of(`j$`.time.Instant(Instant.MIN.epochSecond, 0)))
    }

    @Test
    fun datesAndJavaTimeInstantsStillConvert() {
        val instant = Instant.parse("1999-12-31T23:59:59.123Z")
        assertEquals(SocketIOValue.Text("1999-12-31T23:59:59.123Z"), SocketIOValue.of(Date.from(instant)))
        assertEquals(SocketIOValue.Text("1999-12-31T23:59:59.123Z"), SocketIOValue.of(instant))
        // Inside containers too: the java.time check now runs after Map, Iterable and arrays.
        assertEquals(
            SocketIOValue.Object(mapOf("at" to SocketIOValue.Text("1999-12-31T23:59:59.123Z"))),
            SocketIOValue.of(mapOf("at" to instant)),
        )
    }
}
