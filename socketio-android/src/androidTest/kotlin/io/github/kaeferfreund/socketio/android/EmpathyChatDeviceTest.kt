package io.github.kaeferfreund.socketio.android

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kaeferfreund.socketio.AuthProvider
import io.github.kaeferfreund.socketio.ConnectionState
import io.github.kaeferfreund.socketio.Socket
import io.github.kaeferfreund.socketio.SocketManager
import io.github.kaeferfreund.socketio.SocketManagerOptions
import io.github.kaeferfreund.socketio.SocketOptions
import io.github.kaeferfreund.socketio.Transport
import io.github.kaeferfreund.socketio.parser.SocketIOValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The Empathy chat protocol on a real device, against a local Empathy API server
 * (`apps/server`, reached as 10.0.2.2:8002). Skipped unless the instrumentation arguments
 * `empathyServer`, `seekerToken`, `listenerToken` and `listenerId` are set. One seeker and one
 * listener socket, configured as the app does: websocket only, token from an [AuthProvider],
 * callbacks off the main thread, no network binding.
 *
 * A test skipped by its assumption shows as a `<failure>` with `AssumptionViolatedException` in
 * AGP's JUnit XML; Gradle itself records it as skipped and the run passes.
 */
@RunWith(AndroidJUnit4::class)
class EmpathyChatDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val managers = ArrayList<SocketManager>()
    private val http = OkHttpClient()

    private fun arg(name: String): String = requireNotNull(args.getString(name))

    private class Party(
        val socket: Socket,
        val events: ConcurrentHashMap<String, MutableList<SocketIOValue?>>,
        val authCalls: AtomicInteger,
    ) {
        /** Waits until [event] has arrived [count] times in all. */
        suspend fun await(
            event: String,
            count: Int = 1,
        ) = withTimeout(10.seconds) { while (events[event].orEmpty().size < count) kotlinx.coroutines.delay(10) }
    }

    private fun party(token: String): Party {
        val events = ConcurrentHashMap<String, MutableList<SocketIOValue?>>()
        val authCalls = AtomicInteger()
        val manager =
            SocketManager(
                arg("empathyServer"),
                SocketManagerOptions {
                    android(context) {
                        mainThreadCallbacks = false
                        bindToActiveNetwork = false
                    }
                    transports = listOf(Transport.WEBSOCKET)
                },
            ).also { managers += it }
        val socket =
            manager.socket(
                "/",
                SocketOptions {
                    authProvider =
                        AuthProvider {
                            authCalls.incrementAndGet()
                            mapOf("token" to token)
                        }
                },
            ) {
                onAny { name, values -> events.getOrPut(name) { java.util.Collections.synchronizedList(ArrayList()) }.add(values.firstOrNull()) }
            }
        return Party(socket, events, authCalls)
    }

    /** Ends the session over REST, whatever state the sockets are in; a failure here must not hide the test's own. */
    private fun endSession(
        roomId: String,
        token: String,
    ) {
        // A connection pooled before a network drop can be dead; a fresh one avoids a read timeout.
        http.connectionPool.evictAll()
        runCatching { post("/chat/end/$roomId", token) }.onFailure { Log.w(TAG, "ending $roomId failed", it) }
    }

    private fun post(
        path: String,
        token: String,
        body: JSONObject = JSONObject(),
    ): JSONObject {
        val request =
            Request
                .Builder()
                .url("${arg("empathyServer")}/api/v1$path")
                .header("Authorization", "Bearer $token")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            assertTrue("$path -> ${response.code} $text", response.isSuccessful)
            return JSONObject(text).getJSONObject("data")
        }
    }

    private suspend fun ackOk(
        party: Party,
        event: String,
        payload: Map<String, Any?>,
    ): SocketIOValue? {
        val mark = TimeSource.Monotonic.markNow()
        val ack = withTimeout(10.seconds) { party.socket.emitWithAck(event, payload) }[0]
        Log.i(TAG, "$event acked in ${mark.elapsedNow().inWholeMilliseconds} ms on API ${Build.VERSION.SDK_INT}")
        assertEquals("$event ack: $ack", true, ack.obj?.get("ok")?.boolean)
        return ack.obj?.get("data")
    }

    @After
    fun close() {
        managers.forEach(SocketManager::close)
    }

    @Test
    fun aWholeChatSessionOverTheSocket() {
        assumeTrue("set empathyServer, seekerToken, listenerToken, listenerId", args.getString("empathyServer") != null)
        runBlocking {
            val seekerToken = arg("seekerToken")
            val listenerToken = arg("listenerToken")
            val seeker = party(seekerToken)
            val listener = party(listenerToken)
            withTimeout(20.seconds) {
                seeker.socket.state.first { it is ConnectionState.Connected }
                listener.socket.state.first { it is ConnectionState.Connected }
            }

            val roomId = post("/chat/initiate", seekerToken, JSONObject().put("otherUserId", arg("listenerId"))).getString("roomId")
            try {
                listener.await("chat:session_status_changed")
                ackOk(seeker, "chat:join_session", mapOf("roomId" to roomId))
                post("/chat/accept/$roomId", listenerToken)
                ackOk(listener, "chat:join_session", mapOf("roomId" to roomId))
                seeker.await("chat:session_accepted")

                ackOk(seeker, "chat:typing", mapOf("roomId" to roomId))
                listener.await("chat:user_typing")

                val clientId = UUID.randomUUID().toString()
                val send = mapOf("roomId" to roomId, "content" to "hello from API ${Build.VERSION.SDK_INT}", "clientId" to clientId)
                val message = ackOk(seeker, "chat:send_message", send)
                val messageId = message?.obj?.get("id")?.string!!
                listener.await("chat:new_message")
                assertEquals(clientId, listener.events["chat:new_message"]!!.last()?.obj?.get("message")?.obj?.get("clientId")?.string)
                // The same clientId again is the same message, never a second one.
                assertEquals(messageId, ackOk(seeker, "chat:send_message", send)?.obj?.get("id")?.string)

                ackOk(listener, "chat:message_delivered", mapOf("messageIds" to listOf(messageId)))
                seeker.await("chat:messages_delivered")
                ackOk(listener, "chat:react", mapOf("roomId" to roomId, "messageId" to messageId, "emoji" to "👍"))
                seeker.await("chat:reaction")

                // A dropped socket reconnects with a fresh call to the auth provider.
                val before = seeker.authCalls.get()
                seeker.socket.disconnect()
                withTimeout(10.seconds) { seeker.socket.state.first { it !is ConnectionState.Connected } }
                seeker.socket.connect()
                withTimeout(20.seconds) { seeker.socket.state.first { it is ConnectionState.Connected } }
                assertTrue("auth provider calls: $before -> ${seeker.authCalls.get()}", seeker.authCalls.get() > before)
                // The server rejoins live chats on connect, but asynchronously: an event sent in the
                // first milliseconds can be refused as "not a member". The app joins the open room
                // itself on every connect, and so does this test.
                ackOk(seeker, "chat:join_session", mapOf("roomId" to roomId))
                val typing = listener.events["chat:user_typing"].orEmpty().size
                ackOk(seeker, "chat:typing", mapOf("roomId" to roomId))
                listener.await("chat:user_typing", typing + 1)

                ackOk(seeker, "chat:end_session", mapOf("roomId" to roomId))
                seeker.await("chat:session_ended")
                listener.await("chat:session_ended")
            } finally {
                if (seeker.events["chat:session_ended"].isNullOrEmpty()) endSession(roomId, seekerToken)
            }
        }
    }

    /**
     * A real network loss: with `networkDrop=true`, a host script turns the device's Wi-Fi and
     * mobile data off a few seconds into the test and back on later (see the fork's
     * `scripts/empathy-network-drop.sh`). The socket must notice, reconnect on its own when the
     * network returns, and work in the chat room again.
     */
    @Test
    fun recoversFromANetworkDrop() {
        assumeTrue(args.getString("empathyServer") != null && args.getString("networkDrop") == "true")
        runBlocking {
            val seekerToken = arg("seekerToken")
            val seeker = party(seekerToken)
            val listener = party(arg("listenerToken"))
            withTimeout(20.seconds) {
                seeker.socket.state.first { it is ConnectionState.Connected }
                listener.socket.state.first { it is ConnectionState.Connected }
            }
            val roomId = post("/chat/initiate", seekerToken, JSONObject().put("otherUserId", arg("listenerId"))).getString("roomId")
            try {
                post("/chat/accept/$roomId", arg("listenerToken"))
                ackOk(seeker, "chat:join_session", mapOf("roomId" to roomId))
                val listenerSession = listener.socket.id
                val lost = TimeSource.Monotonic.markNow()
                withTimeout(90.seconds) { seeker.socket.state.first { it !is ConnectionState.Connected } }
                Log.i(TAG, "network drop noticed after ${lost.elapsedNow().inWholeMilliseconds} ms")
                val back = TimeSource.Monotonic.markNow()
                withTimeout(120.seconds) { seeker.socket.state.first { it is ConnectionState.Connected } }
                Log.i(TAG, "reconnected ${back.elapsedNow().inWholeMilliseconds} ms after the drop was noticed")
                // The listener is on the same device and lost the network too: both rejoin, as the app does.
                // A new session id, not a stale Connected from before the drop.
                withTimeout(30.seconds) { listener.socket.state.first { it is ConnectionState.Connected && it.id != listenerSession } }
                ackOk(seeker, "chat:join_session", mapOf("roomId" to roomId))
                ackOk(listener, "chat:join_session", mapOf("roomId" to roomId))
                val clientId = UUID.randomUUID().toString()
                ackOk(seeker, "chat:send_message", mapOf("roomId" to roomId, "content" to "after the drop", "clientId" to clientId))
                withTimeout(10.seconds) {
                    while (listener.events["chat:new_message"].orEmpty().none { it?.obj?.get("message")?.obj?.get("clientId")?.string == clientId }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
            } finally {
                endSession(roomId, seekerToken)
            }
        }
    }

    @Test
    fun aBadTokenIsRefused() {
        assumeTrue(args.getString("empathyServer") != null)
        runBlocking {
            val refused = CompletableDeferred<String?>()
            val manager =
                SocketManager(
                    arg("empathyServer"),
                    SocketManagerOptions {
                        android(context) { bindToActiveNetwork = false }
                        transports = listOf(Transport.WEBSOCKET)
                        reconnection = false
                    },
                ).also { managers += it }
            manager.socket("/", SocketOptions { auth = mapOf("token" to "not-a-token") }) {
                onConnectError { refused.complete(it.message) }
            }
            assertEquals("Authentication failed", withTimeout(10.seconds) { refused.await() })
        }
    }

    private companion object {
        const val TAG = "EmpathyChatDeviceTest"
    }
}
