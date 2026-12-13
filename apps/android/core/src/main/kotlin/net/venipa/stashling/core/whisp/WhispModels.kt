package net.venipa.stashling.core.whisp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// Only the fields Stashling reads; shapes from whisp-contract (E:/git/midarr/packages/whisp-contract/src).

@Serializable
data class WhispLibrary(
    val id: Int,
    val name: String,
    val path: String,
    val content: String,
    val qualityProfileId: Int,
)

@Serializable
data class WhispNamed(
    val id: Int,
    val name: String,
)

@Serializable
data class WhispItemInfo(
    val id: Int,
    val libraryId: Int,
    val monitored: Boolean = false,
    val qualityProfileId: Int = 0,
)

@Serializable
data class WhispByRef(
    val sceneId: Int,
    val title: String,
    /** western | jav | hentai; null from a server before it was sent */
    val content: String? = null,
    val item: WhispItemInfo? = null,
)

@Serializable
data class WhispSceneItem(
    val id: Int,
    val hasFile: Boolean = false,
)

@Serializable
data class WhispSceneRow(
    val stashId: String? = null,
    val title: String = "",
    val item: WhispSceneItem? = null,
)

/** [next] is the cursor object to send back as-is; null on the last page. */
@Serializable
data class WhispPage<T>(
    val rows: List<T>,
    val next: JsonObject? = null,
)

@Serializable
data class WhispItemAdded(
    val itemId: Int,
)

@Serializable
data class WhispSearchRes(
    val queued: Int = 0,
    val jobIds: List<Int> = emptyList(),
)

@Serializable
data class WhispFile(
    val size: Double = 0.0,
    val qualityName: String = "",
)

@Serializable
data class WhispRejection(
    val reason: String = "",
)

@Serializable
data class WhispRelease(
    val indexerId: Int,
    val indexer: String,
    val guid: String,
    val title: String,
    val size: Double = 0.0,
    val publishedAt: String? = null,
    val protocol: String,
    val seeders: Int? = null,
    val qualityName: String = "",
    val approved: Boolean = false,
    val rejections: List<WhispRejection> = emptyList(),
    val score: Int = 0,
)

@Serializable
data class WhispReleases(
    val releases: List<WhispRelease>,
)

/** state: downloading | completed | import_blocked | imported | failed. progress 0..1. */
@Serializable
data class WhispQueueRow(
    val id: Int,
    val itemId: Int? = null,
    val sceneTitle: String? = null,
    val release: String = "",
    val size: Double = 0.0,
    val state: String,
    val stateMessage: String? = null,
    val progress: Double = 0.0,
    val etaS: Long? = null,
    val stage: String? = null,
)

@Serializable
data class WhispDownloads(
    val rows: List<WhispQueueRow>,
)

@Serializable
data class WhispHistoryRow(
    val event: String,
    val at: String,
    val itemId: Int? = null,
    val sceneTitle: String = "",
)

@Serializable
data class WhispJob(
    val id: Int,
    val status: String,
)

@Serializable
data class WhispActivity(
    val jobs: List<WhispJob> = emptyList(),
)
