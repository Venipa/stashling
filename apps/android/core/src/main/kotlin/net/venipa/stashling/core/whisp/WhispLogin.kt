package net.venipa.stashling.core.whisp

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.cookies.cookies
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.venipa.stashling.core.whisparr.WhisparrClients
import net.venipa.stashling.core.whisparr.WhisparrError
import net.venipa.stashling.core.whisparr.normalizeWhisparrUrl
import java.io.IOException
import java.net.URLDecoder

/** Own client, cookies kept for this call only. Whisp has no 2FA step here and only the owner may make keys. */
object WhispLogin {
    /** Signs in with a password and creates an admin key "Stashling · [deviceName]"; the session is dropped afterwards. */
    suspend fun createKey(
        baseUrl: String,
        user: String,
        pass: String,
        deviceName: String,
        ignoreCertErrors: Boolean = false,
        engine: HttpClientEngine = WhisparrClients.engine(ignoreCertErrors),
    ): String {
        val base = normalizeWhisparrUrl(baseUrl)
        val client =
            HttpClient(engine) {
                expectSuccess = false
                followRedirects = false
                install(HttpCookies) { storage = AcceptAllCookiesStorage() }
                install(HttpTimeout) {
                    connectTimeoutMillis = 10_000
                    requestTimeoutMillis = 30_000
                }
            }
        return try {
            client.use { http ->
                val signIn =
                    http.post("$base/api/auth/sign-in/username") {
                        contentType(ContentType.Application.Json)
                        setBody(
                            buildJsonObject {
                                put("username", user)
                                put("password", pass)
                            }.toString(),
                        )
                    }
                val signInBody = signIn.bodyAsText()
                if (signIn.status.value == 401) throw WhisparrError.BadLogin()
                if (!signIn.status.isSuccess()) throw loginError(signIn.status.value, signInBody)
                val json = runCatching { whispJson.parseToJsonElement(signInBody).jsonObject }.getOrNull() ?: throw WhisparrError.Http(200, NOT_WHISP)
                if (json["twoFactorRedirect"]?.jsonPrimitive?.booleanOrNull == true) {
                    throw WhisparrError.Http(401, "This account uses two-factor sign-in. Paste an API key instead.")
                }
                val csrf =
                    http.cookies(base).firstOrNull { it.name == CSRF_COOKIE }?.value?.let { URLDecoder.decode(it, "UTF-8") }
                        ?: throw WhisparrError.Http(200, NOT_WHISP)
                val created =
                    http.post("$base/api/v1/apiKeys/create") {
                        header("x-csrf-token", csrf)
                        contentType(ContentType.Application.Json)
                        setBody(
                            buildJsonObject {
                                put("name", "Stashling · $deviceName")
                                put("scopes", JsonArray(listOf(JsonPrimitive("admin"))))
                            }.toString(),
                        )
                    }
                val body = created.bodyAsText()
                if (!created.status.isSuccess()) throw loginError(created.status.value, body)
                runCatching { whispJson.parseToJsonElement(body).jsonObject["key"]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: throw WhisparrError.Http(200, NOT_WHISP)
            }
        } catch (e: IOException) {
            throw WhisparrError.Network(e)
        } finally {
            engine.close() // HttpClient(engine) leaves a passed-in engine open
        }
    }

    private const val CSRF_COOKIE = "whisp_csrf"
    private const val NOT_WHISP = "Unexpected reply (not Whisp?)"

    /** A refused 403 carries a `data.code` saying why; without one the account is not the owner. */
    private fun loginError(
        status: Int,
        body: String,
    ): WhisparrError = when {
        errorCode(body) == "PIN_LOCKED" -> WhisparrError.Http(status, "Whisp is PIN-locked. Unlock it in the Whisp web app, or paste an API key.")
        errorCode(body) == "MUST_SETUP_2FA" -> WhisparrError.Http(status, "Turn on two-factor sign-in in Whisp first, or paste an API key.")
        errorCode(body) == "ADULT_CONFIRM_REQUIRED" -> WhisparrError.Http(status, "Confirm 18+ in the Whisp web app first.")
        status == 401 || status == 403 -> WhisparrError.Http(status, "Only the Whisp owner can make an API key. Sign in as the owner, or paste a key.")
        else -> whispError(status, body)
    }
}
