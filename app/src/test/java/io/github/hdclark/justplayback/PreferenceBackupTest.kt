package io.github.hdclark.justplayback

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PreferenceBackupTest {
    private val track = MusicFile(1L, "song.mp3", "content://media/external/audio/media/1",
        "/music/song.mp3", 100L, 0L)
    private val excluded = "content://media/external/audio/media/2"
    private val library = TagLibrary().addTag("Gym").addTag("Chill 🎵")
        .withAssignment(track, setOf("Gym", "Chill 🎵"))
    private val settings = UserSettings(2, setOf(excluded), library)
    private val record = BackupRecord("revision-one", settings)

    private fun inMusicDirectory(block: (File) -> Unit) {
        val root = Files.createTempDirectory("jp-backup-test").toFile()
        try { block(File(root, "Music")) } finally { root.deleteRecursively() }
    }

    @Test fun completeSettingsRoundTrip() {
        val encoded = BackupCodec.encode(record)
        assertEquals(record, BackupCodec.decode(encoded))
        assertEquals(library, BackupCodec.decodeTags(BackupCodec.encodeTags(library)))
        assertTrue(encoded.contains("excludedUris"))
        assertFalse(encoded.contains("files"))
    }

    @Test fun freshInstallRestoresRatherThanOverwrites() {
        val defaults = UserSettings()
        assertEquals(BackupAction.RESTORE, backupAction(defaults, null, false, record))
        assertEquals(BackupAction.RESTORE, backupAction(defaults, "older", false, record))
        assertEquals(BackupAction.MARK_SYNCED, backupAction(settings, null, false, record))
        assertEquals(BackupAction.WRITE, backupAction(settings, null, false, null))
    }

    @Test fun pendingLocalChangesRetryOnlyForMatchingBase() {
        val edited = settings.copy(tags = library.withoutTag("Gym"))
        assertEquals(BackupAction.WRITE, backupAction(edited, record.revision, true, record))
        assertEquals(BackupAction.CONFLICT, backupAction(edited, "different", true, record))
        assertEquals(BackupAction.CONFLICT, backupAction(edited, null, true, record))
        assertEquals(BackupAction.MARK_SYNCED,
            backupAction(settings, "older", true, record)) // crash after atomic backup write
    }

    @Test fun createUpdateAndRestoreFromPublicFile() = inMusicDirectory { music ->
        val store = PreferenceBackupFile(music)
        assertNull(store.read())
        val first = store.write(settings, null)
        assertEquals(first, PreferenceBackupFile(music).read())
        val edited = settings.copy(sortOrder = 1, tags = library.withoutTag("Gym"),
            excludedUris = emptySet())
        val second = store.write(edited, first)
        assertNotEquals(first.revision, second.revision)
        assertEquals(second, PreferenceBackupFile(music).read())
        assertEquals(setOf("Chill 🎵"), second.settings.tags.namesFor(track))
        assertEquals(listOf(PreferenceBackupFile.FILE_NAME), music.list()!!.toList())
    }

    @Test fun malformedAndFutureVersionAreNeverOverwritten() = inMusicDirectory { music ->
        music.mkdirs()
        val file = File(music, PreferenceBackupFile.FILE_NAME)
        val store = PreferenceBackupFile(music)
        for (text in listOf("{not-json", "{}", BackupCodec.encode(record).replace(
            "\"version\": 1", "\"version\": 999"))) {
            file.writeText(text)
            assertThrows(Exception::class.java) { store.read() }
            assertThrows(Exception::class.java) { store.write(settings, null) }
            assertEquals(text, file.readText())
        }
    }

    @Test fun rejectsMissingOrInvalidSettings() {
        val missing = JSONObject(BackupCodec.encode(record)).apply { remove("excludedUris") }
        assertThrows(Exception::class.java) { BackupCodec.decode(missing.toString()) }
        val invalidSort = JSONObject(BackupCodec.encode(record)).put("sortOrder", 10)
        assertThrows(Exception::class.java) { BackupCodec.decode(invalidSort.toString()) }
        val wrongType = JSONObject(BackupCodec.encode(record)).put("sortOrder", "2")
        assertThrows(Exception::class.java) { BackupCodec.decode(wrongType.toString()) }
        val orphan = settings.copy(tags = library.copy(assignments = mapOf(track.trackKey() to setOf("Missing"))))
        assertThrows(Exception::class.java) {
            BackupCodec.decode(BackupCodec.encode(BackupRecord("revision", orphan)))
        }
    }

    @Test fun changedDiskCopyIsPreserved() = inMusicDirectory { music ->
        val store = PreferenceBackupFile(music)
        val first = store.write(settings, null)
        val second = store.write(settings.copy(sortOrder = 1), first)
        assertThrows(IllegalStateException::class.java) {
            store.write(UserSettings(), first)
        }
        assertEquals(second, store.read())
        assertEquals(listOf(PreferenceBackupFile.FILE_NAME), music.list()!!.toList())
    }

    @Test fun emptySettingsAreIntentionalAfterDeletingAllTags() = inMusicDirectory { music ->
        val store = PreferenceBackupFile(music)
        val first = store.write(settings, null)
        val second = store.write(UserSettings(), first)
        assertEquals(UserSettings(), store.read()?.settings)
        assertEquals(BackupAction.MARK_SYNCED, backupAction(UserSettings(), null, false, second))
    }
}
