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

### Automatic backup across uninstall/reinstall

JustPlayback automatically keeps a versioned, human-readable settings file at
`Music/JustPlayback.json` on primary shared storage. It includes all tag names,
colors and assignments, the excluded-track URI list and sort order. Music files
and public M3U playlists remain in their existing folders; the MediaStore cache
and transient playback queue are intentionally not backed up.

On first launch (or after reinstall), grant the requested storage permissions;
JustPlayback restores a valid existing backup before refreshing the music index.
If no backup exists, existing local settings are migrated into a new one.
Every confirmed settings change, including tag removal and trash cleanup, saves
automatically. **Check backup** in the overflow menu verifies or retries the
backup before uninstalling. Pull to refresh also retries after storage failures.

The backup uses a temporary sibling and atomic replacement, so a failed write
does not destroy the previous file. Invalid, unsupported-version or conflicting
backups are not overwritten. If the app reports a failure, do not uninstall:
restore storage access and refresh, or copy the conflicting/invalid JSON to a
safe location, move it out of Music, and retry. Unsynced changes remain in private
preferences until a successful backup. A valid disk backup takes precedence
over clean local settings; a conflicting unsynced local edit is not silently
discarded. Editing settings is deferred until a possible prior backup can be
read and reconciled; playback can continue without backup access.

This requires the existing All files access on Android 11+ and legacy shared
storage permission on Android 8–10 (Android 10 uses legacy storage mode). A
device that denies shared storage access cannot create or restore the backup.
The JSON contains local paths and user-defined tags in readable form; it is not
encrypted. It survives app uninstall but not a factory reset, deletion of Music,
or moving to a different phone without copying the file. If track paths or
MediaStore URIs change, tags or excluded-track references may need adjustment.
Versions predating this backup feature never created the JSON, so uninstalling
one of those versions does not retroactively preserve its private preferences.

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

- Create several tags, change sort order, exclude a track, and verify **Check
  backup** reports success. Uninstall, confirm Music/JustPlayback.json still
  exists, reinstall, grant storage permissions, and check settings and playlist
  files. Repeat for a deleted tag and an empty tag set.
- Deny storage on first launch with an existing JSON; verify the backup remains
  unchanged, then grant storage and pull to refresh. Test malformed/future-version
  JSON and storage failure; the previous backup must remain intact.
- Test Android 8–10 legacy permission flow as well as Android 11+ All files
  access. Confirm a fresh install scans once access is granted, and launcher
  tag shuffle sees restored tags.
