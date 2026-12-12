package dev.luma.cast.media

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

data class Recent(val uri: String, val name: String, val duration: Long)

/** Keep only documents that granted persistent read access. No copies of the user's videos. */
class RecentVideos(private val context: Context) {
    private val preferences get() = context.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val resolver get() = context.contentResolver
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION

    @Synchronized
    fun load(): List<Recent> {
        val entries = JSONArray(preferences.getString("entries", "[]"))
        val granted = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }
        return buildList {
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val uri = item.getString("uri")
                if (uri in granted) add(Recent(uri, item.getString("name"), item.getLong("duration")))
            }
        }
    }

    @Synchronized
    fun remember(video: Video): List<Recent> {
        val previous = load()
        try {
            resolver.takePersistableUriPermission(video.uri.toUri(), read)
        } catch (_: SecurityException) {
            return previous // ACTION_SEND can grant temporary access only.
        }
        val entries = listOf(Recent(video.uri, video.name, video.durationMs)) +
            previous.filterNot { it.uri == video.uri }
        entries.drop(8).forEach { release(it) }
        val saved = entries.take(8)
        val json = JSONArray()
        saved.forEach { item ->
            json.put(JSONObject().put("uri", item.uri).put("name", item.name).put("duration", item.duration))
        }
        preferences.edit { putString("entries", json.toString()) }
        return saved
    }

    @Synchronized
    fun clear() {
        load().forEach { release(it) }
        preferences.edit { clear() }
    }

    private fun release(item: Recent) {
        runCatching { resolver.releasePersistableUriPermission(item.uri.toUri(), read) }
    }
}
