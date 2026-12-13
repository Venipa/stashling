package net.venipa.stashling.core.downloads

import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.core.data.Settings
import net.venipa.stashling.core.data.WhisparrDefaults
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.data.asPreset
import net.venipa.stashling.core.whisparr.QualityProfile
import net.venipa.stashling.core.whisparr.RootFolder
import net.venipa.stashling.core.whisparr.WhisparrTag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SwitchMatchTest {
    private val whisparr = DownloaderLists(
        roots = listOf(RootFolder(1, "/data/scenes/", true), RootFolder(2, "/data/4k", true), RootFolder(3, "/data/other", true)),
        profiles = listOf(QualityProfile(10, "HD-1080p"), QualityProfile(11, "UHD")),
        tags = listOf(WhisparrTag(1, "VR"), WhisparrTag(2, "solo"), WhisparrTag(3, "gone")),
    )
    private val whisp = DownloaderLists(
        roots = listOf(RootFolder(7, "/data/scenes", true, name = "Western"), RootFolder(8, "/mnt/x", true, name = "4k")),
        profiles = listOf(QualityProfile(20, "hd-1080p")),
        tags = listOf(WhisparrTag(5, "vr"), WhisparrTag(6, "Solo")),
    )
    private val settings = Settings(
        whisparr = WhisparrDefaults("/data/scenes", 10, tagIds = listOf(1)),
        presets = listOf(
            WhisparrPreset("a", "4K", rootFolder = "/data/4k", qualityProfileId = 11, whisparrTagIds = listOf(1, 2, 3)),
            WhisparrPreset("b", "Other", rootFolder = "/data/other", qualityProfileId = 10),
        ),
    )

    @Test
    fun whisparrToWhispMatchesLibraryByPathOrNameAndTagsByLabel() {
        val s = settings.switchedTo(Backend.WHISP, whisparr, whisp)
        assertEquals(7, s.whisparr.libraryId) // path, trailing slash ignored
        assertNull(s.whisparr.rootFolder)
        assertEquals(20, s.whisparr.qualityProfileId) // by name, case-insensitive
        assertEquals(listOf(5), s.whisparr.tagIds)
        val a = s.presets[0]
        assertEquals(8, a.libraryId) // no path match, but the library is named like the folder's last segment
        assertNull(a.qualityProfileId) // UHD has no match: from the library
        assertEquals(listOf(5, 6), a.whisparrTagIds) // "gone" is dropped
        assertNull(s.presets[1].libraryId) // a miss: "! Pick a library"
    }

    @Test
    fun whispToWhisparrGoesBackThroughTheLibraryPath() {
        val onWhisp = Settings(whisparr = WhisparrDefaults(null, null, libraryId = 7), presets = listOf(WhisparrPreset("a", "A", libraryId = 8, qualityProfileId = 20), WhisparrPreset("b", "B", libraryId = 99)))
        val s = onWhisp.switchedTo(Backend.WHISPARR, whisp, whisparr)
        assertEquals("/data/scenes/", s.whisparr.rootFolder)
        assertNull(s.whisparr.libraryId)
        assertEquals("/data/4k", s.presets[0].rootFolder) // "/mnt/x" differs, the library name "4k" is the folder's name
        assertEquals(10, s.presets[0].qualityProfileId)
        assertNull(s.presets[1].rootFolder) // the library is gone
    }

    @Test
    fun oldListsThatFailedToLoadCarryNoForeignIdButKeepNamesAndRules() {
        val unread = DownloaderLists(null, null, null)
        val src = Settings(
            whisparr = WhisparrDefaults("/data/scenes", 10, libraryId = 3, tagIds = listOf(1)),
            presets = listOf(settings.presets[0].copy(libraryId = 3, monitor = "none", searchOnAdd = false)),
        )
        for ((to, new) in listOf(Backend.WHISP to whisp, Backend.WHISPARR to whisparr)) {
            val s = src.switchedTo(to, unread, new)
            val p = s.presets[0]
            assertEquals("4K", p.name)
            assertEquals("none", p.monitor)
            assertEquals(false, p.searchOnAdd)
            for (d in listOf(s.whisparr.asPreset(), p)) {
                assertNull(d.qualityProfileId)
                assertEquals(emptyList(), d.whisparrTagIds)
                assertNull(d.rootFolder)
                // On Whisp a library may be matched by the folder's path, an id of the new server; the old id 3 never survives.
                assertEquals(if (to == Backend.WHISP) true else null, if (to == Backend.WHISP) d.libraryId in new.roots!!.map { it.id } else d.libraryId)
            }
        }
    }

    @Test
    fun reconnectKeepsTheDefaultAndRefillsOnlyWhatIsGone() {
        val d = WhisparrDefaults("/data/gone", 11, monitor = "none", searchOnAdd = false, tagIds = listOf(1, 99))
        val s = d.fittedTo(Backend.WHISPARR, whisparr)
        assertEquals("/data/scenes/", s.rootFolder) // gone: first root
        assertEquals(11, s.qualityProfileId)
        assertEquals("none", s.monitor)
        assertEquals(listOf(1), s.tagIds)
        assertEquals(d, d.fittedTo(Backend.WHISPARR, DownloaderLists(null, null, null)))
    }
}
