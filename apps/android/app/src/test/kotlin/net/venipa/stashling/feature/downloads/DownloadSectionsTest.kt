package net.venipa.stashling.feature.downloads

import net.venipa.stashling.core.downloads.DownloadRow
import net.venipa.stashling.core.downloads.DownloadState
import net.venipa.stashling.core.downloads.HistoryEvent
import net.venipa.stashling.core.downloads.HistoryKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class DownloadSectionsTest {
    private fun q(id: Int, state: DownloadState, size: Double = 100.0, left: Double = 50.0) = DownloadRow(id, id, null, "t", size, left, null, state, false, null, null)

    private fun h(id: Int, item: Int, kind: HistoryKind) = HistoryEvent(item, null, "t", Instant.fromEpochMilliseconds(id.toLong()), kind)

    @Test
    fun groupsQueueAndHistory() {
        val s =
            downloadSections(
                listOf(q(1, DownloadState.Downloading), q(2, DownloadState.Queued), q(3, DownloadState.Failed), q(4, DownloadState.Importing, size = 300.0, left = 0.0)),
                // newest first: item 7 failed then got imported (not failed); item 8 failed; item 3 is still queued.
                listOf(h(10, 7, HistoryKind.Imported), h(9, 7, HistoryKind.Failed), h(8, 8, HistoryKind.Failed), h(7, 3, HistoryKind.Failed), h(6, 8, HistoryKind.Grabbed)),
            )
        assertEquals(listOf(1, 4), s.downloading.map { it.id })
        assertEquals(listOf(2), s.queued.map { it.id })
        assertEquals(listOf(3), s.failed.map { it.id })
        assertEquals(listOf(8), s.failedHistory.map { it.itemId })
        assertEquals(listOf(7), s.imported.map { it.itemId })
        assertEquals(1 - 50.0 / 400.0, s.progress)
    }

    @Test
    fun importedIsOneRowPerScene() {
        // Whisp logs an import per file: two at the same millisecond crashed the list on a duplicate key
        val s = downloadSections(emptyList(), listOf(h(5, 539, HistoryKind.Imported), h(5, 539, HistoryKind.Imported), h(4, 540, HistoryKind.Imported)))
        assertEquals(listOf(539, 540), s.imported.map { it.itemId })
    }
}
