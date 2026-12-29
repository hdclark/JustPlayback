package io.github.hdclark.justplayback

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CurationTest {
    private fun track(id: Long, path: String?, uri: String = "content://media/external/audio/media/$id") =
        MusicFile(id, "track$id", uri, path, 100, 0)

    @Test fun tagsAreSharedAcrossPlaylistAliasesAndPersistIndependentlyOfIds() {
        val file = track(1, "/music/song.mp3")
        val playlistAlias = file.copy(id = 9, name = "Different title")
        val reindexed = file.copy(id = 10, uri = "content://media/external/audio/media/10")
        val tags = TagLibrary().addTag("Gym").addTag("Chill")
            .withAssignment(file, setOf("Gym", "Chill"))
        assertEquals(setOf("Gym", "Chill"), tags.namesFor(playlistAlias))
        assertEquals(setOf("Gym", "Chill"), tags.namesFor(reindexed))
        assertTrue(tags.namesFor(track(2, "/music/other/song.mp3")).isEmpty())
        assertEquals(2, tags.addTag(" gym ").tags.size)
        assertEquals(setOf("Chill"), tags.withoutTag("Gym").namesFor(file))
        assertTrue(tags.withAssignment(file, emptySet()).namesFor(file).isEmpty())
    }

    @Test fun shuffleOnlyAnyOrExcludeAnyAndKeepUntaggedWhenExcluding() {
        val a = track(1, "/music/a.mp3")
        val b = track(2, "/music/b.mp3")
        val c = track(3, "/music/c.mp3")
        val d = track(4, "/music/d.mp3")
        val tags = TagLibrary().addTag("Gym").addTag("Chill").addTag("Other")
            .withAssignment(a, setOf("Gym", "Other"))
            .withAssignment(b, setOf("Chill"))
            .withAssignment(c, setOf("Other"))
        val files = listOf(a, b, c, d, track(5, "/music/list.m3u").copy(isM3u = true))
        val selection = setOf("Gym", "Chill")
        assertEquals(listOf(a, b), tags.filtered(files, selection, exclude = false))
        assertEquals(listOf(c, d), tags.filtered(files, selection, exclude = true))
        assertTrue(tags.filtered(files, setOf("Missing"), exclude = false).isEmpty())
    }

    @Test fun pruneEveryMatchingEntryPreservingUnrelatedLinesAndBom() {
        val playlist = File("/music/playlists/list.m3u8")
        val file = track(1, "/music/song.mp3")
        val other = "#EXTINF:-1,Other\r\n../other/song.mp3\r\n"
        val original = "\uFEFF#EXTM3U\r\n" +
            "#EXTINF:-1,First copy\r\n../song.mp3\r\n" +
            "#EXTINF:-1,Second copy\r\n#keep this comment\r\n/music/song.mp3\r\n" +
            other + "#EXTINF:-1,URI copy\r\n${file.uri}\r\n" +
            "file:///music/song.mp3\r\ncontent://media/external_primary/audio/media/1\r\nhttps://example.com/song.mp3\r\n"
        assertEquals("\uFEFF#EXTM3U\r\n#keep this comment\r\n" + other +
            "https://example.com/song.mp3\r\n", prunePlaylist(original, playlist, file, "content://media/external_primary/audio/media/1"))
        assertEquals("\uFEFF", prunePlaylist("\uFEFF../song.mp3", playlist, file))
    }

    @Test fun noMatchDoesNotChangePlaylist() {
        val playlist = File("/music/list.m3u")
        val file = track(1, "/music/song.mp3")
        val original = "#EXTM3U\n#EXTINF:-1,Same name\n/other/song.mp3\n"
        assertEquals(original, prunePlaylist(original, playlist, file))
    }

    @Test fun actualFileReplacementDoesNotTouchOtherPlaylistEntries() {
        val directory = java.nio.file.Files.createTempDirectory("curation-test").toFile()
        try {
            val playlist = File(directory, "list.m3u")
            val file = track(1, File(directory, "song.mp3").path)
            playlist.writeText("#EXTM3U\nsong.mp3\nother.mp3")
            assertTrue(prunePlaylistFile(playlist, file))
            assertEquals("#EXTM3U\nother.mp3", playlist.readText())
            assertFalse(prunePlaylistFile(playlist, file))
            val invalid = byteArrayOf(0xff.toByte(), 0xfe.toByte())
            playlist.writeBytes(invalid)
            assertThrows(java.nio.charset.CharacterCodingException::class.java) {
                prunePlaylistFile(playlist, file)
            }
            assertArrayEquals(invalid, playlist.readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }
}
