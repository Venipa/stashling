package net.venipa.stashling.core.whisp

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.venipa.stashling.core.whisparr.WhisparrError
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

// Headers and bodies as recorded from whisp-server 0.1.0 (setup, sign-in, apiKeys/create), 2026-12-13.
class WhispLoginTest {
    private val json = HttpHeaders.ContentType to listOf("application/json")
    private val cookies =
        HttpHeaders.SetCookie to
            listOf(
                "whisp.session_token=xOYPZBRE.%2FPfudDq6AXJ4Jm%2FaaZICGFHQ; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax",
                "whisp_csrf=mO4XAllOLy4Tagu7h7TRQl5oCCQzCRP6; Max-Age=2592000; Path=/; SameSite=Lax",
            )
    private val signedIn = """{"redirect":false,"token":"xOYPZBRE","user":{"username":"owner","role":"owner","twoFactorEnabled":false,"id":"1"}}"""
    private val key = """{"id":1,"name":"Stashling · Pixel","prefix":"wsp_xoJGJF","scopes":["admin"],"createdAt":"2026-12-13T00:16:11.220Z","lastUsedAt":null,"key":"wsp_secret"}"""

    private fun body(r: HttpRequestData) = whispJson.parseToJsonElement((r.body as TextContent).text).jsonObject

    @Test
    fun signsInThenCreatesAKeyWithCookieAndCsrf() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                seen += req
                when (req.url.encodedPath) {
                    "/whisp/api/auth/sign-in/username" -> respond(signedIn, HttpStatusCode.OK, headersOf(json, cookies))

                    "/whisp/api/v1/apiKeys/create" ->
                        if (req.headers["x-csrf-token"] == "mO4XAllOLy4Tagu7h7TRQl5oCCQzCRP6" && req.headers[HttpHeaders.Cookie]?.contains("whisp.session_token=") == true) {
                            respond(key, HttpStatusCode.OK, headersOf(json))
                        } else {
                            respond("""{"defined":true,"code":"FORBIDDEN","status":403,"message":"missing or wrong CSRF token"}""", HttpStatusCode.Forbidden, headersOf(json))
                        }

                    else -> error("unexpected ${req.url}")
                }
            }
        assertEquals("wsp_secret", WhispLogin.createKey("whisp.lan/whisp/", "owner", "pw", "Pixel", engine = engine))
        assertEquals(mapOf("username" to "owner", "password" to "pw"), body(seen[0]).mapValues { it.value.jsonPrimitive.content })
        val create = body(seen[1])
        assertEquals("Stashling · Pixel", create["name"]!!.jsonPrimitive.content)
        assertEquals("""["admin"]""", create["scopes"].toString())
    }

    @Test
    fun badPasswordAndTwoFactor() = runTest {
        val bad = MockEngine { respond("""{"message":"Invalid username or password","code":"INVALID_USERNAME_OR_PASSWORD"}""", HttpStatusCode.Unauthorized, headersOf(json)) }
        assertIs<WhisparrError.BadLogin>(assertFailsWith<WhisparrError> { WhispLogin.createKey("http://w", "o", "x", "d", engine = bad) })
        // better-auth's twoFactor plugin answers 200 without a session
        val twoFa = MockEngine { respond("""{"twoFactorRedirect":true}""", HttpStatusCode.OK, headersOf(json)) }
        val e = assertFailsWith<WhisparrError.Http> { WhispLogin.createKey("http://w", "o", "x", "d", engine = twoFa) }
        assertEquals("This account uses two-factor sign-in. Paste an API key instead.", e.message)
    }

    @Test
    fun notTheOwnerPinLockedAndNotWhisp() = runTest {
        fun failing(status: HttpStatusCode, create: String) = MockEngine { req ->
            if (req.url.encodedPath.endsWith("sign-in/username")) respond(signedIn, HttpStatusCode.OK, headersOf(json, cookies)) else respond(create, status, headersOf(json))
        }
        val notOwner = failing(HttpStatusCode.Forbidden, """{"defined":true,"code":"FORBIDDEN","status":403,"message":"Not allowed"}""")
        assertEquals("Only the Whisp owner can make an API key. Sign in as the owner, or paste a key.", assertFailsWith<WhisparrError.Http> { WhispLogin.createKey("http://w", "o", "x", "d", engine = notOwner) }.message)
        val locked = failing(HttpStatusCode.Forbidden, """{"defined":true,"code":"FORBIDDEN","status":403,"message":"PIN","data":{"code":"PIN_LOCKED"}}""")
        assertEquals("Whisp is PIN-locked. Unlock it in the Whisp web app, or paste an API key.", assertFailsWith<WhisparrError.Http> { WhispLogin.createKey("http://w", "o", "x", "d", engine = locked) }.message)
        val setup2fa = failing(HttpStatusCode.Forbidden, """{"code":"FORBIDDEN","status":403,"message":"2FA","data":{"code":"MUST_SETUP_2FA"}}""")
        assertEquals("Turn on two-factor sign-in in Whisp first, or paste an API key.", assertFailsWith<WhisparrError.Http> { WhispLogin.createKey("http://w", "o", "x", "d", engine = setup2fa) }.message)
        // a proxy's HTML page on 200
        val html = MockEngine { respond("<html>login</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) }
        assertEquals(200, assertFailsWith<WhisparrError.Http> { WhispLogin.createKey("http://w", "o", "x", "d", engine = html) }.status)
    }
}
