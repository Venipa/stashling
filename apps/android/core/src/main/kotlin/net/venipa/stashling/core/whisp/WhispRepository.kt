package net.venipa.stashling.core.whisp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonObject
import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.core.data.SettingsStore
import net.venipa.stashling.core.data.TagRule
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.data.usableOn
import net.venipa.stashling.core.downloads.AddToken
import net.venipa.stashling.core.downloads.DownloadRow
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.Downloader
import net.venipa.stashling.core.downloads.DownloaderLists
import net.venipa.stashling.core.downloads.HistoryEvent
import net.venipa.stashling.core.downloads.HistoryKind
import net.venipa.stashling.core.downloads.LiveEvent
import net.venipa.stashling.core.whisparr.AddMode
import net.venipa.stashling.core.whisparr.LibraryBadge
import net.venipa.stashling.core.whisparr.MovieFile
import net.venipa.stashling.core.whisparr.Named
import net.venipa.stashling.core.whisparr.PanelState
import net.venipa.stashling.core.whisparr.QualityProfile
import net.venipa.stashling.core.whisparr.QualityWrap
import net.venipa.stashling.core.whisparr.Release
import net.venipa.stashling.core.whisparr.RootFolder
import net.venipa.stashling.core.whisparr.SystemStatus
import net.venipa.stashling.core.whisparr.WhisparrError
import net.venipa.stashling.core.whisparr.WhisparrScene
import net.venipa.stashling.core.whisparr.WhisparrTag
import net.venipa.stashling.core.whisparr.parseWhisparrInstant
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Whisp: what an add needs from byRef; the library comes from the preset. */
data class WhispToken(
    val sceneId: Int,
    val title: String,
) : AddToken

class WhispRepository(
    private val api: KtorWhispApi,
    private val settings: SettingsStore,
    private val now: () -> Instant = { Clock.System.now() },
    live: WhispLive? = null,
) : Downloader {
    // Whisp's queue and history rows carry no StashDB id; learned from byRef and the library index.
    private val stashByItem = ConcurrentHashMap<Int, String>()

    // search(itemId) needs a scene for the Searching state; the panel has always read it just before.
    private val scenes = ConcurrentHashMap<Int, WhisparrScene>()

    // Items the library index could not name, with when; asked again after a minute (the scene may have been added since).
    private val unresolved = ConcurrentHashMap<Int, Instant>()

    override suspend fun status(): SystemStatus = api.status()

    // Every library (JAV and hentai too), western first: an add goes to a library of the scene's content.
    override suspend fun lists(): DownloaderLists = DownloaderLists(
        roots = list { api.libraries().sortedBy { it.content != "western" }.map { RootFolder(it.id, it.path, accessible = true, name = it.name, qualityProfileId = it.qualityProfileId) } },
        profiles = list { api.profiles().map { QualityProfile(it.id, it.name) } },
        tags = list { api.userTags().map { WhisparrTag(it.id, it.name) }.sortedBy { it.label.lowercase() } },
    )

    private suspend fun <T> list(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun createTag(label: String): WhisparrTag = api.createTag(label).let { WhisparrTag(it.id, it.name) }

    override val live: Flow<LiveEvent> = live?.events?.mapNotNull { it.toLive() } ?: emptyFlow()

    override val connected: StateFlow<Boolean> = live?.connected ?: MutableStateFlow(false)

    // The server refreshes downloads every 10 s while one is active, every 60 s otherwise.
    override fun pollMs(active: Boolean): Long = if (active) 10_000L else 60_000L

    /** [searchCommandId] = a job id of [PanelState.Searching.commandId]; the panel stays in Searching until that job ends. */
    override suspend fun panelState(
        stashId: String,
        searchCommandId: Int?,
    ): PanelState = guard {
        val byRef = api.byRef(stashId)
        val item = byRef.item ?: return@guard PanelState.NotInLibrary(WhispToken(byRef.sceneId, byRef.title), excluded = false)
        stashByItem[item.id] = stashId
        val rows = api.downloads().map { it.toRow(stashByItem) }
        val queued = rows.firstOrNull { it.itemId == item.id }
        // Queue beats file, so the files are read only when nothing is queued.
        val files = if (queued == null) api.files(item.id) else emptyList()
        val scene =
            WhisparrScene(
                id = item.id,
                title = byRef.title,
                foreignId = stashId,
                stashId = stashId,
                monitored = item.monitored,
                hasFile = files.isNotEmpty(),
                sizeOnDisk = files.sumOf { it.size }.toLong(),
                movieFile = files.firstOrNull()?.let { MovieFile(it.size.toLong(), QualityWrap(Named(0, it.qualityName))) },
                qualityProfileId = item.qualityProfileId,
            ).also { scenes[item.id] = it }
        // A job that left the activity list is over.
        val running = searchCommandId?.takeIf { id -> api.activity().jobs.any { it.id == id && it.status in RUNNING_JOB } }
        derivePanel(scene, rows, running)
    }

    override suspend fun libraryIndex(): Map<String, LibraryBadge> {
        val index = HashMap<String, LibraryBadge>()
        var cursor: JsonObject? = null
        do {
            val page = api.libraryScenes(cursor)
            for (row in page.rows) {
                val stashId = row.stashId ?: continue
                val item = row.item ?: continue
                stashByItem[item.id] = stashId
                scenes.putIfAbsent(item.id, WhisparrScene(id = item.id, title = row.title.ifBlank { stashId }, foreignId = stashId, stashId = stashId, hasFile = item.hasFile))
                index[stashId] = if (item.hasFile) LibraryBadge.DOWNLOADED else LibraryBadge.IN_LIBRARY
            }
            cursor = page.next
        } while (cursor != null)
        return index
    }

    override suspend fun resolvePreset(sceneTagIds: Collection<String>): Pair<WhisparrPreset, TagRule?> = settings.settings.first().resolvePreset(sceneTagIds, HAS_LIBRARY)

    override suspend fun add(
        stashId: String,
        mode: AddMode,
        sceneTagIds: Collection<String>,
        presetOverride: String?,
    ): PanelState = guard {
        val s = settings.settings.first()
        val preset = presetOverride?.let { id -> s.allPresets.firstOrNull { it.id == id } } ?: s.resolvePreset(sceneTagIds, HAS_LIBRARY).first
        val byRef = api.byRef(stashId)
        if (byRef.item != null) return@guard panelState(stashId) // already added elsewhere
        val libraries = api.libraries()
        // Whisp refuses a library of another content: the preset's library when it holds the scene's content, else the first one that does.
        val content = byRef.content
        val library =
            libraries.firstOrNull { it.id == preset.libraryId && (content == null || it.content == content) }
                ?: content?.let { c -> libraries.firstOrNull { it.content == c } }
                ?: return@guard PanelState.Error(
                    if (content == null) "Pick a library for preset \"${preset.name}\" in Settings → Whisp → Presets" else "No $content library on Whisp: add one in Whisp → Settings → Libraries",
                )
        val monitored = preset.monitor != "none"
        val itemId = api.addItem(byRef.sceneId, library.id, monitored)
        // The library's profile is the default: an override (or tags) is a second call. Before the search, so it searches with it.
        // The preset's profile only on the preset's own library: a JAV or hentai library keeps its own.
        val libraryProfile = library.qualityProfileId
        val profile = preset.qualityProfileId?.takeIf { library.id == preset.libraryId && it != libraryProfile }
        if (profile != null || preset.whisparrTagIds.isNotEmpty()) api.updateItem(itemId, profile, preset.whisparrTagIds.ifEmpty { null })
        val scene =
            WhisparrScene(
                id = itemId,
                title = byRef.title,
                foreignId = stashId,
                stashId = stashId,
                monitored = monitored,
                qualityProfileId = profile ?: libraryProfile,
            ).also {
                stashByItem[itemId] = stashId
                scenes[itemId] = it
            }
        if (mode == AddMode.QUEUE) searching(scene) else PanelState.Missing(scene)
    }

    override suspend fun search(movieId: Int): PanelState = guard {
        // Cold cache (a search from the queue): one index pass fills the scene, so the title is never blank.
        if (!scenes.containsKey(movieId)) indexQuietly()
        searching(scenes[movieId] ?: WhisparrScene(id = movieId, title = "#$movieId", foreignId = ""))
    }

    private suspend fun searching(scene: WhisparrScene): PanelState {
        val job = api.search(listOf(scene.id)).jobIds.firstOrNull() ?: return PanelState.Missing(scene) // nothing queued: nothing to follow
        return PanelState.Searching(scene, job)
    }

    override suspend fun releases(movieId: Int): List<Release> = api.releases(movieId).map { it.toRelease(now()) }

    override suspend fun grab(
        release: Release,
        movieId: Int,
    ) = api.grab(movieId, release.indexerId, release.guid)

    override suspend fun setMonitored(
        scene: WhisparrScene,
        on: Boolean,
    ) = api.setMonitored(listOf(scene.id), on)

    override suspend fun queue(): List<DownloadRow> {
        val rows = api.downloads()
        learn(rows.map { it.itemId })
        return rows.map { it.toRow(stashByItem) }
    }

    // Queue and history rows carry no StashDB id, and scenes/list has no item filter: one index pass names every id the cache
    // lacks, so the DOWNLOADING overlay and notification links work on a cold start.
    private suspend fun learn(itemIds: Collection<Int?>) {
        val missing = itemIds.filterNotNull().filter { !stashByItem.containsKey(it) && unresolved[it]?.let { at -> now() - at < 60.seconds } != true }
        if (missing.isEmpty()) return
        if (indexQuietly()) missing.filter { !stashByItem.containsKey(it) }.forEach { unresolved[it] = now() }
    }

    // The rows still show without it; only the deep link (or the title) waits for the next read.
    private suspend fun indexQuietly(): Boolean = try {
        libraryIndex()
        true
    } catch (e: WhisparrError) {
        false
    }

    override suspend fun removeFromQueue(
        id: Int,
        blocklist: Boolean,
    ) = api.removeDownload(id, blocklist)

    /** Newest first; stops at the first page that reaches back past [since]. */
    override suspend fun history(since: Instant): List<HistoryEvent> {
        val events = ArrayList<HistoryEvent>()
        var cursor: JsonObject? = null
        var pages = 0
        do {
            val page = api.history(cursor)
            var older = false
            for (row in page.rows) {
                val at = parseWhisparrInstant(row.at)
                if (at < since) older = true else row.toEvent(at, stashByItem)?.let(events::add)
            }
            cursor = page.next.takeUnless { older }
        } while (cursor != null && ++pages < MAX_HISTORY_PAGES)
        learn(events.map { it.itemId })
        return events.map { if (it.stashId == null) it.copy(stashId = stashByItem[it.itemId]) else it }
    }

    /** As Whisparr's: first run only sets the cursor to now (no backlog of old notifications). */
    override suspend fun newEvents(): List<HistoryEvent> {
        val cursorMs = settings.settings.first().historyCursor
        if (cursorMs == null) {
            val start = now().toEpochMilliseconds()
            settings.update { it.copy(historyCursor = start) }
            return emptyList()
        }
        val events =
            history(Instant.fromEpochMilliseconds(cursorMs))
                .filter { it.at.toEpochMilliseconds() > cursorMs }
                .sortedBy { it.at }
        events.lastOrNull()?.let { last -> settings.update { it.copy(historyCursor = last.at.toEpochMilliseconds()) } }
        return events
    }

    private suspend inline fun guard(block: () -> PanelState): PanelState = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WhisparrError) {
        PanelState.Error(e.message ?: "Whisp error")
    }

    private companion object {
        const val MAX_HISTORY_PAGES = 50

        val HAS_LIBRARY: (WhisparrPreset) -> Boolean = { it.usableOn(Backend.WHISP) }
    }
}

private val RUNNING_JOB = setOf("queued", "running")

/**
 * Whisp's queue states (labels as in whisp-web's Activity): downloading + stage "waiting" is the client holding it (Queued);
 * completed and imported (some videos kept for a manual import) are waiting for the import; import_blocked is an attention
 * state, not a failure (whisp-web styles it as a warning, and Whisparr's importBlocked is Importing too), so Importing + warning.
 */
internal fun WhispQueueRow.toRow(stashByItem: Map<Int, String>): DownloadRow = DownloadRow(
    id = id,
    itemId = itemId,
    stashId = itemId?.let(stashByItem::get),
    title = sceneTitle ?: release,
    size = size,
    left = size * (1 - progress),
    etaS = etaS,
    state =
    when (state) {
        "failed" -> DownloadState.Failed
        "completed", "import_blocked", "imported" -> DownloadState.Importing
        else -> if (stage == "waiting") DownloadState.Queued else DownloadState.Downloading
    },
    warning = state == "import_blocked" || (state == "downloading" && stateMessage != null),
    message = stateMessage?.let(::whispReason),
    stage = null,
    stageText = stage?.replaceFirstChar { it.uppercase() },
)

/** Only the events people are told about; Whisp's import_failed and download_failed are both failures. */
internal fun WhispHistoryRow.toEvent(
    at: Instant,
    stashByItem: Map<Int, String>,
): HistoryEvent? {
    val kind =
        when (event) {
            "grabbed" -> HistoryKind.Grabbed
            "imported" -> HistoryKind.Imported
            "import_failed", "download_failed" -> HistoryKind.Failed
            else -> return null
        }
    val id = itemId ?: return null
    return HistoryEvent(id, stashByItem[id], sceneTitle, at, kind)
}

internal fun WhispRelease.toRelease(now: Instant): Release = Release(
    guid = guid,
    indexerId = indexerId,
    indexer = indexer,
    title = title,
    size = size.toLong(),
    ageHours = publishedAt?.let { (now - parseWhisparrInstant(it)).inWholeMinutes / 60.0 } ?: 0.0,
    quality = QualityWrap(Named(0, qualityName)),
    seeders = seeders,
    protocol = protocol,
    approved = approved,
    rejections = rejections.map { whispReason(it.reason) },
    customFormatScore = score,
)

internal fun WhispEvent.toLive(): LiveEvent? = when {
    type.startsWith("download.") -> LiveEvent.Queue
    type.startsWith("item.") -> LiveEvent.Item(itemId, null)
    type.startsWith("file.") -> LiveEvent.Item(itemId, null)
    (type == "job.succeeded" || type == "job.failed" || type == "job.cancelled") && jobId != null -> LiveEvent.SearchDone(jobId)
    else -> null
}

/** Same order as Whisparr's: queue beats file; a failed row is its own state unless a "Search again" runs. */
internal fun derivePanel(
    scene: WhisparrScene,
    rows: List<DownloadRow>,
    runningJob: Int?,
): PanelState {
    val row = rows.firstOrNull { it.itemId == scene.id }
    return when {
        row != null && row.state == DownloadState.Failed -> if (runningJob != null) PanelState.Searching(scene, runningJob) else PanelState.Failed(scene, row.message)
        row != null -> PanelState.InQueue(scene, row)
        scene.hasFile == true -> PanelState.Downloaded(scene)
        runningJob != null -> PanelState.Searching(scene, runningJob)
        else -> PanelState.Missing(scene)
    }
}
