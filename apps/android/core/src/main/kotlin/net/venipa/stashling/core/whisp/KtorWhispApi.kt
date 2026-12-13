package net.venipa.stashling.core.whisp

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import net.venipa.stashling.core.whisparr.SystemStatus
import net.venipa.stashling.core.whisparr.WhisparrError
import net.venipa.stashling.core.whisparr.normalizeWhisparrUrl
import java.io.IOException

internal val whispJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

/**
 * Whisp's native API: `POST {base}/api/v1/<ns>/<proc>` with a JSON body (the contract has no custom routes).
 * [client] comes from WhisparrClients.httpClient: it carries the key as x-api-key. Throws [WhisparrError].
 */
class KtorWhispApi(
    private val client: HttpClient,
    baseUrl: String,
) {
    private val api = "${normalizeWhisparrUrl(baseUrl)}/api/v1"

    suspend fun status(): SystemStatus = post("system/status")

    suspend fun libraries(): List<WhispLibrary> = post("libraries/list", passive = true)

    suspend fun profiles(): List<WhispNamed> = post("profiles/list", passive = true)

    suspend fun userTags(): List<WhispNamed> = post("userTags/list", passive = true)

    suspend fun createTag(name: String): WhispNamed = post("userTags/create", buildJsonObject { put("name", name) })

    suspend fun byRef(stashId: String): WhispByRef = post(
        "scenes/byRef",
        buildJsonObject {
            put("source", "stashdb")
            put("value", stashId)
        },
        passive = true,
    )

    /** In-library scenes, 100 per page; pass the previous page's [WhispPage.next]. */
    suspend fun libraryScenes(cursor: JsonObject?): WhispPage<WhispSceneRow> = post(
        "scenes/list",
        buildJsonObject {
            put("inLibrary", true)
            put("allGenders", true)
            put("limit", 100)
            cursor?.let { put("cursor", it) }
        },
        passive = true,
    )

    suspend fun addItem(
        sceneId: Int,
        libraryId: Int,
        monitored: Boolean,
    ): Int = post<WhispItemAdded>(
        "items/add",
        buildJsonObject {
            put("sceneId", sceneId)
            put("libraryId", libraryId)
            put("monitored", monitored)
            put("search", false)
        },
    ).itemId

    suspend fun updateItem(
        itemId: Int,
        qualityProfileId: Int?,
        tagIds: List<Int>?,
    ) {
        post<JsonObject>(
            "items/update",
            buildJsonObject {
                put("itemId", itemId)
                qualityProfileId?.let { put("qualityProfileId", it) }
                tagIds?.let { put("tagIds", JsonArray(it.map(::JsonPrimitive))) }
            },
        )
    }

    suspend fun setMonitored(
        itemIds: List<Int>,
        monitored: Boolean,
    ) {
        post<JsonObject>(
            "items/bulkUpdate",
            buildJsonObject {
                put("itemIds", JsonArray(itemIds.map(::JsonPrimitive)))
                put("monitored", monitored)
            },
        )
    }

    suspend fun search(itemIds: List<Int>): WhispSearchRes = post("items/search", buildJsonObject { put("itemIds", JsonArray(itemIds.map(::JsonPrimitive))) })

    suspend fun files(itemId: Int): List<WhispFile> = post("items/files", buildJsonObject { put("itemId", itemId) }, passive = true)

    // Whisp asks every indexer inside this request.
    suspend fun releases(itemId: Int): List<WhispRelease> = post<WhispReleases>("releases/search", buildJsonObject { put("itemId", itemId) }, longTimeout = true).releases

    suspend fun grab(
        itemId: Int,
        indexerId: Int,
        guid: String,
    ) {
        post<JsonObject>(
            "releases/grab",
            buildJsonObject {
                put("itemId", itemId)
                put("indexerId", indexerId)
                put("guid", guid)
            },
        )
    }

    suspend fun downloads(): List<WhispQueueRow> = post<WhispDownloads>("downloads/list", passive = true).rows

    suspend fun removeDownload(
        id: Int,
        blocklist: Boolean,
    ) {
        post<JsonObject>(
            "downloads/remove",
            buildJsonObject {
                put("id", id)
                put("blocklist", blocklist)
                put("client", "remove")
            },
        )
    }

    /** Newest first; [cursor] = the previous page's next. */
    suspend fun history(cursor: JsonObject?): WhispPage<WhispHistoryRow> = post(
        "history/list",
        buildJsonObject {
            put("events", JsonArray(HISTORY_EVENTS.map(::JsonPrimitive)))
            put("limit", 100)
            cursor?.let { put("cursor", it) }
        },
        passive = true,
    )

    suspend fun activity(): WhispActivity = post("jobs/activity", passive = true)

    // x-whisp-passive: a poll must not keep an idle PIN session open.
    private suspend inline fun <reified T> post(
        path: String,
        body: JsonObject = JsonObject(emptyMap()),
        passive: Boolean = false,
        longTimeout: Boolean = false,
    ): T = decode(send(path, body, passive, longTimeout))

    private suspend fun send(
        path: String,
        body: JsonObject,
        passive: Boolean,
        longTimeout: Boolean,
    ): String {
        val response =
            try {
                client.post("$api/$path") {
                    header("Accept", "application/json")
                    if (passive) header("x-whisp-passive", "1")
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                    if (longTimeout) {
                        timeout {
                            requestTimeoutMillis = RELEASES_TIMEOUT_MS
                            socketTimeoutMillis = RELEASES_TIMEOUT_MS
                        }
                    }
                }
            } catch (e: IOException) {
                throw WhisparrError.Network(e)
            }
        val text =
            try {
                response.bodyAsText()
            } catch (e: IOException) {
                throw WhisparrError.Network(e)
            }
        if (response.status.value in 300..399) throw WhisparrError.Http(response.status.value, "Whisp redirected (auth proxy in front of /api?)")
        if (!response.status.isSuccess()) throw whispError(response.status.value, text)
        return text
    }

    // Non-JSON 200s (wrong urlBase, proxy login page) must surface as WhisparrError, callers only catch that.
    private inline fun <reified T> decode(text: String): T = try {
        whispJson.decodeFromString(serializer<T>(), text)
    } catch (e: IllegalArgumentException) { // SerializationException is one
        throw WhisparrError.Http(200, "Unexpected reply from Whisparr (not its API?)")
    }

    companion object {
        const val RELEASES_TIMEOUT_MS = 300_000L
        private val HISTORY_EVENTS = listOf("grabbed", "imported", "import_failed", "download_failed")
    }
}

internal fun errorCode(body: String): String? = runCatching { whispJson.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("code")?.jsonPrimitive?.contentOrNull }.getOrNull()

/** An oRPC error body is `{code,status,message,data?}`; 403 with a `data.code` (PIN_LOCKED, ADULT_CONFIRM_REQUIRED, …) is not a bad key. */
internal fun whispError(
    status: Int,
    body: String,
): WhisparrError {
    val o = runCatching { whispJson.parseToJsonElement(body).jsonObject }.getOrNull()
    val message = o?.get("message")?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() } ?: body.take(200).ifBlank { "HTTP $status" }
    val code = errorCode(body)
    return if (status == 401 || (status == 403 && code == null)) WhisparrError.Unauthorized() else WhisparrError.Http(status, message)
}
