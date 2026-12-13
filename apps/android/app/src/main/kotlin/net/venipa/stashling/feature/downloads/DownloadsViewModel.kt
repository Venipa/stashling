package net.venipa.stashling.feature.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.venipa.stashling.AppContainer
import net.venipa.stashling.core.downloads.DownloadRow
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.Downloader
import net.venipa.stashling.core.downloads.HistoryEvent
import net.venipa.stashling.core.downloads.HistoryKind
import net.venipa.stashling.core.downloads.LiveEvent
import net.venipa.stashling.core.whisparr.WhisparrError
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** Downloads list: queue and recent history merged into status groups, newest history first. */
data class DownloadSections(
    val downloading: List<DownloadRow> = emptyList(),
    val queued: List<DownloadRow> = emptyList(),
    val failed: List<DownloadRow> = emptyList(),
    /** Failures that already left the queue (the server removes failed downloads), unless the scene was imported or queued again since. */
    val failedHistory: List<HistoryEvent> = emptyList(),
    val imported: List<HistoryEvent> = emptyList(),
) {
    /** Overall progress of [downloading], 0..1. */
    val progress: Double get() = downloading.sumOf { it.size }.let { total -> if (total > 0) 1 - downloading.sumOf { it.left } / total else 0.0 }
}

fun downloadSections(
    queue: List<DownloadRow>,
    history: List<HistoryEvent>,
): DownloadSections {
    val (failed, rest) = queue.partition { it.state == DownloadState.Failed }
    val queuedIds = queue.mapNotNull { it.itemId }.toSet()
    // history is newest first: a failure counts only if no import of the same scene came after it.
    val failedHistory =
        history.filterIndexed { i, h ->
            h.kind == HistoryKind.Failed && h.itemId !in queuedIds && history.take(i).none { it.itemId == h.itemId && it.kind == HistoryKind.Imported }
        }
    return DownloadSections(
        downloading = rest.filter { it.state != DownloadState.Queued },
        queued = rest.filter { it.state == DownloadState.Queued },
        failed = failed,
        failedHistory = failedHistory.distinctBy { it.itemId },
        // one row per scene: Whisp logs an import per file, two parts can share the same millisecond (the list key)
        imported = history.filter { it.kind == HistoryKind.Imported }.distinctBy { it.itemId },
    )
}

/** [items] null = first load still running. */
data class ListUi<T>(
    val items: List<T>? = null,
    val error: String? = null,
)

class DownloadsViewModel(
    private val container: AppContainer,
) : ViewModel() {
    /** Library segment (0 Saved, 1 Downloads): here so the downloads pill on any tab can open Downloads. */
    val librarySegment = MutableStateFlow(0)

    private val _queue = MutableStateFlow(ListUi<DownloadRow>())
    val queue: StateFlow<ListUi<DownloadRow>> = _queue.asStateFlow()

    private val _history = MutableStateFlow(ListUi<HistoryEvent>())
    val history: StateFlow<ListUi<HistoryEvent>> = _history.asStateFlow()

    val sections: StateFlow<DownloadSections> =
        combine(_queue, _history) { q, h -> downloadSections(q.items.orEmpty(), h.items.orEmpty()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, DownloadSections())

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** Pull to refresh = poll now. */
    fun refresh() {
        val repo = container.downloader.value ?: return
        viewModelScope.launch {
            _refreshing.value = true
            loadQueue(repo)
            loadHistory(repo)
            _refreshing.value = false
        }
    }

    /** While the app is visible (one poller, started by the shell): the queue every pollMs of the server (Whisparr 3 s while it has items, else 10 s; Whisp 10 s / 60 s); history every 6th tick. Live events wake it sooner. */
    suspend fun poll() {
        var tick = 0
        var indexAt = 0L
        var woken = false
        while (true) {
            // Cold start: the client is built a moment after the account loads; wait for it instead of a 30 s idle tick.
            val repo = container.downloader.value ?: container.downloader.filterNotNull().first()
            loadQueue(repo)
            if (woken || tick % HISTORY_EVERY == 0 || _history.value.items == null) loadHistory(repo)
            // Tile badges: DOWNLOADING straight from the queue; the library index (a full, heavy call) on connect, when a download
            // leaves the queue (imported/removed), else every 10 min; movie/moviefile events refresh it too (AppContainer).
            val wasQueued = container.queuedStashIds.value
            _queue.value.items?.let { q -> container.queuedStashIds.value = q.mapNotNullTo(HashSet()) { it.stashId } }
            if (System.currentTimeMillis() - indexAt >= INDEX_MS || !container.queuedStashIds.value.containsAll(wasQueued)) {
                container.refreshWhisparrIndex()
                indexAt = System.currentTimeMillis()
            }
            val active = !_queue.value.items.isNullOrEmpty()
            tick++
            // Live: a queue/file event (grab, progress, import, failure) or a connection change wakes the loop; the timer is the fallback.
            woken =
                withTimeoutOrNull(repo.pollMs(active)) {
                    merge(container.whisparrEvents.filter { it is LiveEvent.Queue || it is LiveEvent.Item }, container.whisparrLiveConnected.drop(1)).first()
                } != null
            if (woken) delay(EVENT_SETTLE_MS) // events come in bursts (queue, queue/status, queue/details)
        }
    }

    fun remove(
        item: DownloadRow,
        blocklist: Boolean,
    ) {
        val repo = container.downloader.value ?: return
        viewModelScope.launch {
            try {
                repo.removeFromQueue(item.id, blocklist)
                _queue.value = _queue.value.copy(items = _queue.value.items?.filterNot { it.id == item.id }, error = null)
                loadQueue(repo)
            } catch (e: WhisparrError) {
                _queue.value = _queue.value.copy(error = e.message)
            }
        }
    }

    private suspend fun loadQueue(repo: Downloader) {
        _queue.value =
            try {
                ListUi(repo.queue())
            } catch (e: WhisparrError) {
                _queue.value.copy(error = e.message)
            }
    }

    private suspend fun loadHistory(repo: Downloader) {
        _history.value =
            try {
                ListUi(repo.history(Clock.System.now() - HISTORY_DAYS.days).sortedByDescending { it.at })
            } catch (e: WhisparrError) {
                _history.value.copy(error = e.message)
            }
    }

    private companion object {
        const val INDEX_MS = 600_000L
        const val EVENT_SETTLE_MS = 1_000L
        const val HISTORY_EVERY = 6
        const val HISTORY_DAYS = 14
    }
}
