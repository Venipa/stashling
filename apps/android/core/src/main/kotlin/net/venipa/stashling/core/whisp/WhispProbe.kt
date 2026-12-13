package net.venipa.stashling.core.whisp

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.jsonObject
import net.venipa.stashling.core.whisparr.WhisparrClients
import net.venipa.stashling.core.whisparr.normalizeWhisparrUrl
import java.io.IOException

/** The guard behind the server pick: Whisp answers POST /api/v1/system/status, Whisparr 404s there. */
object WhispProbe {
    /** true = answers like Whisp, false = does not, null = unreachable (the normal connect then says why). */
    suspend fun isWhisp(
        baseUrl: String,
        ignoreCertErrors: Boolean = false,
        engine: HttpClientEngine = WhisparrClients.engine(ignoreCertErrors),
    ): Boolean? {
        val base = normalizeWhisparrUrl(baseUrl)
        val client =
            HttpClient(engine) {
                expectSuccess = false
                followRedirects = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 10_000
                    requestTimeoutMillis = 15_000
                }
            }
        return try {
            client.use { http ->
                val res =
                    http.post("$base/api/v1/system/status") {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                val json = runCatching { whispJson.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull()
                // 200 {version}, or an oRPC error {code,…} when a key is needed; a web page or a bare 404 is not Whisp.
                when (res.status.value) {
                    200 -> json?.containsKey("version") == true
                    401, 403 -> json?.containsKey("code") == true
                    else -> false
                }
            }
        } catch (e: IOException) {
            null
        } finally {
            engine.close()
        }
    }
}
