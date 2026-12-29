package io.github.hdclark.justplayback

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Prefer the actual path so a playlist alias and MediaStore row share tags. */
internal fun MusicFile.trackKey(): String =
    path?.let { "path:" + canonicalPath(it) } ?: "uri:$uri"

internal fun MusicFile.sameTrack(other: MusicFile): Boolean =
    if (path != null && other.path != null) trackKey() == other.trackKey()
    else uri == other.uri

private fun canonicalPath(path: String): String =
    runCatching { File(path).canonicalPath }.getOrDefault(path)

data class MusicTag(val name: String, val color: Int)

internal data class TagLibrary(
    val tags: List<MusicTag> = emptyList(),
    val assignments: Map<String, Set<String>> = emptyMap()
) {
    fun namesFor(file: MusicFile): Set<String> =
        if (assignments.isEmpty()) emptySet() else assignments[file.trackKey()].orEmpty()
    fun tagsFor(file: MusicFile): List<MusicTag> {
        val names = namesFor(file)
        return tags.filter { it.name in names }
    }

    fun withAssignment(file: MusicFile, names: Set<String>): TagLibrary {
        val valid = names.intersect(tags.map { it.name }.toSet())
        val updated = assignments.toMutableMap()
        if (valid.isEmpty()) updated.remove(file.trackKey())
        else updated[file.trackKey()] = valid
        return copy(assignments = updated)
    }

    fun addTag(rawName: String): TagLibrary {
        val name = rawName.trim()
        if (name.isEmpty() || tags.any { it.name.equals(name, ignoreCase = true) }) return this
        // Keep colors stable after restarts; names remain the primary identifier.
        val color = COLORS.firstOrNull { color -> tags.none { it.color == color } }
            ?: COLORS[tags.size % COLORS.size]
        return copy(tags = tags + MusicTag(name, color))
    }

    fun withoutTag(name: String): TagLibrary = copy(
        tags = tags.filterNot { it.name == name },
        assignments = assignments.mapValues { (_, names) -> names - name }
            .filterValues { it.isNotEmpty() }
    )

    companion object {
        private val COLORS = listOf(
            0xff00bcd4.toInt(), 0xffff4081.toInt(), 0xffff9800.toInt(),
            0xff8bc34a.toInt(), 0xffab47bc.toInt(), 0xff2196f3.toInt(),
            0xffffd600.toInt(), 0xfff44336.toInt()
        )
    }
}

/** A tag shuffle is a snapshot. Multiple selected tags are matched with OR. */
internal fun TagLibrary.filtered(
    files: List<MusicFile>, selected: Set<String>, exclude: Boolean
): List<MusicFile> = files.filter { file ->
    !file.isM3u && ((namesFor(file).any { it in selected }) != exclude)
}

/** Remove exact entries only, retaining all other lines, comments, BOM and line endings. */
internal fun prunePlaylist(
    text: String, playlist: File, target: MusicFile, alternateUri: String? = null
): String {
    val bom = if (text.startsWith("\uFEFF")) "\uFEFF" else ""
    val body = text.removePrefix(bom)
    val lines = Regex("[^\\r\\n]*(?:\\r\\n|\\r|\\n|$)").findAll(body)
        .map { it.value }.filter { it.isNotEmpty() }.toList()
    val omitted = mutableSetOf<Int>()
    var pendingExtInf: Int? = null
    lines.forEachIndexed { index, raw ->
        val line = raw.trim()
        when {
            line.startsWith("#EXTINF:", ignoreCase = true) -> pendingExtInf = index
            line.isEmpty() || line.startsWith("#") -> Unit
            else -> {
                val path = when {
                    line == target.uri || line == alternateUri -> target.path
                    line.startsWith("file:", ignoreCase = true) ->
                        runCatching { File(URI(line)).path }.getOrNull()
                    line.contains("://") -> null
                    File(line).isAbsolute -> line
                    else -> File(playlist.parentFile, line).path
                }
                val matches = line == target.uri || line == alternateUri || (path != null && target.path != null &&
                    canonicalPath(path) == canonicalPath(target.path))
                if (matches) {
                    omitted.add(index)
                    pendingExtInf?.let { omitted.add(it) }
                }
                pendingExtInf = null
            }
        }
    }
    return bom + lines.filterIndexed { index, _ -> index !in omitted }.joinToString("")
}

/** Do not overwrite an unreadable/non-UTF-8 playlist or partially write an existing one. */
internal fun prunePlaylistFile(playlist: File, target: MusicFile, alternateUri: String? = null): Boolean {
    val original = playlist.readBytes()
    val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(original)).toString()
    val updated = prunePlaylist(text, playlist, target, alternateUri)
    if (updated == text) return false
    val temp = File.createTempFile(".justplayback-", ".tmp", playlist.parentFile)
    try {
        temp.writeText(updated, Charsets.UTF_8)
        // If someone edited it during cleanup, leave their changes alone and report failure.
        check(playlist.readBytes().contentEquals(original)) { "Playlist changed during cleanup" }
        Files.move(temp.toPath(), playlist.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
    return true
}
