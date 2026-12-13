package net.venipa.stashling.core.whisparr

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import net.venipa.stashling.core.data.DEFAULT_PRESET_ID
import net.venipa.stashling.core.data.Settings
import net.venipa.stashling.core.data.SettingsStore
import net.venipa.stashling.core.data.TagRule
import net.venipa.stashling.core.data.WhisparrDefaults
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.data.asPreset
import net.venipa.stashling.core.downloads.DownloadRow
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.HistoryKind
import net.venipa.stashling.core.downloads.LiveEvent
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WhisparrRepositoryTest {
    private val scene = WhisparrScene(id = 7, title = "S", foreignId = "uuid-1", monitored = true)

    private fun queueItem(
        status: String = "downloading",
        state: String? = "downloading",
    ) = QueueItem(id = 1, movieId = 7, size = 100.0, sizeleft = 25.0, status = status, trackedDownloadState = state)

    @Test
    fun `panel state derivation`() {
        assertIs<PanelState.Missing>(derivePanelState(scene, emptyList(), null))
        // A finished search that already grabbed (history) but isn't in the queue yet keeps following, not "no release".
        val done = CommandRes(7, "MoviesSearch", "completed")
        assertIs<PanelState.Missing>(derivePanelState(scene, emptyList(), done))
        assertIs<PanelState.Searching>(derivePanelState(scene, emptyList(), done, grabbedPending = true))
        assertIs<PanelState.Downloaded>(derivePanelState(scene.copy(hasFile = true), emptyList(), null))
        val q = derivePanelState(scene.copy(hasFile = true), listOf(queueItem()), null)
        assertIs<PanelState.InQueue>(q)
        assertEquals(0.75, q.item.progress)
        assertIs<PanelState.Failed>(derivePanelState(scene, listOf(queueItem(state = "failedPending")), null))
        assertIs<PanelState.Failed>(derivePanelState(scene, listOf(queueItem(status = "failed", state = null)), null))
        assertIs<PanelState.Missing>(derivePanelState(scene, listOf(queueItem().copy(movieId = 99)), null))
        assertIs<PanelState.Searching>(derivePanelState(scene, emptyList(), CommandRes(3, "MoviesSearch", "started")))
        assertIs<PanelState.Missing>(derivePanelState(scene, emptyList(), CommandRes(3, "MoviesSearch", "completed")))
        assertIs<PanelState.Searching>(derivePanelState(scene, listOf(queueItem(state = "failedPending")), CommandRes(3, "MoviesSearch", "queued")))
        assertIs<PanelState.Failed>(derivePanelState(scene, listOf(queueItem(state = "failedPending")), CommandRes(3, "MoviesSearch", "completed")))
    }

    @Test
    fun `add body matches the web UI shape`() {
        val body = addMovieBody(whisparrJson.parseToJsonElement(LOOKUP).jsonObject["movie"]!!.jsonObject, WhisparrDefaults("/data/scenes", 4).asPreset())
        val expected =
            whisparrJson.parseToJsonElement(
                """{"id":0,"title":"Some Scene","foreignId":"uuid-1","stashId":"uuid-1","tpdbId":null,"tmdbId":0,
                "images":[{"coverType":"screenshot","remoteUrl":"https://x/y.jpg"}],"monitored":true,"qualityProfileId":4,
                "rootFolderPath":"/data/scenes","tags":[],"addOptions":{"monitor":"movieOnly","searchForMovie":false}}""",
            )
        assertEquals(expected, body)
    }

    private val jav = WhisparrPreset("p-jav", "JAV 1080p", "/media/jav", 6, monitor = "none", searchOnAdd = false, whisparrTagIds = listOf(3, 5))
    private val k4 = WhisparrPreset("p-4k", "Western 4K", "/media/4k", 8)
    private val ruled =
        Settings(
            whisparr = WhisparrDefaults("/data/scenes", 4),
            presets = listOf(jav, k4),
            tagRules = listOf(TagRule("t-4k", "4K", "p-4k"), TagRule("t-jav", "JAV", "p-jav"), TagRule("t-gone", "Gone", "p-deleted")),
        )

    @Test
    fun `preset resolution - first rule in list order wins, Default if none`() {
        assertEquals(k4 to ruled.tagRules[0], ruled.resolvePreset(listOf("t-jav", "t-4k")))
        assertEquals(jav to ruled.tagRules[1], ruled.resolvePreset(listOf("x", "t-jav")))
        // A rule whose preset is gone is skipped.
        assertEquals(DEFAULT_PRESET_ID to null, ruled.resolvePreset(listOf("t-gone")).let { it.first.id to it.second })
        assertEquals(ruled.whisparr.asPreset() to null, ruled.resolvePreset(emptyList()))
        // Deleting a preset points its rules at Default.
        val after = ruled.withoutPreset("p-jav")
        assertEquals(listOf(k4), after.presets)
        assertEquals(DEFAULT_PRESET_ID, after.tagRules[1].presetId)
        assertEquals(DEFAULT_PRESET_ID to after.tagRules[1], after.resolvePreset(listOf("t-jav")).let { it.first.id to it.second })
    }

    @Test
    fun `add uses the resolved preset, or the override`() = runTest {
        val bodies = mutableListOf<JsonObject>()
        val engine =
            MockEngine { req ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                when (req.url.encodedPath) {
                    "/api/v3/lookup/scene" -> respond("[${LOOKUP.replace("\"qualityProfileId\":0", "\"qualityProfileId\":0,\"tags\":[5,9]")}]", HttpStatusCode.OK, json)

                    "/api/v3/movie" -> {
                        bodies += whisparrJson.parseToJsonElement((req.body as TextContent).text).jsonObject
                        respond("""{"id":7,"title":"Some Scene","foreignId":"uuid-1"}""", HttpStatusCode.Created, json)
                    }

                    else -> error("unexpected ${req.url}")
                }
            }
        val repo = WhisparrRepository(KtorWhisparrApi(WhisparrClients.httpClient("key", engine), "h"), FakeSettings(ruled))
        repo.add("uuid-1", AddMode.REQUEST, listOf("t-jav"))
        repo.add("uuid-1", AddMode.REQUEST, listOf("t-jav"), presetOverride = DEFAULT_PRESET_ID)
        val (byRule, overridden) = bodies
        assertEquals("\"/media/jav\"", byRule["rootFolderPath"].toString())
        assertEquals("6", byRule["qualityProfileId"].toString())
        assertEquals("[5,9,3]", byRule["tags"].toString())
        assertEquals("\"none\"", byRule["addOptions"]!!.jsonObject["monitor"].toString())
        assertEquals("\"/data/scenes\"", overridden["rootFolderPath"].toString())
        assertEquals("[5,9]", overridden["tags"].toString())
    }

    @Test
    fun `create tag posts the label and reads the stored one`() = runTest {
        val engine =
            MockEngine { req ->
                assertEquals("POST /api/v3/tag", "${req.method.value} ${req.url.encodedPath}")
                assertEquals("""{"label":"My Tag"}""", (req.body as TextContent).text)
                respond("""{"id":12,"label":"my tag"}""", HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        assertEquals(WhisparrTag(12, "my tag"), KtorWhisparrApi(WhisparrClients.httpClient("key", engine), "h").createTag("My Tag"))
    }

    @Test
    fun `add, search and grab request bodies over http`() = runTest {
        val sent = mutableListOf<Pair<String, JsonObject?>>()
        val engine =
            MockEngine { req ->
                val body = (req.body as? TextContent)?.text?.let { whisparrJson.parseToJsonElement(it).jsonObject }
                sent += "${req.method.value} ${req.url.encodedPath}" to body
                if (req.url.encodedPath.endsWith("lookup/scene")) assertEquals("stash:uuid-1", req.url.parameters["term"])
                assertEquals("key", req.headers["X-Api-Key"])
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                when (req.url.encodedPath) {
                    "/w/api/v3/lookup/scene" -> respond("[$LOOKUP]", HttpStatusCode.OK, json)
                    "/w/api/v3/movie" -> respond("""{"id":7,"title":"Some Scene","foreignId":"uuid-1"}""", HttpStatusCode.Created, json)
                    "/w/api/v3/command" -> respond("""{"id":42,"name":"MoviesSearch","status":"queued"}""", HttpStatusCode.Created, json)
                    "/w/api/v3/release" -> respond("{}", HttpStatusCode.OK, json)
                    else -> error("unexpected ${req.url}")
                }
            }
        val api = KtorWhisparrApi(WhisparrClients.httpClient("key", engine), "http://h:6969/w")
        val repo = WhisparrRepository(api, FakeSettings(Settings(whisparr = WhisparrDefaults("/data/scenes", 4))))

        val state = repo.add("uuid-1", AddMode.QUEUE)
        assertEquals(PanelState.Searching(WhisparrScene(id = 7, title = "Some Scene", foreignId = "uuid-1"), 42), state)
        assertEquals(false, sent.single { it.first == "POST /w/api/v3/movie" }.second!!["addOptions"]!!.jsonObject["searchForMovie"].toString().toBoolean())
        assertEquals(
            whisparrJson.parseToJsonElement("""{"name":"MoviesSearch","movieIds":[7]}""").jsonObject,
            sent.single { it.first == "POST /w/api/v3/command" }.second,
        )
        repo.grab(Release("g-1", 3, "idx", "t", 1, 1.0, QualityWrap(Named(1, "1080p")), protocol = "torrent", approved = true), 7)
        assertEquals(
            whisparrJson.parseToJsonElement("""{"guid":"g-1","indexerId":3,"movieId":7}""").jsonObject,
            sent.single { it.first == "POST /w/api/v3/release" }.second,
        )
    }

    @Test
    fun `validation error text reaches the panel`() = runTest {
        val engine =
            MockEngine { req ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                when (req.url.encodedPath) {
                    "/api/v3/lookup/scene" -> respond("[$LOOKUP]", HttpStatusCode.OK, json)
                    else -> respond("""[{"propertyName":"","errorMessage":"Studio: [X] has been excluded"}]""", HttpStatusCode.BadRequest, json)
                }
            }
        val repo = WhisparrRepository(KtorWhisparrApi(WhisparrClients.httpClient("key", engine), "h"), FakeSettings(Settings(whisparr = WhisparrDefaults("/d", 1))))
        assertEquals(PanelState.Error("Studio: [X] has been excluded"), repo.add("uuid-1", AddMode.REQUEST))
    }

    @Test
    fun `newEvents cursor`() = runTest {
        val t0 = Instant.parse("2026-11-22T10:00:00Z")
        val history =
            listOf(
                HistoryItem(1, 7, "a", Instant.parse("2026-11-22T10:05:00Z"), "grabbed"),
                HistoryItem(2, 7, "a", Instant.parse("2026-11-22T10:01:00Z"), "movieFileRenamed"),
                HistoryItem(3, 7, "a", Instant.parse("2026-11-22T10:09:00Z"), "downloadFolderImported"),
                HistoryItem(4, 8, "b", t0, "downloadFailed"), // == cursor: already seen
            )
        var askedSince: Instant? = null
        val api =
            object : FakeApi() {
                override suspend fun historySince(date: Instant): List<HistoryItem> {
                    askedSince = date
                    return history
                }
            }
        val settings = FakeSettings(Settings())
        val repo = WhisparrRepository(api, settings, now = { t0 })

        assertEquals(emptyList(), repo.newEvents()) // first run: cursor only
        assertEquals(t0.toEpochMilliseconds(), settings.state.value.historyCursor)

        assertEquals(listOf(HistoryKind.Grabbed, HistoryKind.Imported), repo.newEvents().map { it.kind })
        assertEquals(t0, askedSince)
        assertEquals(Instant.parse("2026-11-22T10:09:00Z").toEpochMilliseconds(), settings.state.value.historyCursor)
    }

    @Test
    fun `queue item maps to a neutral row`() {
        val now = Instant.parse("2026-11-22T10:00:00Z")
        fun state(
            status: String,
            tracked: String? = null,
        ) = queueItem(status, tracked).toRow(now).state
        // failed beats everything, by tracked state or by status
        assertEquals(DownloadState.Failed, state("downloading", "failed"))
        assertEquals(DownloadState.Failed, state("queued", "failedPending"))
        assertEquals(DownloadState.Failed, state("failed"))
        // waiting statuses
        listOf("queued", "paused", "delay", "downloadClientUnavailable").forEach { assertEquals(DownloadState.Queued, state(it, "downloading"), it) }
        // import states count as the downloading group but are told apart
        listOf("importBlocked", "importPending", "importing", "imported").forEach { assertEquals(DownloadState.Importing, state("completed", it), it) }
        // everything else downloads
        assertEquals(DownloadState.Downloading, state("downloading", "downloading"))
        assertEquals(DownloadState.Downloading, state("downloading"))
        assertEquals(DownloadState.Downloading, state("completed", "ignored"))

        // warning from either field
        assertEquals(false, queueItem().toRow(now).warning)
        assertEquals(true, queueItem().copy(trackedDownloadStatus = "warning").toRow(now).warning)
        assertEquals(true, queueItem(status = "warning").toRow(now).warning)

        val row =
            QueueItem(
                9, 7, "raw", 200.0, 50.0, now + 90.seconds, "completed", "importPending", errorMessage = "boom",
                movie = WhisparrScene(7, "Pretty", "fid", stashId = null, titleSlug = "pretty-slug"),
            ).toRow(now)
        assertEquals(
            DownloadRow(9, 7, "fid", "Pretty", 200.0, 50.0, 90, DownloadState.Importing, false, "boom", "Import pending", "/movie/pretty-slug"),
            row,
        )
        assertEquals(0.75, row.progress)
        // no movie: raw title, no ids, stage from status
        val bare = QueueItem(1, null, null, 0.0, 0.0, null, "paused").toRow(now)
        assertEquals(DownloadRow(1, null, null, "", 0.0, 0.0, null, DownloadState.Queued, false, null, "Paused"), bare)
    }

    @Test
    fun `history and live events map to neutral ones`() {
        val at = Instant.parse("2026-11-22T10:00:00Z")
        val movie = WhisparrScene(7, "Pretty", "fid", stashId = "sid")
        assertEquals(HistoryKind.Grabbed, HistoryItem(1, 7, "src", at, "grabbed").toEvent()?.kind)
        assertEquals(HistoryKind.Imported, HistoryItem(1, 7, "src", at, "downloadFolderImported").toEvent()?.kind)
        assertEquals(HistoryKind.Failed, HistoryItem(1, 7, "src", at, "downloadFailed").toEvent()?.kind)
        assertEquals(null, HistoryItem(1, 7, "src", at, "movieFileRenamed").toEvent())
        assertEquals(net.venipa.stashling.core.downloads.HistoryEvent(7, "sid", "Pretty", at, HistoryKind.Grabbed), HistoryItem(1, 7, "src", at, "grabbed", movie).toEvent())
        assertEquals(net.venipa.stashling.core.downloads.HistoryEvent(7, null, "src", at, HistoryKind.Grabbed), HistoryItem(1, 7, "src", at, "grabbed").toEvent())

        assertEquals(LiveEvent.Queue, WhisparrEvent("queue", "sync").toLive())
        assertEquals(LiveEvent.Item(42, "abc"), WhisparrEvent("movie", "updated", id = 42, stashId = "abc").toLive())
        assertEquals(LiveEvent.Item(null, null), WhisparrEvent("moviefile", "updated", id = 3).toLive())
        assertEquals(LiveEvent.SearchDone(7), WhisparrEvent("command", "updated", id = 7, commandName = "MoviesSearch", status = "completed").toLive())
        assertEquals(null, WhisparrEvent("command", "updated", id = 7, status = "started").toLive())
        assertEquals(null, WhisparrEvent("command", "updated", id = 7, status = "queued").toLive())
        assertEquals(null, WhisparrEvent("version").toLive())
        assertEquals(null, WhisparrEvent("queue/status").toLive())
    }

    @Test
    fun `offsetless dotnet dates are utc`() {
        assertEquals(Instant.parse("2026-11-22T10:00:00Z"), parseWhisparrInstant("2026-11-22T10:00:00"))
        assertEquals(Instant.parse("2026-11-22T10:00:00Z"), parseWhisparrInstant("2026-11-22T12:00:00+02:00"))
    }

    private class FakeSettings(
        initial: Settings,
    ) : SettingsStore {
        val state = MutableStateFlow(initial)
        override val settings = state

        override suspend fun update(transform: (Settings) -> Settings) {
            state.value = transform(state.value)
        }
    }

    private open class FakeApi : WhisparrApi {
        override suspend fun status(): SystemStatus = TODO()

        override suspend fun rootFolders(): List<RootFolder> = TODO()

        override suspend fun qualityProfiles(): List<QualityProfile> = TODO()

        override suspend fun tags(): List<WhisparrTag> = TODO()

        override suspend fun createTag(label: String): WhisparrTag = TODO()

        override suspend fun lookupScene(stashId: String): List<SearchResult> = TODO()

        override suspend fun movieByStashId(stashId: String): List<WhisparrScene> = TODO()

        override suspend fun movies(): List<LibraryEntry> = TODO()

        override suspend fun movie(id: Int): WhisparrScene = TODO()

        override suspend fun addMovie(body: JsonObject): WhisparrScene = TODO()

        override suspend fun updateMovie(body: JsonObject): WhisparrScene = TODO()

        override suspend fun setMonitored(
            movieIds: List<Int>,
            monitored: Boolean,
        ): Unit = TODO()

        override suspend fun command(
            name: String,
            movieIds: List<Int>,
        ): CommandRes = TODO()

        override suspend fun command(id: Int): CommandRes = TODO()

        override suspend fun releases(movieId: Int): List<Release> = TODO()

        override suspend fun grab(
            guid: String,
            indexerId: Int,
            movieId: Int,
        ): Unit = TODO()

        override suspend fun queue(movieId: Int?): List<QueueItem> = TODO()

        override suspend fun removeFromQueue(
            id: Int,
            blocklist: Boolean,
        ): Unit = TODO()

        override suspend fun historySince(date: Instant): List<HistoryItem> = TODO()
    }

    private companion object {
        // Shape of GET lookup/scene (Whisparr.Api.V3/Search/SearchResource.cs), trimmed.
        const val LOOKUP =
            """{"id":1,"foreignId":"uuid-1","movie":{"id":0,"title":"Some Scene","foreignId":"uuid-1","stashId":"uuid-1",
            "tpdbId":null,"tmdbId":0,"images":[{"coverType":"screenshot","remoteUrl":"https://x/y.jpg"}],"monitored":false,
            "qualityProfileId":0}}"""
    }
}
