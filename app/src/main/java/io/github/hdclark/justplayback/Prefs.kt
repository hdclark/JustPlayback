package io.github.hdclark.justplayback

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

object Prefs {
    private const val PREF_NAME = "justplayback"
    private const val KEY_FILES = "files"
    private const val KEY_SORT = "sort_order"
    private const val KEY_EXCLUDED = "excluded_uris"
    private const val KEY_TAGS = "tags_v1"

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

    fun saveSortOrder(context: Context, order: Int) {
        prefs(context).edit().putInt(KEY_SORT, order).apply()
    }

    fun loadSortOrder(context: Context): Int =
        prefs(context).getInt(KEY_SORT, SORT_TIME)

    fun saveExcluded(context: Context, excluded: Set<String>) {
        val array = JSONArray()
        excluded.forEach { array.put(it) }
        prefs(context).edit().putString(KEY_EXCLUDED, array.toString()).apply()
    }

    fun loadExcluded(context: Context): Set<String> {
        val str = prefs(context).getString(KEY_EXCLUDED, null) ?: return emptySet()
        return try {
            val array = JSONArray(str)
            val set = mutableSetOf<String>()
            for (i in 0 until array.length()) set.add(array.getString(i))
            set
        } catch (_: Exception) {
            emptySet()
        }
    }
    internal fun saveTags(context: Context, library: TagLibrary) {
        val tags = JSONArray()
        library.tags.forEach { tag ->
            tags.put(JSONObject().put("name", tag.name).put("color", tag.color))
        }
        val assignments = JSONObject()
        library.assignments.forEach { (key, names) ->
            assignments.put(key, JSONArray(names.toList()))
        }
        val data = JSONObject().put("tags", tags).put("assignments", assignments)
        prefs(context).edit().putString(KEY_TAGS, data.toString()).apply()
    }

    internal fun loadTags(context: Context): TagLibrary {
        val raw = prefs(context).getString(KEY_TAGS, null) ?: return TagLibrary()
        return try {
            val data = JSONObject(raw)
            val tags = data.getJSONArray("tags")
            val definitions = (0 until tags.length()).map { index ->
                val tag = tags.getJSONObject(index)
                MusicTag(tag.getString("name"), tag.getInt("color"))
            }
            val assignments = data.getJSONObject("assignments")
            val byTrack = assignments.keys().asSequence().associateWith { key ->
                val names = assignments.getJSONArray(key)
                (0 until names.length()).map { names.getString(it) }.toSet()
            }
            TagLibrary(definitions, byTrack)
        } catch (_: Exception) {
            TagLibrary()
        }
    }
}
