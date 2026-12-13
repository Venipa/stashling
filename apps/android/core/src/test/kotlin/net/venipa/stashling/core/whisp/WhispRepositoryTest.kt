package net.venipa.stashling.core.whisp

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
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.HistoryKind
import net.venipa.stashling.core.whisparr.AddMode
import net.venipa.stashling.core.whisparr.LibraryBadge
import net.venipa.stashling.core.whisparr.PanelState
import net.venipa.stashling.core.whisparr.WhisparrClients
import net.venipa.stashling.core.whisparr.WhisparrError
import net.venipa.stashling.core.whisparr.WhisparrScene
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Error bodies and empty lists are as recorded from whisp-server 0.1.0 (2026-12-13); the rest is built from whisp-contract.
class WhispRepositoryTest {
    private class FakeSettings(
        initial: Settings,
    ) : SettingsStore {
        val state = MutableStateFlow(initial)
        override val settings = state

        override suspend fun update(transform: (Settings) -> Settings) {
            state.value = transform(state.value)
        }
    }

    private class Call(
        val path: String,
        val body: JsonObject,
        val passive: Boolean,
        val key: String?,
    )

    private val now = Instant.parse("2026-12-13T12:00:00Z")

    /** [routes]: path after /api/v1/ to a body, or a list of bodies answered in turn (the last repeats). */
    private fun repo(
        routes: Map<String, Any>,
        settings: Settings = Settings(),
        calls: MutableList<Call> = mutableListOf(),
        status: Map<String, HttpStatusCode> = emptyMap(),
        clock: () -> Instant = { now },
    ): WhispRepository {
        val seen = HashMap<String, Int>()
        val engine =
            MockEngine { req ->
                val path = req.url.encodedPath.removePrefix("/whisp/api/v1/")
                calls += Call(path, whispJson.parseToJsonElement((req.body as TextContent).text).jsonObject, req.headers["x-whisp-passive"] == "1", req.headers["x-api-key"])
                val r = routes[path] ?: error("unexpected $path")
                val body = if (r is List<*>) r[minOf(seen.merge(path, 1, Int::plus)!! - 1, r.size - 1)] as String else r as String
                respond(body, status[path] ?: HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        return WhispRepository(KtorWhispApi(WhisparrClients.httpClient("wsp_key", engine), "http://whisp.lan/whisp"), FakeSettings(settings), clock)
    }

    private fun failing(path: String, code: HttpStatusCode, body: String) = repo(mapOf(path to body), status = mapOf(path to code))

    private val none = """{"rows":[],"redownloadFailed":true}"""

    private fun row(state: String, progress: Double = 0.25, stage: String? = null, message: String? = null, item: Int = 12): String {
        val msg = message?.let { "\"$it\"" }
        val stg = stage?.let { "\"$it\"" }
        return """{"id":3,"itemId":$item,"sceneId":4,"sceneTitle":"Scene A","release":"Scene.A.1080p","qualityName":"WEBRip-1080p","protocol":"usenet","client":"sab","clientId":1,"size":1000,"indexer":"x","state":"$state","stateMessage":$msg,"progress":$progress,"etaS":90,"stage":$stg,"retries":0,"blocklisted":false,"pickedByHand":false,"postImportCategory":null,"grabbedAt":"2026-12-13T11:00:00Z"}"""
    }

    private fun downloads(vararg rows: String) = """{"rows":[${rows.joinToString(",")}],"redownloadFailed":true}"""

    private fun byRef(item: String? = null, content: String? = null) = """{"sceneId":4,"title":"Scene A",${content?.let { "\"content\":\"$it\"," }.orEmpty()}"item":${item ?: "null"}}"""

    private val item = """{"id":12,"libraryId":2,"libraryName":"Western","folder":"A","monitored":true,"qualityProfileId":1,"activeDownload":false}"""
    private val file = """[{"id":1,"relativePath":"a.mkv","part":null,"size":2000,"qualityName":"WEBRip-1080p","releaseGroup":null,"importedAt":"2026-12-13T11:00:00Z","probe":null,"marks":[],"release":null,"anidb":null}]"""

    private fun jobs(vararg j: Pair<Int, String>) = """{"now":"2026-12-13T12:00:00Z","jobs":[${j.joinToString(",") { """{"id":${it.first},"type":"item_search","status":"${it.second}","itemId":12}""" }}],"queued":{},"events":[],"downloads":[]}"""

    @Test
    fun requestShapeAndErrors() = runTest {
        val calls = mutableListOf<Call>()
        val r = repo(mapOf("system/status" to """{"version":"0.1.0"}""", "downloads/list" to none, "userTags/create" to """{"id":1,"name":"x"}"""), calls = calls)
        assertEquals("0.1.0", r.status().version)
        r.queue()
        assertEquals("x", r.createTag("x").label)
        assertEquals(listOf("system/status", "downloads/list", "userTags/create"), calls.map { it.path })
        assertEquals(listOf(false, true, false), calls.map { it.passive }) // only polling reads are passive
        assertEquals(setOf<String?>("wsp_key"), calls.map { it.key }.toSet())
        assertEquals("""{"name":"x"}""", calls[2].body.toString())

        assertIs<WhisparrError.Unauthorized>(assertFailsWith<WhisparrError> { failing("downloads/list", HttpStatusCode.Unauthorized, """{"defined":true,"code":"UNAUTHORIZED","status":401,"message":"sign in first"}""").queue() })
        val notConfigured = """{"defined":true,"code":"NOT_CONFIGURED","status":412,"message":"Add a StashDB API key in Settings → Sources","data":{"provider":"stashdb"}}"""
        assertEquals("Add a StashDB API key in Settings → Sources", assertIs<PanelState.Error>(failing("scenes/byRef", HttpStatusCode.PreconditionFailed, notConfigured).panelState("x")).message)
        // a 403 with a data.code (PIN_LOCKED, …) is not a bad key
        val pin = """{"defined":true,"code":"FORBIDDEN","status":403,"message":"PIN locked","data":{"code":"PIN_LOCKED"}}"""
        assertEquals(403, assertFailsWith<WhisparrError.Http> { failing("downloads/list", HttpStatusCode.Forbidden, pin).queue() }.status)
        assertIs<WhisparrError.Unauthorized>(assertFailsWith<WhisparrError> { failing("downloads/list", HttpStatusCode.Forbidden, """{"code":"FORBIDDEN","status":403,"message":"Not allowed"}""").queue() })
        // a proxy's login page on 200
        assertEquals(200, assertFailsWith<WhisparrError.Http> { repo(mapOf("downloads/list" to "<html>")).queue() }.status)
    }

    @Test
    fun queueStates() = runTest {
        val r = repo(
            mapOf(
                "downloads/list" to downloads(
                    row("downloading"),
                    row("downloading", progress = 0.0, stage = "waiting"),
                    row("downloading", stage = "unpacking"),
                    row("downloading", message = "stalled"),
                    row("completed", progress = 1.0),
                    row("import_blocked", progress = 1.0, message = "runtime off"),
                    row("imported", progress = 1.0),
                    row("failed", message = "par2 failed"),
                ),
                "scenes/list" to """{"rows":[{"id":4,"stashId":"uuid-1","item":{"id":12,"hasFile":false}}],"next":null}""",
            ),
        )
        r.libraryIndex() // teaches item 12 = uuid-1
        val q = r.queue()
        assertEquals(
            listOf(DownloadState.Downloading, DownloadState.Queued, DownloadState.Downloading, DownloadState.Downloading, DownloadState.Importing, DownloadState.Importing, DownloadState.Importing, DownloadState.Failed),
            q.map { it.state },
        )
        assertEquals(listOf(false, false, false, true, false, true, false, false), q.map { it.warning })
        assertEquals("uuid-1", q[0].stashId)
        assertEquals("Scene A", q[0].title)
        assertEquals(750.0, q[0].left)
        assertEquals(0.25, q[0].progress)
        assertEquals(90L, q[0].etaS)
        // Whisp's stage is its own primary line; the pill field stays Whisparr's
        assertEquals("Unpacking", q[2].stageText)
        assertEquals("par2 failed", q[7].message)
        assertNull(q[0].stageText)
        assertEquals(setOf<String?>(null), q.map { it.stage }.toSet())
    }

    @Test
    fun historyKindsAndPaging() = runTest {
        fun h(id: Int, event: String, at: String, item: Int? = 12) = """{"id":$id,"event":"$event","at":"$at","userId":null,"userName":null,"data":{},"marks":[],"sceneId":4,"itemId":${item ?: "null"},"sceneTitle":"Scene A"}"""
        val calls = mutableListOf<Call>()
        val r = repo(
            mapOf(
                "history/list" to listOf(
                    """{"rows":[${h(9, "grabbed", "2026-12-13T11:50:00Z")},${h(8, "imported", "2026-12-13T11:40:00Z")},${h(7, "import_failed", "2026-12-13T11:30:00Z")}],"next":{"v":7,"id":7}}""",
                    """{"rows":[${h(6, "download_failed", "2026-12-13T11:20:00Z")},${h(5, "grabbed", "2026-12-13T10:00:00Z")},${h(4, "grabbed", "2026-12-13T11:10:00Z", item = null)}],"next":{"v":4,"id":4}}""",
                    """{"rows":[],"next":null}""",
                ),
                "scenes/list" to """{"rows":[],"next":null}""", // the cold cache asks the library for the StashDB ids
            ),
            calls = calls,
        )
        val events = r.history(Instant.parse("2026-12-13T11:00:00Z"))
        assertEquals(listOf(HistoryKind.Grabbed, HistoryKind.Imported, HistoryKind.Failed, HistoryKind.Failed), events.map { it.kind })
        assertEquals(12, events[0].itemId)
        assertEquals("Scene A", events[0].title)
        val pages = calls.filter { it.path == "history/list" }
        assertEquals(2, pages.size) // page 2 reached back past since: no third request
        assertEquals("""{"v":7,"id":7}""", pages[1].body["cursor"].toString())
        assertEquals("""["grabbed","imported","import_failed","download_failed"]""", pages[0].body["events"].toString())
    }

    @Test
    fun newEventsAdvancesTheCursor() = runTest {
        val s = FakeSettings(Settings(historyCursor = Instant.parse("2026-12-13T11:35:00Z").toEpochMilliseconds()))
        val page = """{"rows":[{"id":9,"event":"grabbed","at":"2026-12-13T11:50:00Z","itemId":12,"sceneTitle":"A"},{"id":8,"event":"imported","at":"2026-12-13T11:40:00Z","itemId":12,"sceneTitle":"A"},{"id":7,"event":"grabbed","at":"2026-12-13T11:30:00Z","itemId":13,"sceneTitle":"B"}],"next":null}"""
        val engine = MockEngine { respond(page, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val r = WhispRepository(KtorWhispApi(WhisparrClients.httpClient("k", engine), "http://w"), s, { now })
        assertEquals(listOf(HistoryKind.Imported, HistoryKind.Grabbed), r.newEvents().map { it.kind })
        assertEquals(Instant.parse("2026-12-13T11:50:00Z").toEpochMilliseconds(), s.state.value.historyCursor)
        assertEquals(emptyList(), r.newEvents())
    }

    @Test
    fun panelStateOrder() = runTest {
        val base = mapOf("scenes/byRef" to byRef(item), "items/files" to file)
        // not in the library: the add token carries the scene id
        val out = repo(mapOf("scenes/byRef" to byRef())).panelState("uuid-1")
        assertEquals(WhispToken(4, "Scene A"), assertIs<PanelState.NotInLibrary>(out).lookup)
        // queue beats file, and items/files is not read then
        val calls = mutableListOf<Call>()
        val queued = repo(base + ("downloads/list" to downloads(row("downloading"))), calls = calls).panelState("uuid-1")
        assertEquals(0.25, assertIs<PanelState.InQueue>(queued).item.progress)
        assertEquals(listOf("scenes/byRef", "downloads/list"), calls.map { it.path })
        assertIs<PanelState.Failed>(repo(base + ("downloads/list" to downloads(row("failed", message = "x")))).panelState("uuid-1"))
        // a row of another item does not count; the file makes it Downloaded
        val done = assertIs<PanelState.Downloaded>(repo(base + ("downloads/list" to downloads(row("downloading", item = 99)))).panelState("uuid-1"))
        assertEquals(2000, done.scene.sizeOnDisk)
        assertEquals("WEBRip-1080p", done.scene.movieFile?.quality?.quality?.name)
        // no file: Missing, or Searching while the job runs (and only then)
        val empty = base + ("items/files" to "[]") + ("downloads/list" to none)
        assertIs<PanelState.Missing>(repo(empty).panelState("uuid-1"))
        assertEquals(77, assertIs<PanelState.Searching>(repo(empty + ("jobs/activity" to jobs(77 to "running"))).panelState("uuid-1", 77)).commandId)
        assertIs<PanelState.Searching>(repo(empty + ("jobs/activity" to jobs(77 to "queued"))).panelState("uuid-1", 77))
        assertIs<PanelState.Missing>(repo(empty + ("jobs/activity" to jobs(77 to "succeeded"))).panelState("uuid-1", 77))
        assertIs<PanelState.Missing>(repo(empty + ("jobs/activity" to jobs())).panelState("uuid-1", 77)) // aged out of the list
        // a failed download while "Search again" runs is Searching
        val again = base + ("downloads/list" to downloads(row("failed"))) + ("jobs/activity" to jobs(78 to "running"))
        assertIs<PanelState.Searching>(repo(again).panelState("uuid-1", 78))
        // an error is a panel state, not a throw
        assertIs<PanelState.Error>(failing("scenes/byRef", HttpStatusCode.BadGateway, "{}").panelState("uuid-1"))
    }

    private val preset = WhisparrPreset("p", "W", libraryId = 2)
    private val libs = """[{"id":2,"name":"Western","path":"/media/w","content":"western","qualityProfileId":1,"monitorNew":true,"searchOnAdd":false,"namingId":null,"items":0,"recycleBin":false}]"""

    private fun addRoutes(extra: Map<String, Any> = emptyMap()) = mapOf("scenes/byRef" to byRef(), "items/add" to """{"itemId":12}""", "items/search" to """{"queued":1,"jobIds":[77]}""", "libraries/list" to libs, "items/update" to "{}") + extra

    private suspend fun add(settings: Settings, mode: AddMode, calls: MutableList<Call> = mutableListOf()) = repo(addRoutes(), settings, calls).add("uuid-1", mode, presetOverride = "p")

    @Test
    fun addWithoutSearchOrOverridesIsOneWrite() = runTest {
        // a preset with only a library: byRef + the libraries + items/add, no search, no update
        val calls = mutableListOf<Call>()
        val state = add(Settings(presets = listOf(preset)), AddMode.REQUEST, calls)
        assertEquals(listOf("scenes/byRef", "libraries/list", "items/add"), calls.map { it.path })
        assertEquals("""{"sceneId":4,"libraryId":2,"monitored":true,"search":false}""", calls[2].body.toString())
        assertEquals(12, assertIs<PanelState.Missing>(state).scene.id)
    }

    @Test
    fun addAndSearchGivesTheJobId() = runTest {
        val calls = mutableListOf<Call>()
        val state = add(Settings(presets = listOf(preset.copy(monitor = "none"))), AddMode.QUEUE, calls)
        assertEquals(listOf("scenes/byRef", "libraries/list", "items/add", "items/search"), calls.map { it.path })
        assertEquals("false", calls[2].body["monitored"].toString())
        assertEquals("""{"itemIds":[12]}""", calls[3].body.toString())
        assertEquals(77, assertIs<PanelState.Searching>(state).commandId)
    }

    @Test
    fun addOverridesProfileAndTagsBeforeTheSearch() = runTest {
        // profile 5 differs from the library's 1, tags set: items/update, then the search
        val calls = mutableListOf<Call>()
        add(Settings(presets = listOf(preset.copy(qualityProfileId = 5, whisparrTagIds = listOf(3)))), AddMode.QUEUE, calls)
        assertEquals(listOf("scenes/byRef", "libraries/list", "items/add", "items/update", "items/search"), calls.map { it.path })
        assertEquals("""{"itemId":12,"qualityProfileId":5,"tagIds":[3]}""", calls[3].body.toString())
        // the library's own profile and no tags: nothing to update
        val same = mutableListOf<Call>()
        add(Settings(presets = listOf(preset.copy(qualityProfileId = 1))), AddMode.REQUEST, same)
        assertEquals(listOf("scenes/byRef", "libraries/list", "items/add"), same.map { it.path })
        // tags alone: update without a profile
        val tags = mutableListOf<Call>()
        add(Settings(presets = listOf(preset.copy(whisparrTagIds = listOf(3, 4)))), AddMode.REQUEST, tags)
        assertEquals("""{"itemId":12,"tagIds":[3,4]}""", tags.last().body.toString())
    }

    @Test
    fun addNeedsALibraryAndSkipsASceneAlreadyInTheLibrary() = runTest {
        assertIs<PanelState.Error>(repo(addRoutes(), Settings(whisparr = WhisparrDefaults(null, null))).add("uuid-1", AddMode.REQUEST))
        // the Default preset's library rides in Settings.whisparr
        assertIs<PanelState.Missing>(repo(addRoutes(), Settings(whisparr = WhisparrDefaults(null, null, libraryId = 2))).add("uuid-1", AddMode.REQUEST, presetOverride = DEFAULT_PRESET_ID))
        // already added elsewhere: the panel state, no items/add
        val seen = mutableListOf<Call>()
        val r = repo(addRoutes(mapOf("scenes/byRef" to byRef(item), "downloads/list" to none, "items/files" to "[]")), Settings(presets = listOf(preset)), seen)
        assertIs<PanelState.Missing>(r.add("uuid-1", AddMode.QUEUE, presetOverride = "p"))
        assertEquals(false, "items/add" in seen.map { it.path })
    }

    @Test
    fun listsOfferEveryLibraryWesternFirst() = runTest {
        val all = """[{"id":3,"name":"JAV","path":"/j","content":"jav","qualityProfileId":1},{"id":2,"name":"Western","path":"/w","content":"western","qualityProfileId":1},{"id":4,"name":"Anime","path":"/a","content":"hentai","qualityProfileId":1}]"""
        val lists = repo(mapOf("libraries/list" to all, "profiles/list" to """[{"id":1,"name":"Any","cutoffName":"x","upgradeAllowed":true,"libraries":0,"items":0}]""", "userTags/list" to """[{"id":2,"name":"b"},{"id":1,"name":"A"}]""")).lists()
        assertEquals(listOf("Western", "JAV", "Anime"), lists.roots!!.map { it.name })
        assertEquals(listOf(2, 3, 4), lists.roots.map { it.id })
        assertEquals(listOf("Any"), lists.profiles!!.map { it.name })
        assertEquals(listOf("A", "b"), lists.tags!!.map { it.label })
        // a failing list is null, the others still load
        val partial = repo(mapOf("libraries/list" to all, "profiles/list" to "{}", "userTags/list" to "[]"), status = mapOf("profiles/list" to HttpStatusCode.InternalServerError)).lists()
        assertNull(partial.profiles)
        assertEquals(3, partial.roots!!.size)
    }

    @Test
    fun addGoesToALibraryOfTheScenesContent() = runTest {
        val libs3 = """[{"id":2,"name":"Western","path":"/w","content":"western","qualityProfileId":1},{"id":3,"name":"JAV","path":"/j","content":"jav","qualityProfileId":6}]"""
        val s = Settings(presets = listOf(preset.copy(qualityProfileId = 5)))
        fun routes(content: String) = addRoutes(mapOf("scenes/byRef" to byRef(content = content), "libraries/list" to libs3))
        // a JAV scene skips the preset's western library, and its profile override (a JAV library keeps its own)
        val jav = mutableListOf<Call>()
        val added = assertIs<PanelState.Missing>(repo(routes("jav"), s, jav).add("uuid-1", AddMode.REQUEST, presetOverride = "p"))
        assertEquals(listOf("scenes/byRef", "libraries/list", "items/add"), jav.map { it.path })
        assertEquals("3", jav[2].body["libraryId"].toString())
        assertEquals(6, added.scene.qualityProfileId)
        // a western scene keeps the preset's library and override
        val west = mutableListOf<Call>()
        repo(routes("western"), s, west).add("uuid-1", AddMode.REQUEST, presetOverride = "p")
        assertEquals("2", west[2].body["libraryId"].toString())
        assertEquals("items/update", west.last().path)
        // no library of the content: blocked with a message that names it, nothing added
        val none = mutableListOf<Call>()
        val blocked = repo(routes("hentai"), s, none).add("uuid-1", AddMode.REQUEST, presetOverride = "p")
        assertEquals("No hentai library on Whisp: add one in Whisp → Settings → Libraries", assertIs<PanelState.Error>(blocked).message)
        assertEquals(false, "items/add" in none.map { it.path })
        // a preset without a library still adds by content
        assertIs<PanelState.Missing>(repo(routes("jav"), Settings(whisparr = WhisparrDefaults(null, null))).add("uuid-1", AddMode.REQUEST))
    }

    @Test
    fun libraryIndexFollowsTheCursor() = runTest {
        val calls = mutableListOf<Call>()
        val r = repo(
            mapOf(
                "scenes/list" to listOf(
                    """{"rows":[{"id":4,"stashId":"s1","item":{"id":12,"hasFile":true}},{"id":5,"stashId":null,"item":{"id":13,"hasFile":true}}],"next":{"v":"2026","id":5}}""",
                    """{"rows":[{"id":6,"stashId":"s2","item":{"id":14,"hasFile":false}}],"next":null}""",
                ),
            ),
            calls = calls,
        )
        assertEquals(mapOf("s1" to LibraryBadge.DOWNLOADED, "s2" to LibraryBadge.IN_LIBRARY), r.libraryIndex())
        assertEquals("""{"inLibrary":true,"allGenders":true,"limit":100}""", calls[0].body.toString())
        assertEquals("""{"v":"2026","id":5}""", calls[1].body["cursor"].toString())
    }

    @Test
    fun releasesGrabRemoveAndMonitor() = runTest {
        val rel = """{"releases":[{"indexerId":3,"indexer":"nzb","guid":"g1","title":"Scene.A.1080p","size":1500,"publishedAt":"2026-12-13T06:00:00Z","protocol":"usenet","seeders":null,"peers":null,"flags":[],"releaseGroup":null,"revision":null,"qualityName":"WEBRip-1080p","approved":false,"temporary":false,"rejections":[{"spec":"size","outcome":"perm","reason":"too big"}],"formats":[],"score":5,"minScore":0,"upgradeUntilScore":0,"infoUrl":null,"history":null,"marks":[]}],"errors":[],"clients":[]}"""
        val calls = mutableListOf<Call>()
        val r = repo(mapOf("releases/search" to rel, "releases/grab" to """{"downloadId":1,"clientId":1}""", "downloads/remove" to """{"ok":true}""", "items/bulkUpdate" to """{"done":1,"errors":[]}"""), calls = calls)
        val release = r.releases(12).single()
        assertEquals(6.0, release.ageHours)
        assertEquals("WEBRip-1080p", release.quality.quality.name)
        assertEquals(listOf("too big"), release.rejections)
        assertEquals(5, release.customFormatScore)
        r.grab(release, 12)
        r.removeFromQueue(3, blocklist = true)
        r.setMonitored(WhisparrScene(id = 12, title = "", foreignId = ""), false)
        assertEquals("""{"itemId":12,"indexerId":3,"guid":"g1"}""", calls[1].body.toString())
        assertEquals("""{"id":3,"blocklist":true,"client":"remove"}""", calls[2].body.toString())
        assertEquals("""{"itemIds":[12],"monitored":false}""", calls[3].body.toString())
    }

    @Test
    fun searchUsesTheSceneTheAddReturned() = runTest {
        val r = repo(addRoutes(), Settings(presets = listOf(preset)))
        r.add("uuid-1", AddMode.REQUEST, presetOverride = "p")
        val s = assertIs<PanelState.Searching>(r.search(12))
        assertEquals("Scene A", s.scene.title)
        assertEquals(77, s.commandId)
        // nothing queued: no job to follow
        assertIs<PanelState.Missing>(repo(mapOf("scenes/list" to """{"rows":[],"next":null}""", "items/search" to """{"queued":0,"jobIds":[]}""")).search(12))
    }

    private val libraryRows = """{"rows":[{"id":4,"stashId":"s1","title":"Scene A","item":{"id":12,"hasFile":false}},{"id":5,"stashId":"s2","title":"","item":{"id":13,"hasFile":true}}],"next":null}"""

    @Test
    fun coldQueueAndHistoryLearnStashIdsInOnePass() = runTest {
        val calls = mutableListOf<Call>()
        val h = """{"rows":[{"id":9,"event":"grabbed","at":"2026-12-13T11:50:00Z","itemId":13,"sceneTitle":"B"}],"next":null}"""
        val r = repo(mapOf("downloads/list" to downloads(row("downloading", item = 12), row("downloading", item = 14)), "scenes/list" to libraryRows, "history/list" to h), calls = calls)
        val q = r.queue()
        assertEquals(listOf("s1", null), q.map { it.stashId }) // 14 is not in the library
        assertEquals(1, calls.count { it.path == "scenes/list" })
        // item 14 is not asked for again; item 13 was learned by the same pass
        r.queue()
        assertEquals("s2", r.history(Instant.parse("2026-12-13T11:00:00Z")).single().stashId)
        assertEquals(1, calls.count { it.path == "scenes/list" })
    }

    @Test
    fun anUnresolvedItemIsAskedAgainAfterAMinute() = runTest {
        var at = now
        val calls = mutableListOf<Call>()
        val later = libraryRows.replace("]", """,{"id":6,"stashId":"s14","title":"N","item":{"id":14,"hasFile":false}}]""")
        val r = repo(mapOf("downloads/list" to downloads(row("downloading", item = 14)), "scenes/list" to listOf(libraryRows, later)), calls = calls, clock = { at })
        assertEquals(listOf(null), r.queue().map { it.stashId })
        r.queue()
        assertEquals(1, calls.count { it.path == "scenes/list" })
        at = now + 61.seconds
        assertEquals(listOf("s14"), r.queue().map { it.stashId })
    }

    @Test
    fun searchOnAColdCacheNeverHasABlankTitle() = runTest {
        val search = """{"queued":1,"jobIds":[77]}"""
        val r = repo(mapOf("scenes/list" to libraryRows, "items/search" to search))
        assertEquals("Scene A", assertIs<PanelState.Searching>(r.search(12)).scene.title)
        assertEquals("s2", assertIs<PanelState.Searching>(r.search(13)).scene.title) // an empty title falls back to the StashDB id
        assertEquals("#99", assertIs<PanelState.Searching>(r.search(99)).scene.title)
        // the index failing does not stop the search
        val down = repo(mapOf("scenes/list" to "{}", "items/search" to search), status = mapOf("scenes/list" to HttpStatusCode.BadGateway))
        assertEquals("#12", assertIs<PanelState.Searching>(down.search(12)).scene.title)
    }

    @Test
    fun msgJsonReadsAsTextNeverRawJson() = runTest {
        val msg = """{\"key\":\"whisp_server_downloadKept\",\"params\":{\"count\":2}}"""
        val q = repo(mapOf("downloads/list" to downloads(row("imported", message = msg), row("failed", message = "plain text")), "scenes/list" to libraryRows)).queue()
        assertEquals("whisp_server_downloadKept (2)", q[0].message)
        assertEquals("plain text", q[1].message)
    }

    @Test
    fun aPresetWithoutALibraryIsSkippedThenDefaultThenBlocked() = runTest {
        val rule = TagRule("t1", "Tag", "p")
        val bare = preset.copy(libraryId = null)
        val withDefault = Settings(whisparr = WhisparrDefaults(null, null, libraryId = 2), presets = listOf(bare), tagRules = listOf(rule))
        assertEquals(DEFAULT_PRESET_ID, repo(emptyMap(), withDefault).resolvePreset(listOf("t1")).first.id)
        val ok = Settings(whisparr = WhisparrDefaults(null, null), presets = listOf(preset), tagRules = listOf(rule))
        assertEquals("p", repo(emptyMap(), ok).resolvePreset(listOf("t1")).first.id)
        // Default misses too: the add is blocked with a message that names the preset
        val blocked = repo(addRoutes(), withDefault.copy(whisparr = WhisparrDefaults(null, null))).add("uuid-1", AddMode.REQUEST, listOf("t1"))
        assertEquals("Pick a library for preset \"Default\" in Settings → Whisp → Presets", assertIs<PanelState.Error>(blocked).message)
    }

    @Test
    fun pollIntervals() {
        val r = repo(emptyMap())
        assertEquals(10_000L, r.pollMs(true))
        assertEquals(60_000L, r.pollMs(false))
    }
}
