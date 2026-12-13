package net.venipa.stashling.core.downloads

import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.core.data.Settings
import net.venipa.stashling.core.data.WhisparrDefaults
import net.venipa.stashling.core.data.WhisparrPreset
import net.venipa.stashling.core.data.asDefaults
import net.venipa.stashling.core.data.asPreset

/**
 * 6C: carries Default and the presets over to the other backend by name. A Whisparr root folder is matched to a Whisp library by
 * path or name (and back), a quality profile by name, a tag by label (case-insensitive). A miss becomes null: no library (the preset
 * shows "! Pick a library" and is skipped), no folder, no profile (Whisp: from the library), or the tag is dropped.
 * [old] and [new] are the lists of the backend being left and the one being joined.
 */
fun Settings.switchedTo(
    to: Backend,
    old: DownloaderLists,
    new: DownloaderLists,
): Settings = copy(
    whisparr = whisparr.asPreset().carriedTo(to, old, new).asDefaults(),
    presets = presets.map { it.carriedTo(to, old, new) },
)

private fun WhisparrPreset.carriedTo(
    to: Backend,
    old: DownloaderLists,
    new: DownloaderLists,
): WhisparrPreset {
    // Where it pointed: Whisparr stores the path, Whisp the library id.
    // A Whisp library id is only readable through the old list; a Whisparr path needs no list but is matched by name against the new one.
    val from = if (to == Backend.WHISP) rootFolder?.let { it to null } else old.roots?.firstOrNull { it.id == libraryId }?.let { it.path to it.name }
    val hit = from?.let { (path, name) ->
        new.roots?.firstOrNull { samePath(it.path, path) }
            ?: new.roots?.firstOrNull { r -> listOfNotNull(name, path, leaf(path)).any { it.equals(r.name ?: leaf(r.path), ignoreCase = true) } }
    }
    val profile = qualityProfileId?.let { id -> old.profiles?.firstOrNull { it.id == id }?.name }?.let { n -> new.profiles?.firstOrNull { it.name.equals(n, ignoreCase = true) }?.id }
    val tags = whisparrTagIds.mapNotNull { id -> old.tags?.firstOrNull { it.id == id }?.label?.let { l -> new.tags?.firstOrNull { it.label.equals(l, ignoreCase = true) }?.id } }.distinct()
    // An id is carried only when matched by name; an unreadable old list matches nothing, so no id of the other server's space survives.
    return copy(
        rootFolder = if (to == Backend.WHISPARR) hit?.path else null,
        libraryId = if (to == Backend.WHISP) hit?.id else null,
        qualityProfileId = profile,
        whisparrTagIds = tags,
    )
}

/** Reconnect to the same kind: keeps the user's Default, replacing only what the new lists do not offer. A list that failed to load decides nothing. */
fun WhisparrDefaults.fittedTo(
    backend: Backend,
    lists: DownloaderLists,
): WhisparrDefaults {
    val roots = lists.roots
    val profiles = lists.profiles
    val whisp = backend == Backend.WHISP
    return copy(
        rootFolder = if (whisp || roots == null) rootFolder else rootFolder?.takeIf { p -> roots.any { samePath(it.path, p) } } ?: roots.firstOrNull()?.path,
        libraryId = if (!whisp || roots == null) libraryId else libraryId?.takeIf { id -> roots.any { it.id == id } } ?: roots.firstOrNull()?.id,
        qualityProfileId = if (profiles == null) qualityProfileId else qualityProfileId?.takeIf { id -> profiles.any { it.id == id } } ?: if (whisp) null else profiles.firstOrNull()?.id,
        tagIds = lists.tags?.let { t -> tagIds.filter { id -> t.any { it.id == id } } } ?: tagIds,
    )
}

private fun leaf(path: String) = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

private fun samePath(
    a: String,
    b: String,
) = a.trimEnd('/', '\\').replace('\\', '/') == b.trimEnd('/', '\\').replace('\\', '/')
