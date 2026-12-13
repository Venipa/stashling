package net.venipa.stashling.core.whisp

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import net.venipa.stashling.core.data.WhisparrAccount
import net.venipa.stashling.core.whisparr.WhisparrClients
import net.venipa.stashling.core.whisparr.normalizeWhisparrUrl
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource

/** One stored (or transient, id 0) Whisp event. [jobId] is `data.jobId` of the job.* events. */
data class WhispEvent(
    val id: Long,
    val type: String,
    val itemId: Int?,
    val jobId: Int?,
)

/** oRPC's websocket peer framing (@orpc/standard-server-peer) for the one call we make: events/subscribe. */
object Orpc {
    private const val CALL_ID = "1"

    sealed interface Frame {
        /** The server accepted the subscription (response headers, `text/event-stream`). */
        data object Open : Frame

        data class Event(
            val event: WhispEvent,
        ) : Frame

        /** An error response, or the iterator's done/error: the session is over. */
        data object End : Frame

        data object Other : Frame
    }

    /** [after] = last seen event id: Whisp replays the stored ones after it; null = only what happens from now. */
    fun subscribe(after: Long?): String {
        val input = if (after != null) "\"after\":$after" else ""
        return "{\"i\":\"$CALL_ID\",\"p\":{\"u\":\"/events/subscribe\",\"b\":{\"json\":{$input}}}}"
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): Frame {
        val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return Frame.Other
        if (o.str("i") != CALL_ID) return Frame.Other
        val p = o["p"] as? JsonObject ?: return Frame.Other
        return when (o["t"]?.jsonPrimitive?.intOrNull) {
            null -> if ((p["s"]?.jsonPrimitive?.intOrNull ?: 200) == 200) Frame.Open else Frame.End
            3 -> if (p.str("e") == "message") event(p) else Frame.End
            else -> Frame.Other
        }
    }

    private fun event(p: JsonObject): Frame {
        val e = (p["d"] as? JsonObject)?.get("json") as? JsonObject ?: return Frame.Other
        val type = e.str("type") ?: return Frame.Other
        val data = e["data"] as? JsonObject
        return Frame.Event(
            WhispEvent(
                id = runCatching { e["id"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: 0,
                type = type,
                itemId = runCatching { e["itemId"]?.jsonPrimitive?.intOrNull }.getOrNull(),
                jobId = runCatching { data?.get("jobId")?.jsonPrimitive?.intOrNull }.getOrNull(),
            ),
        )
    }

    private fun JsonObject.str(key: String): String? = runCatching { get(key)?.jsonPrimitive?.contentOrNull }.getOrNull()
}

/**
 * Whisp's live events (`/rpc-ws`, events.subscribe) while [events] is collected. Keeps the last stored event id, so a
 * reconnect replays what it missed. Auth by the x-api-key header, so the key is never in a URL. Logs only fixed text.
 */
class WhispLive(
    private val account: WhisparrAccount,
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private var lastId: Long? = null

    val events: Flow<WhispEvent> =
        channelFlow {
            val client =
                WhisparrClients.httpClient(account.apiKey, WhisparrClients.engine(account.ignoreCertErrors)) {
                    install(WebSockets) { pingIntervalMillis = PING_MS } // a dead link (Doze, Wi-Fi switch) ends the session
                }
            var backoff = MIN_BACKOFF_MS
            try {
                while (true) {
                    try {
                        val started = TimeSource.Monotonic.markNow()
                        if (session(client) && started.elapsedNow().inWholeMilliseconds >= STABLE_MS) backoff = MIN_BACKOFF_MS
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("Whisp live: disconnected (error)")
                    }
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            } finally {
                _connected.value = false
                client.close()
            }
        }

    /** One connection until it ends; true if the server accepted the subscription. */
    private suspend fun ProducerScope<WhispEvent>.session(client: HttpClient): Boolean {
        val base = normalizeWhisparrUrl(account.baseUrl)
        val ws =
            client.webSocketSession {
                url("ws" + base.removePrefix("http") + "/rpc-ws")
                timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
            }
        var open = false
        try {
            ws.send(Frame.Text(Orpc.subscribe(lastId)))
            for (frame in ws.incoming) {
                if (frame !is Frame.Text) continue
                when (val f = Orpc.parse(frame.readText())) {
                    Orpc.Frame.Open -> {
                        open = true
                        _connected.value = true
                        log("Whisp live: connected")
                    }

                    is Orpc.Frame.Event -> {
                        if (f.event.id > 0) lastId = f.event.id // transient events carry id 0
                        send(f.event)
                    }

                    Orpc.Frame.End -> return open

                    Orpc.Frame.Other -> Unit
                }
            }
            return open
        } finally {
            if (_connected.value) log("Whisp live: disconnected")
            _connected.value = false
            withContext(NonCancellable) { withTimeoutOrNull(1_000) { runCatching { ws.close() } } }
        }
    }

    private companion object {
        const val PING_MS = 20_000L
        const val MIN_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val STABLE_MS = 30_000L
    }
}
