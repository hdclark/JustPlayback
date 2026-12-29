package io.github.hdclark.justplayback

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import org.json.JSONArray
import org.json.JSONObject

object Prefs {
    private const val PREF_NAME = "justplayback"
    private const val KEY_FILES = "files"
    private const val KEY_SORT = "sort_order"
    private const val KEY_EXCLUDED = "excluded_uris"
    private const val KEY_TAGS = "tags_v1"
    private const val KEY_BACKUP_REVISION = "backup_revision"
    private const val KEY_BACKUP_DIRTY = "backup_dirty"
    private const val STORAGE_SETUP_MARKER = "storage_setup_attempted"

    const val SORT_TIME = 0
    const val SORT_ALPHA = 1
    const val SORT_SIZE = 2

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun saveFiles(context: Context, files: List<MusicFile>) {
        val array = JSONArray()
        files.forEach { f ->
            val obj = JSONObject()
            obj.put("id", f.id)
            obj.put("name", f.name)
            obj.put("uri", f.uri)
            obj.put("path", f.path)
            obj.put("size", f.size)
            obj.put("lastModified", f.lastModified)
            obj.put("isM3u", f.isM3u)
            array.put(obj)
        }
        prefs(context).edit().putString(KEY_FILES, array.toString()).apply()
    }

    fun loadFiles(context: Context): List<MusicFile> {
        val str = prefs(context).getString(KEY_FILES, null) ?: return emptyList()
        return try {
            val array = JSONArray(str)
            val list = mutableListOf<MusicFile>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    MusicFile(
                        id = obj.getLong("id"),
                        name = obj.getString("name"),
                        uri = obj.getString("uri"),
                        path = obj.optString("path").ifEmpty { null },
                        size = obj.getLong("size"),
                        lastModified = obj.getLong("lastModified"),
                        isM3u = obj.optBoolean("isM3u", false)
                    )
                )
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    internal fun hasCachedFiles(context: Context): Boolean = prefs(context).contains(KEY_FILES)

    // Install-local, deliberately excluded from Android Auto Backup. A reinstall should
    // request storage permissions and refresh even if Android restores old private prefs.
    internal fun hasAskedStorageSetup(context: Context): Boolean =
        File(context.noBackupFilesDir, STORAGE_SETUP_MARKER).exists()

    internal fun markAskedStorageSetup(context: Context) {
        runCatching { File(context.noBackupFilesDir, STORAGE_SETUP_MARKER).createNewFile() }
    }

    internal fun hasBackupStorageAccess(context: Context): Boolean {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val legacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Environment.isExternalStorageLegacy()
            legacy && ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun readLocal(prefs: SharedPreferences): UserSettings = UserSettings(
        sortOrder = prefs.getInt(KEY_SORT, SORT_TIME).also { require(it in SORT_TIME..SORT_SIZE) },
        excludedUris = prefs.getString(KEY_EXCLUDED, null)?.let {
            BackupCodec.strings(JSONArray(it))
        }.orEmpty(),
        tags = prefs.getString(KEY_TAGS, null)?.let { BackupCodec.decodeTags(JSONObject(it)) } ?: TagLibrary()
    )

    private fun applySettings(prefs: SharedPreferences, record: BackupRecord): Boolean =
        prefs.edit()
            .putInt(KEY_SORT, record.settings.sortOrder)
            .putString(KEY_EXCLUDED, JSONArray(record.settings.excludedUris.sorted()).toString())
            .putString(KEY_TAGS, BackupCodec.encodeTags(record.settings.tags).toString())
            .putString(KEY_BACKUP_REVISION, record.revision)
            .putBoolean(KEY_BACKUP_DIRTY, false)
            .commit()

    /** Reconcile before showing or modifying settings, and retry pending edits on refresh. */
    @Synchronized
    internal fun syncBackup(context: Context): BackupStatus {
        if (!hasBackupStorageAccess(context)) return BackupStatus.UNAVAILABLE
        val store = PreferenceBackupFile(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        )
        val disk = try {
            store.read()
        } catch (_: CharacterCodingException) {
            return BackupStatus.INVALID
        } catch (_: IOException) {
            return BackupStatus.UNAVAILABLE
        } catch (_: SecurityException) {
            return BackupStatus.UNAVAILABLE
        } catch (_: Exception) {
            return BackupStatus.INVALID
        }
        val prefs = prefs(context)
        val dirty = prefs.getBoolean(KEY_BACKUP_DIRTY, false)
        val local = try {
            readLocal(prefs)
        } catch (_: Exception) {
            // Never promote invalid local defaults over the public copy.
            return if (disk != null && !dirty && applySettings(prefs, disk)) {
                BackupStatus.RESTORED
            } else BackupStatus.INVALID
        }
        return when (backupAction(local, prefs.getString(KEY_BACKUP_REVISION, null), dirty, disk)) {
            BackupAction.RESTORE -> if (applySettings(prefs, checkNotNull(disk))) {
                BackupStatus.RESTORED
            } else BackupStatus.SAVE_FAILED
            BackupAction.MARK_SYNCED -> {
                if (prefs.getString(KEY_BACKUP_REVISION, null) == disk?.revision && !dirty) {
                    BackupStatus.READY
                } else if (applySettings(prefs, checkNotNull(disk))) {
                    BackupStatus.READY
                } else BackupStatus.SAVE_FAILED
            }
            BackupAction.WRITE -> try {
                val saved = store.write(local, disk)
                if (applySettings(prefs, saved)) BackupStatus.READY else BackupStatus.SAVE_FAILED
            } catch (_: Exception) {
                BackupStatus.SAVE_FAILED
            }
            BackupAction.CONFLICT -> BackupStatus.CONFLICT
        }
    }

    // Commit each intentional edit locally first. If external storage disappears, preserve the
    // edit locally and retry automatically; the dirty bit prevents overwriting a newer backup.
    private fun saveSetting(context: Context, edit: SharedPreferences.Editor.() -> Unit): BackupStatus {
        val editor = prefs(context).edit()
        edit(editor)
        if (!editor.putBoolean(KEY_BACKUP_DIRTY, true).commit()) return BackupStatus.SAVE_FAILED
        return syncBackup(context)
    }

    @Synchronized
    internal fun saveSortOrder(context: Context, order: Int): BackupStatus =
        saveSetting(context) { putInt(KEY_SORT, order) }

    fun loadSortOrder(context: Context): Int =
        prefs(context).getInt(KEY_SORT, SORT_TIME)

    @Synchronized
    internal fun saveExcluded(context: Context, excluded: Set<String>): BackupStatus =
        saveSetting(context) { putString(KEY_EXCLUDED, JSONArray(excluded.sorted()).toString()) }

    fun loadExcluded(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_EXCLUDED, null) ?: return emptySet()
        return runCatching { BackupCodec.strings(JSONArray(raw)) }.getOrDefault(emptySet())
    }

    @Synchronized
    internal fun saveTags(context: Context, library: TagLibrary): BackupStatus =
        saveSetting(context) { putString(KEY_TAGS, BackupCodec.encodeTags(library).toString()) }

    internal fun loadTags(context: Context): TagLibrary {
        val raw = prefs(context).getString(KEY_TAGS, null) ?: return TagLibrary()
        return runCatching { BackupCodec.decodeTags(JSONObject(raw)) }.getOrDefault(TagLibrary())
    }
}
