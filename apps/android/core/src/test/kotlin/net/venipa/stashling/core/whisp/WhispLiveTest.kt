package net.venipa.stashling.core.whisp

import net.venipa.stashling.core.downloads.LiveEvent
import net.venipa.stashling.core.whisp.Orpc.Frame
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

// The first four frames are a real exchange with whisp-server 0.1.0 (bun src/main.ts, 2026-12-13, events.subscribe after 0 over /rpc-ws).
// The job.* and error frames are built from the oRPC and queue.ts sources (no job runs on an empty server).
class WhispLiveTest {
    @Test
    fun subscribeRequest() {
        assertEquals("""{"i":"1","p":{"u":"/events/subscribe","b":{"json":{}}}}""", Orpc.subscribe(null))
        assertEquals("""{"i":"1","p":{"u":"/events/subscribe","b":{"json":{"after":42}}}}""", Orpc.subscribe(42))
    }

    @Test
    fun responseThenEvents() {
        assertEquals(Frame.Open, Orpc.parse("""{"i":"1","p":{"h":{"content-type":"text/event-stream"}}}"""))
        val created =
            Orpc.parse(
                """{"i":"1","t":3,"p":{"e":"message","d":{"json":{"id":2,"type":"userTag.created","at":"2026-12-13T00:16:18.476Z","sceneId":null,"itemId":null,"downloadId":null,"fileId":null,"userId":null,"data":{"userTagId":1}}}}}""",
            )
        assertEquals(Frame.Event(WhispEvent(2, "userTag.created", null, null)), created)
        val grabbed =
            Orpc.parse(
                """{"i":"1","t":3,"p":{"e":"message","d":{"json":{"id":9,"type":"download.grabbed","at":"2026-12-13T00:16:18.476Z","sceneId":4,"itemId":12,"downloadId":3,"fileId":null,"userId":null,"data":{}}}}}""",
            )
        assertEquals(Frame.Event(WhispEvent(9, "download.grabbed", 12, null)), grabbed)
    }

    @Test
    fun transientJobEventHasIdZeroAndJobId() {
        val f =
            Orpc.parse(
                """{"i":"1","t":3,"p":{"e":"message","d":{"json":{"id":0,"type":"job.succeeded","at":"2026-12-13T00:16:18.476Z","sceneId":null,"itemId":null,"downloadId":null,"fileId":null,"userId":null,"data":{"jobId":77,"type":"item_search"}}}}}""",
            )
        assertEquals(Frame.Event(WhispEvent(0, "job.succeeded", null, 77)), f)
    }

    @Test
    fun endsAndNoise() {
        assertEquals(Frame.End, Orpc.parse("""{"i":"1","p":{"s":401,"b":{"json":{"defined":true,"code":"UNAUTHORIZED","status":401,"message":"sign in first"}}}}"""))
        assertEquals(Frame.End, Orpc.parse("""{"i":"1","t":3,"p":{"e":"done"}}"""))
        assertEquals(Frame.End, Orpc.parse("""{"i":"1","t":3,"p":{"e":"error","d":{"json":{"code":"INTERNAL"}}}}"""))
        assertEquals(Frame.Other, Orpc.parse("""{"i":"2","p":{}}"""))
        assertEquals(Frame.Other, Orpc.parse("not json"))
        assertIs<Frame.Other>(Orpc.parse("""{"i":"1","t":4}"""))
    }

    @Test
    fun eventsBecomeLiveEvents() {
        assertEquals(LiveEvent.Queue, WhispEvent(1, "download.grabbed", 5, null).toLive())
        assertEquals(LiveEvent.Queue, WhispEvent(1, "download.import_blocked", 5, null).toLive())
        assertEquals(LiveEvent.Item(5, null), WhispEvent(1, "file.imported", 5, null).toLive())
        assertEquals(LiveEvent.Item(5, null), WhispEvent(1, "item.updated", 5, null).toLive())
        assertEquals(LiveEvent.SearchDone(77), WhispEvent(0, "job.failed", null, 77).toLive())
        assertEquals(LiveEvent.SearchDone(77), WhispEvent(0, "job.cancelled", null, 77).toLive())
        assertEquals(null, WhispEvent(0, "job.progress", null, 77).toLive())
        assertEquals(null, WhispEvent(0, "job.succeeded", null, null).toLive())
        assertEquals(null, WhispEvent(1, "userTag.created", null, null).toLive())
    }
}
