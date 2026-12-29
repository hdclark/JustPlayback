package io.github.hdclark.justplayback

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Only durable user settings; the MediaStore index and playback session are not portable. */
internal data class UserSettings(
    val sortOrder: Int = 0,
    val excludedUris: Set<String> = emptySet(),
    val tags: TagLibrary = TagLibrary()
)

internal data class BackupRecord(val revision: String, val settings: UserSettings)

internal object BackupCodec {
    private const val VERSION = 1

    fun encodeTags(library: TagLibrary): JSONObject {
        val tags = JSONArray()
        library.tags.forEach { tag ->
            tags.put(JSONObject().put("name", tag.name).put("color", tag.color))
        }
        val assignments = JSONObject()
        library.assignments.forEach { (key, names) ->
            assignments.put(key, JSONArray(names.sorted()))
        }
        return JSONObject().put("tags", tags).put("assignments", assignments)
    }

    fun decodeTags(data: JSONObject): TagLibrary {
        val tags = data.getJSONArray("tags")
        val definitions = (0 until tags.length()).map { index ->
            val entry = tags.getJSONObject(index)
            val name = string(entry.get("name"))
            require(name.isNotBlank() && name == name.trim())
            MusicTag(name, integer(entry.get("color")))
        }
        val names = definitions.map { it.name }
        require(names.indices.none { i ->
            (0 until i).any { j -> names[i].equals(names[j], ignoreCase = true) }
        }) { "Duplicate tag" }
        val assignments = data.getJSONObject("assignments")
        val byTrack = assignments.keys().asSequence().associateWith { key ->
            require(key.startsWith("path:") || key.startsWith("uri:"))
            require(key.substringAfter(':').isNotBlank())
            strings(assignments.getJSONArray(key)).also { selected ->
                require(selected.all { it in names }) { "Unknown tag" }
            }
        }
        return TagLibrary(definitions, byTrack)
    }

    fun encode(record: BackupRecord): String = JSONObject()
        .put("version", VERSION)
        .put("revision", record.revision)
        .put("sortOrder", record.settings.sortOrder)
        .put("excludedUris", JSONArray(record.settings.excludedUris.sorted()))
        .put("tagLibrary", encodeTags(record.settings.tags))
        .toString(2) + "\n"

    fun decode(raw: String): BackupRecord {
        val tokenizer = JSONTokener(raw)
        val data = tokenizer.nextValue() as? JSONObject ?: error("Expected object")
        require(tokenizer.nextClean() == '\u0000') { "Unexpected trailing data" }
        require(integer(data.get("version")) == VERSION) { "Unsupported backup version" }
        val revision = string(data.get("revision"))
        require(revision.isNotBlank())
        val sort = integer(data.get("sortOrder"))
        require(sort in 0..2)
        return BackupRecord(revision, UserSettings(
            sort,
            strings(data.getJSONArray("excludedUris")),
            decodeTags(data.getJSONObject("tagLibrary"))
        ))
    }

    fun strings(array: JSONArray): Set<String> =
        (0 until array.length()).map { string(array.get(it)).also { s -> require(s.isNotBlank()) } }.toSet()

    private fun string(value: Any): String =
        value as? String ?: error("Expected string")

    private fun integer(value: Any): Int = when (value) {
        is Int -> value
        is Long -> value.toInt().also { require(it.toLong() == value) }
        else -> error("Expected integer")
    }
}

internal enum class BackupAction { RESTORE, MARK_SYNCED, WRITE, CONFLICT }

/**
 * A fresh install (or an older clean local snapshot) trusts a valid public backup.
 * Unsynced edits may only replace the exact revision they were based on.
 */
internal fun backupAction(
    local: UserSettings, lastRevision: String?, dirty: Boolean, disk: BackupRecord?
): BackupAction = when {
    disk == null -> BackupAction.WRITE
    disk.settings == local -> BackupAction.MARK_SYNCED
    !dirty -> BackupAction.RESTORE
    lastRevision == disk.revision -> BackupAction.WRITE
    else -> BackupAction.CONFLICT
}

internal class PreferenceBackupFile(private val directory: File) {
    companion object {
        const val FILE_NAME = "JustPlayback.json"
    }

    private val file = File(directory, FILE_NAME)

    /** Missing is distinct from unreadable, malformed, or unsupported. */
    fun read(): BackupRecord? {
        // Do not follow a symlink or mistake a directory for the backup.
        val path = file.toPath()
        val attributes = try {
            Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        require(attributes.isRegularFile) { "Backup is not a regular file" }
        val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString()
        return BackupCodec.decode(raw)
    }

    /** Atomic sibling replacement; never truncate the only surviving valid backup. */
    fun write(settings: UserSettings, expected: BackupRecord?): BackupRecord {
        val record = BackupRecord(UUID.randomUUID().toString(), settings)
        val text = BackupCodec.encode(record)
        // Validate before touching disk (including locally migrated data).
        check(BackupCodec.decode(text) == record)
        check(directory.isDirectory || directory.mkdirs()) { "Music directory unavailable" }
        val temp = File.createTempFile(".JustPlayback-", ".tmp", directory)
        try {
            FileOutputStream(temp).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            // Protect against an external change or invalid file appearing since reconciliation.
            check(read() == expected) { "Backup changed during save" }
            Files.move(temp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return record
    }
}

internal enum class BackupStatus {
    READY, RESTORED, UNAVAILABLE, INVALID, CONFLICT, SAVE_FAILED;
    val success: Boolean get() = this == READY || this == RESTORED
}
