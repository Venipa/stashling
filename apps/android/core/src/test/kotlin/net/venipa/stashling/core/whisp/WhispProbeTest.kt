package net.venipa.stashling.core.whisp

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals

class WhispProbeTest {
    private suspend fun probe(status: HttpStatusCode, body: String, type: String = "application/json") = WhispProbe.isWhisp(
        "http://w/whisp",
        engine = MockEngine { req ->
            assertEquals("/whisp/api/v1/system/status", req.url.encodedPath)
            respond(body, status, headersOf(HttpHeaders.ContentType, type))
        },
    )

    @Test
    fun whispAnswersWithAVersionOrAnOrpcError() = runTest {
        assertEquals(true, probe(HttpStatusCode.OK, """{"version":"0.1.0"}"""))
        assertEquals(true, probe(HttpStatusCode.Unauthorized, """{"defined":true,"code":"UNAUTHORIZED","status":401,"message":"sign in first"}"""))
    }

    @Test
    fun whisparrAndOtherServersAreNotWhisp() = runTest {
        assertEquals(false, probe(HttpStatusCode.NotFound, """{"message":"NotFound"}"""))
        assertEquals(false, probe(HttpStatusCode.NotFound, ""))
        assertEquals(false, probe(HttpStatusCode.Unauthorized, ""))
        assertEquals(false, probe(HttpStatusCode.OK, "<html>app</html>", "text/html")) // an SPA fallback
    }

    @Test
    fun unreachableIsUnknown() = runTest {
        assertEquals(null, WhispProbe.isWhisp("http://w", engine = MockEngine { throw IOException("refused") }))
    }
}
