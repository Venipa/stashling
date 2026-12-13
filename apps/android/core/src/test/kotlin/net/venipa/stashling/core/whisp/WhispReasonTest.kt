package net.venipa.stashling.core.whisp

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class WhispReasonTest {
    @Test
    fun msgJsonReadsAsItsKeyAndParams() {
        assertEquals("whisp_server_downloadMovedCategory (done)", whispReason("""{"key":"whisp_server_downloadMovedCategory","params":{"category":"done"}}"""))
        assertEquals("a; b (1)", whispReason("""[{"key":"a"},{"key":"b","params":{"n":1}}]"""))
        // a param can be a Msg itself
        assertEquals("outer (inner (x))", whispReason("""{"key":"outer","params":{"p":{"key":"inner","params":{"q":"x"}}}}"""))
    }

    @Test
    fun plainTextAndOtherJsonStayAsTheyAre() {
        assertEquals("par2 failed", whispReason("par2 failed"))
        assertEquals("[not json", whispReason("[not json"))
        assertEquals("""{"error":"x"}""", whispReason("""{"error":"x"}"""))
        assertEquals("[]", whispReason("[]"))
    }
}
