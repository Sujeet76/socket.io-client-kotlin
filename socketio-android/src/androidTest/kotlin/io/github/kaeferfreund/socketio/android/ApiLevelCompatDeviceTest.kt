package io.github.kaeferfreund.socketio.android

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kaeferfreund.socketio.ConnectionState
import io.github.kaeferfreund.socketio.SocketManager
import io.github.kaeferfreund.socketio.SocketManagerOptions
import io.github.kaeferfreund.socketio.Transport
import io.github.kaeferfreund.socketio.engineio.EngineCookie
import io.github.kaeferfreund.socketio.engineio.EngineCookieJar
import io.github.kaeferfreund.socketio.parser.SocketIOValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Date
import kotlin.time.Duration.Companion.seconds

/**
 * The paths that used `java.time` or `java.util.Base64` (Android API 26) before minSdk went to 24.
 * Meant for an API 24 or 25 device, where the old code failed with `NoClassDefFoundError`: payload
 * conversion of every map (a `java.time.Instant` check ran before the `Map` branch), dates,
 * binary over polling (Base64) and cookie parsing.
 */
@RunWith(AndroidJUnit4::class)
class ApiLevelCompatDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val managers = ArrayList<SocketManager>()

    private val fixtureUrl: String
        get() {
            val port =
                requireNotNull(InstrumentationRegistry.getArguments().getString("fixturePort")) {
                    "start fixtures/server.js on the host and pass -Pandroid.testInstrumentationRunnerArguments.fixturePort=<port>"
                }
            return "http://10.0.2.2:$port"
        }

    @After
    fun closeManagers() {
        managers.forEach(SocketManager::close)
    }

    @Test
    fun convertsMapsListsAndDatesOnThisApiLevel() {
        val value = SocketIOValue.of(mapOf("text" to "hi", "list" to listOf(1, true, null), "at" to Date(951_782_400_123L)))
        assertEquals(
            SocketIOValue.Object(
                mapOf(
                    "text" to SocketIOValue.Text("hi"),
                    "list" to SocketIOValue.Array(listOf(SocketIOValue.of(1), SocketIOValue.TRUE, SocketIOValue.Null)),
                    "at" to SocketIOValue.Text("2000-02-29T00:00:00.123Z"),
                ),
            ),
            value,
        )
    }

    @Test
    fun parsesCookieExpiryOnThisApiLevel() {
        val cookie = EngineCookie.parse("a=b; Expires=Tue, 01 Jul 2025 10:01:11 GMT", 0L)
        assertEquals(1_751_364_071_000L, cookie?.expiresAtMillis)
        // Zones come from the device's time zone data: an offset, a region in summer time, an
        // abbreviation, and a time in the spring-forward gap (moved later, as java.time did).
        val expected =
            mapOf(
                "Wed, 09-Jun-2021 10:18:14 GMT+02:00" to 1_623_226_694_000L,
                "Wed, 09-Jun-2021 10:18:14 Europe/Berlin" to 1_623_226_694_000L,
                "Wed, 09-Jun-2021 10:18:14 PST" to 1_623_259_094_000L,
                "Sun, 31-Mar-2024 02:30:00 Europe/Berlin" to 1_711_848_600_000L,
                "Sun, 27-Oct-2024 02:30:00 Europe/Berlin" to 1_729_989_000_000L,
                "Wednesday, 09-Jun-2021 10:18:14 GMT" to 1_623_233_894_000L,
            )
        for ((text, millis) in expected) assertEquals(text, millis, EngineCookie.parse("a=b; Expires=$text", 0L)?.expiresAtMillis)
        // Android's regex engine matches any Unicode digit with `\d`; the parser takes ASCII digits only.
        assertEquals(null, EngineCookie.parse("a=b; Expires=Wed, \uD835\uDFCE\uD835\uDFD7 Jun 2021 10:18:14 GMT", 0L)?.expiresAtMillis)
        assertEquals(null, EngineCookie.parse("a=b; Expires=Wed, \u0660\u0669 Jun 2021 10:18:14 GMT", 0L)?.expiresAtMillis)
        val jar = EngineCookieJar()
        jar.parseCookies(listOf("session=1; Max-Age=60"))
        assertEquals("session=1", jar.cookieHeader())
    }

    @Test
    fun sendsMapsOverWebSocketAndBinaryOverPolling() =
        runBlocking {
            for (transport in listOf(Transport.WEBSOCKET, Transport.POLLING)) {
                val manager =
                    SocketManager(
                        fixtureUrl,
                        SocketManagerOptions {
                            android(context) { mainThreadCallbacks = false }
                            transports = listOf(transport)
                            withCredentials = true
                        },
                    ).also { managers += it }
                val socket = manager.socket("/")
                withTimeout(20.seconds) { socket.state.first { it is ConnectionState.Connected } }
                val echoed = withTimeout(10.seconds) { socket.emitWithAck("echo", mapOf("roomId" to "r1", "ids" to listOf("a", "b"))) }
                assertEquals("r1", echoed[0].obj?.get("roomId")?.string)
                // Over polling, binary travels as Base64 text: the encoder that used java.util.Base64.
                val bytes = ByteArray(1_000) { it.toByte() }
                val binary = withTimeout(10.seconds) { socket.emitWithAck("parity-binary", bytes) }
                assertTrue("$transport on API ${Build.VERSION.SDK_INT}", bytes.contentEquals(binary[0].bytes))
            }
        }
}
