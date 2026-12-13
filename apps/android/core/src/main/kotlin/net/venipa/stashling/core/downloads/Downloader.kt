package net.venipa.stashling.core.downloads

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.core.data.SettingsStore
import net.venipa.stashling.core.data.TagRule
import net.venipa.stashling.core.data.WhisparrAccount
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.whisp.KtorWhispApi
import net.venipa.stashling.core.whisp.WhispLive
import net.venipa.stashling.core.whisp.WhispRepository
import net.venipa.stashling.core.whisparr.AddMode
import net.venipa.stashling.core.whisparr.LibraryBadge
import net.venipa.stashling.core.whisparr.PanelState
import net.venipa.stashling.core.whisparr.QualityProfile
import net.venipa.stashling.core.whisparr.Release
import net.venipa.stashling.core.whisparr.RootFolder
import net.venipa.stashling.core.whisparr.SystemStatus
import net.venipa.stashling.core.whisparr.WhisparrClients
import net.venipa.stashling.core.whisparr.WhisparrLive
import net.venipa.stashling.core.whisparr.WhisparrRepository
import net.venipa.stashling.core.whisparr.WhisparrScene
import net.venipa.stashling.core.whisparr.WhisparrTag
import kotlin.time.Instant

/** The downloads server the app talks to (Whisparr today). Errors are thrown as WhisparrError. */
interface Downloader {
    /** For About: the server version. */
    suspend fun status(): SystemStatus

    /** Never throws (but cancellation): a list that could not be loaded is null. */
    suspend fun lists(): DownloaderLists

    suspend fun createTag(label: String): WhisparrTag

    suspend fun panelState(
        stashId: String,
        searchCommandId: Int? = null,
    ): PanelState

    suspend fun libraryIndex(): Map<String, LibraryBadge>

    suspend fun resolvePreset(sceneTagIds: Collection<String>): Pair<WhisparrPreset, TagRule?>

    suspend fun add(
        stashId: String,
        mode: AddMode,
        sceneTagIds: Collection<String> = emptyList(),
        presetOverride: String? = null,
    ): PanelState

    suspend fun search(movieId: Int): PanelState

    suspend fun releases(movieId: Int): List<Release>

    suspend fun grab(
        release: Release,
        movieId: Int,
    )

    suspend fun setMonitored(
        scene: WhisparrScene,
        on: Boolean,
    )

    suspend fun queue(): List<DownloadRow>

    suspend fun removeFromQueue(
        id: Int,
        blocklist: Boolean,
    )

    /** Grabbed / imported / failed events since [since]. */
    suspend fun history(since: Instant): List<HistoryEvent>

    /** Events since the stored cursor, oldest first; advances the cursor. */
    suspend fun newEvents(): List<HistoryEvent>

    /** Server push while collected. */
    val live: Flow<LiveEvent>
    val connected: StateFlow<Boolean>

    /** How often the pollers refresh: [active] = something is searching or downloading. */
    fun pollMs(active: Boolean): Long
}

/** Null = that list failed to load. */
class DownloaderLists(
    val roots: List<RootFolder>?,
    val profiles: List<QualityProfile>?,
    val tags: List<WhisparrTag>?,
)

object Downloaders {
    fun create(
        account: WhisparrAccount,
        settings: SettingsStore,
    ): Downloader = when (account.kind) {
        Backend.WHISPARR -> WhisparrRepository(WhisparrClients.create(account), settings, signalr = WhisparrLive(account))

        Backend.WHISP ->
            WhispRepository(
                KtorWhispApi(WhisparrClients.httpClient(account.apiKey, WhisparrClients.engine(account.ignoreCertErrors)), account.baseUrl),
                settings,
                live = WhispLive(account),
            )
    }
}

enum class DownloadState { Queued, Downloading, Importing, Failed }

data class DownloadRow(
    val id: Int,
    val itemId: Int?,
    val stashId: String?,
    val title: String,
    val size: Double,
    val left: Double,
    /** Seconds until done, as of when the row was read. */
    val etaS: Long?,
    val state: DownloadState,
    val warning: Boolean,
    val message: String?,
    /** The pill word: Whisparr's own queue words ("Import pending"); null on Whisp (the pill then reads the state). */
    val stage: String?,
    /** Server-relative page of the item for "open in …" (Whisparr: /movie/slug). */
    val webPath: String? = null,
    /** Whisp's stage text ("Unpacking"), shown as its own primary line; Whisparr has none. */
    val stageText: String? = null,
) {
    val progress: Double get() = if (size > 0) 1 - left / size else 0.0
}

enum class HistoryKind { Grabbed, Imported, Failed }

data class HistoryEvent(
    val itemId: Int,
    val stashId: String?,
    val title: String,
    val at: Instant,
    val kind: HistoryKind,
)

sealed interface LiveEvent {
    data object Queue : LiveEvent

    /** [id] and [stashId] are null when the event names no scene (a file event). */
    data class Item(
        val id: Int?,
        val stashId: String?,
    ) : LiveEvent

    data class SearchDone(
        val id: Int,
    ) : LiveEvent
}

/** What an add needs from the lookup that found a scene; opaque to the app. */
interface AddToken
