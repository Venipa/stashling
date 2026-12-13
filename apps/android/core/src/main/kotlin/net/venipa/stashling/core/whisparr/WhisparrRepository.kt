package net.venipa.stashling.core.whisparr

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.venipa.stashling.core.data.SettingsStore
import net.venipa.stashling.core.data.TagRule
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.downloads.DownloadRow
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.Downloader
import net.venipa.stashling.core.downloads.DownloaderLists
import net.venipa.stashling.core.downloads.HistoryEvent
import net.venipa.stashling.core.downloads.HistoryKind
import net.venipa.stashling.core.downloads.LiveEvent
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WhisparrRepository(
    private val api: WhisparrApi,
    private val settings: SettingsStore,
    private val now: () -> Instant = { Clock.System.now() },
    signalr: WhisparrLive? = null,
) : Downloader {
    override suspend fun status(): SystemStatus = api.status()

    override suspend fun lists(): DownloaderLists = DownloaderLists(
        roots = list { api.rootFolders().filter { it.accessible } },
        profiles = list { api.qualityProfiles() },
        tags = list { api.tags().sortedBy { it.label.lowercase() } },
    )

    private suspend fun <T> list(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun createTag(label: String): WhisparrTag = api.createTag(label)

    override val live: Flow<LiveEvent> = signalr?.events?.mapNotNull { it.toLive() } ?: emptyFlow()

    override val connected: StateFlow<Boolean> = signalr?.connected ?: MutableStateFlow(false)

    // SignalR alone wasn't reliable: always poll, events only wake the pollers sooner.
    override fun pollMs(active: Boolean): Long = if (active) 3_000L else 10_000L

    /**
     * Library first (`movie?stashId=`), else metadata lookup. Pass the id of a running search
     * ([PanelState.Searching.commandId]) so the panel stays in Searching until the command ends.
     */
    override suspend fun panelState(
        stashId: String,
        searchCommandId: Int?,
    ): PanelState = guard {
        val scene = api.movieByStashId(stashId).firstOrNull()
        if (scene == null) {
            notInLibrary(stashId)
        } else {
            val command = searchCommandId?.let { api.command(it) }
            val queue = api.queue(scene.id)
            derivePanelState(scene, queue, command, grabbedPending = grabbedNotQueued(scene, queue, command), now = now())
        }
    }

    // A finished search that grabbed a release shows up in history at once, but in the queue only after Whisparr's next
    // download-client refresh: without this the panel says "no release" and the user searches twice.
    private suspend fun grabbedNotQueued(
        scene: WhisparrScene,
        queue: List<QueueItem>,
        command: CommandRes?,
    ): Boolean {
        if (command == null || command.status in RUNNING_COMMAND || scene.hasFile == true || queue.any { it.movieId == scene.id }) return false
        val since = (command.queued ?: now() - GRAB_WINDOW) - 5.seconds
        if (now() - since > GRAB_WINDOW) return false
        val grabbed = api.historySince(since).any { it.movieId == scene.id && it.eventType == "grabbed" }
        if (grabbed) runCatching { api.command("RefreshMonitoredDownloads", emptyList()) }
        return grabbed
    }

    /** Badge per StashDB scene id for list tiles: downloaded (has file) > in library (wanted). Throws WhisparrError. */
    override suspend fun libraryIndex(): Map<String, LibraryBadge> = run {
        // DOWNLOADING is overlaid from the queue by the caller (polled far more often than this full library call).
        // Index under both ids: StashDB tiles carry the StashDB UUID, which Whisparr stores as stashId and/or foreignId.
        api.movies().flatMap { m ->
            val badge = when {
                m.hasFile == true -> LibraryBadge.DOWNLOADED
                else -> LibraryBadge.IN_LIBRARY
            }
            listOfNotNull(m.stashId, m.foreignId).distinct().map { it to badge }
        }.toMap()
    }

    /** The preset an add of a scene with these StashDB tag ids uses, and the rule that picked it (null = Default). */
    override suspend fun resolvePreset(sceneTagIds: Collection<String>): Pair<WhisparrPreset, TagRule?> = settings.settings.first().resolvePreset(sceneTagIds)

    /** Adds with the preset resolved from [sceneTagIds], or [presetOverride] (a preset id) for this add only. */
    override suspend fun add(
        stashId: String,
        mode: AddMode,
        sceneTagIds: Collection<String>,
        presetOverride: String?,
    ): PanelState = guard {
        val s = settings.settings.first()
        val preset = presetOverride?.let { id -> s.allPresets.firstOrNull { it.id == id } } ?: s.resolvePreset(sceneTagIds).first
        if (preset.rootFolder == null || preset.qualityProfileId == null) {
            return@guard PanelState.Error("Choose a root folder and quality profile for preset \"${preset.name}\" in Settings → Whisparr → Presets")
        }
        val lookup =
            api.lookupScene(stashId).firstNotNullOfOrNull { it.movie }
                ?: return@guard PanelState.Error("Whisparr can't find this scene in its metadata")
        if ((lookup["id"]?.jsonPrimitive?.intOrNull ?: 0) > 0) return@guard panelState(stashId) // already added elsewhere
        val scene = api.addMovie(addMovieBody(lookup, preset))
        // Search is a separate command (not addOptions.searchForMovie) so the panel gets a command id to follow.
        if (mode == AddMode.QUEUE) searching(scene) else PanelState.Missing(scene)
    }

    override suspend fun search(movieId: Int): PanelState = guard { searching(api.movie(movieId)) }

    override suspend fun releases(movieId: Int): List<Release> = api.releases(movieId)

    override suspend fun grab(
        release: Release,
        movieId: Int,
    ) = api.grab(release.guid, release.indexerId, movieId)

    override suspend fun setMonitored(
        scene: WhisparrScene,
        on: Boolean,
    ) = api.setMonitored(listOf(scene.id), on)

    override suspend fun queue(): List<DownloadRow> = api.queue().map { it.toRow(now()) }

    /** Removes from the download client too; [blocklist] = never grab this release again (Whisparr then searches anew). */
    override suspend fun removeFromQueue(
        id: Int,
        blocklist: Boolean,
    ) = api.removeFromQueue(id, blocklist)

    override suspend fun history(since: Instant): List<HistoryEvent> = api.historySince(since).mapNotNull { it.toEvent() }

    /**
     * Grabbed / imported / failed events since the stored cursor, oldest first; advances the cursor.
     * First run only sets the cursor to now (no backlog of old notifications).
     */
    override suspend fun newEvents(): List<HistoryEvent> {
        val cursorMs = settings.settings.first().historyCursor
        if (cursorMs == null) {
            val start = now().toEpochMilliseconds()
            settings.update { it.copy(historyCursor = start) }
            return emptyList()
        }
        val events =
            api
                .historySince(Instant.fromEpochMilliseconds(cursorMs))
                .mapNotNull { it.toEvent() }
                .filter { it.at.toEpochMilliseconds() > cursorMs }
                .sortedBy { it.at }
        events.lastOrNull()?.let { last -> settings.update { it.copy(historyCursor = last.at.toEpochMilliseconds()) } }
        return events
    }

    private suspend fun notInLibrary(stashId: String): PanelState {
        val lookup =
            api.lookupScene(stashId).firstNotNullOfOrNull { it.movie }
                ?: return PanelState.Error("Whisparr can't find this scene in its metadata")
        return PanelState.NotInLibrary(WhisparrLookup(lookup), excluded = lookup["isExcluded"]?.jsonPrimitive?.booleanOrNull == true)
    }

    private suspend fun searching(scene: WhisparrScene): PanelState = PanelState.Searching(scene, api.command(SEARCH_COMMAND, listOf(scene.id)).id)

    private suspend inline fun guard(block: () -> PanelState): PanelState = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WhisparrError) {
        PanelState.Error(e.message ?: "Whisparr error")
    }

    companion object {
        const val SEARCH_COMMAND = "MoviesSearch"
    }
}

private val FAILED_STATES = setOf("failed", "failedPending")
private val RUNNING_COMMAND = setOf("queued", "started")
private val GRAB_WINDOW = 3.minutes

// Whisparr's queue `status` values that mean "not downloading yet".
private val WAITING = setOf("queued", "paused", "delay", "downloadClientUnavailable")
private val IMPORTING = setOf("importBlocked", "importPending", "importing", "imported")

private fun QueueItem.isFailed() = trackedDownloadState in FAILED_STATES || status == "failed"

internal fun QueueItem.toRow(now: Instant): DownloadRow = DownloadRow(
    id = id,
    itemId = movieId,
    stashId = movie?.let { it.stashId ?: it.foreignId },
    title = movie?.title ?: title.orEmpty(),
    size = size,
    left = sizeleft,
    etaS = estimatedCompletionTime?.let { (it - now).inWholeSeconds },
    state =
    when {
        isFailed() -> DownloadState.Failed
        status in WAITING -> DownloadState.Queued
        trackedDownloadState in IMPORTING -> DownloadState.Importing
        else -> DownloadState.Downloading
    },
    warning = trackedDownloadStatus == "warning" || status == "warning",
    message = errorMessage,
    // Whisparr's own queue words ("importPending" → "Import pending").
    stage = (trackedDownloadState?.takeIf { it != "downloading" } ?: status).replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase().replaceFirstChar { it.uppercase() },
    webPath = movie?.titleSlug?.let { "/movie/$it" },
)

/** Only the events people are told about; everything else (renames, deletes, …) is null. */
internal fun HistoryItem.toEvent(): HistoryEvent? {
    val kind =
        when (eventType) {
            "grabbed" -> HistoryKind.Grabbed
            "downloadFolderImported" -> HistoryKind.Imported
            "downloadFailed" -> HistoryKind.Failed
            else -> return null
        }
    return HistoryEvent(movieId, movie?.let { it.stashId ?: it.foreignId }, movie?.title ?: sourceTitle, date, kind)
}

internal fun WhisparrEvent.toLive(): LiveEvent? = when (name) {
    "queue" -> LiveEvent.Queue

    "movie" -> LiveEvent.Item(id, stashId)

    // The id of a file event is the file's, not the scene's.
    "moviefile" -> LiveEvent.Item(null, null)

    "command" -> if (id != null && status !in RUNNING_COMMAND) LiveEvent.SearchDone(id) else null

    else -> null
}

/**
 * Queue beats file (an upgrade can be downloading while a file exists); failed queue items are their own state,
 * except while a "Search again" runs: Whisparr keeps the failed item queued until the new grab replaces it.
 */
internal fun derivePanelState(
    scene: WhisparrScene,
    queue: List<QueueItem>,
    searchCommand: CommandRes?,
    grabbedPending: Boolean = false,
    now: Instant = Clock.System.now(),
): PanelState {
    val item = queue.firstOrNull { it.movieId == scene.id }
    val running = searchCommand?.takeIf { it.status in RUNNING_COMMAND }
    return when {
        item != null && item.isFailed() ->
            if (running != null) PanelState.Searching(scene, running.id) else PanelState.Failed(scene, item.errorMessage)

        item != null -> PanelState.InQueue(scene, item.toRow(now))

        scene.hasFile == true -> PanelState.Downloaded(scene)

        running != null -> PanelState.Searching(scene, running.id)

        // Grabbed but not yet in the queue: keep following the search (active polling) instead of "no release".
        grabbedPending && searchCommand != null -> PanelState.Searching(scene, searchCommand.id)

        else -> PanelState.Missing(scene)
    }
}

/** Same shape the Whisparr web UI posts (frontend/src/Utilities/Movie/getNewMovie.js): lookup result + overrides, id 0; tags = lookup's + the preset's. */
internal fun addMovieBody(
    lookup: JsonObject,
    preset: WhisparrPreset,
): JsonObject = JsonObject(
    lookup +
        mapOf(
            "id" to JsonPrimitive(0),
            "monitored" to JsonPrimitive(true),
            "qualityProfileId" to JsonPrimitive(requireNotNull(preset.qualityProfileId)),
            "rootFolderPath" to JsonPrimitive(requireNotNull(preset.rootFolder)),
            "tags" to JsonArray(((lookup["tags"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull } + preset.whisparrTagIds).distinct().map(::JsonPrimitive)),
            "addOptions" to
                buildJsonObject {
                    put("monitor", preset.monitor)
                    put("searchForMovie", false)
                },
        ),
)

enum class LibraryBadge { IN_LIBRARY, DOWNLOADING, DOWNLOADED }
