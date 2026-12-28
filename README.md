# JustPlayback
Simple music player for Android

### Music curation

- Long-press an audio track → **Tags…** to tick existing tags or create a new one.
  Tiny colored dots in the metadata line indicate tags; tags are saved in app
  preferences, not written into audio files. The same local path shares tags across
  library and playlist views. Moving/renaming a file may require retagging.
- **Shuffle by tags** in the overflow menu or launcher long-press menu: select one
  or more tags and choose **Only selected** (any selected tag) or **Skip selected**
  (none of the selected tags, including untagged tracks). Within an open playlist,
  the overflow action uses that playlist; the launcher action uses the library.
  This starts a new shuffle session, not a permanent filter. Ordinary play and
  Shuffle all remain unrestricted. Tag edits apply to future sessions.
- **Manage tags** deletes a tag from all tracks without deleting files.

### Trash

On Android 11+ for indexed MediaStore audio, long-press → **Move to trash**.
The system requests approval. Canceling changes nothing. Once approved,
JustPlayback removes the track from the cached library, active queue/history and
all writable UTF-8 M3U/M3U8 playlists discovered recursively under public Music.
Matching uses an exact content URI or canonical local path, never name alone.
If the current track is trashed, playback stops. Failed playlist rewrites are
reported; unsupported encodings are left untouched. Other apps' private playlists,
unindexed files, and Android 8–10 are not supported by this trash action.
Android manages retention/restoration of the audio; playlist entries and tags are
not restored automatically. **Remove from list** remains the non-destructive option.

### Device checks before release

- Create/edit/delete tags, refresh, restart, and check that a playlist alias
  shares the audio file's tags. Check a multi-tag row and accessibility.
- Test both shuffle modes, multiple selected tags, an empty result, playlist
  scope, the launcher shortcuts, and ordinary playback after a tag shuffle.
- On Android 11+ try trash and cancel while playing, while paused, and from a
  playlist; confirm the track disappears only after system approval.
- Include an absolute, relative and content-URI entry for the same track in
  nested playlists, plus a same-named different track. Confirm the latter survives.
- Rotate during the system prompt, confirm queue cleanup, pull to refresh, and
  verify a file restored through Android's trash can be indexed again.
- Test read-only/non-UTF-8 playlist handling, SD-card media, and Android 8–10
  (the trash action should be absent). Back up test files before testing.
