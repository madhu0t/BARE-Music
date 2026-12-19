package com.math.baremusic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Song(val uri: String, val title: String)
data class Playlist(val id: Long, val name: String, val songs: List<Song>)

/** Saves playlists on the phone so they are still there next time. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("bare_music", Context.MODE_PRIVATE)

    fun loadPlaylists(): List<Playlist> {
        val raw = prefs.getString("lists", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val s = o.getJSONArray("songs")
                Playlist(
                    id = o.getLong("id"),
                    name = o.getString("name"),
                    songs = (0 until s.length()).map { j ->
                        val so = s.getJSONObject(j)
                        Song(so.getString("u"), so.getString("t"))
                    }
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun savePlaylists(lists: List<Playlist>) {
        val arr = JSONArray()
        lists.forEach { p ->
            val songs = JSONArray()
            p.songs.forEach { songs.put(JSONObject().put("u", it.uri).put("t", it.title)) }
            arr.put(JSONObject().put("id", p.id).put("name", p.name).put("songs", songs))
        }
        prefs.edit().putString("lists", arr.toString()).apply()
    }

    var currentId: Long
        get() = prefs.getLong("current", -1L)
        set(v) { prefs.edit().putLong("current", v).apply() }

    var playingId: Long
        get() = prefs.getLong("playing", -1L)
        set(v) { prefs.edit().putLong("playing", v).apply() }

    var repeatMode: Int
        get() = prefs.getInt("repeat", 0)
        set(v) { prefs.edit().putInt("repeat", v).apply() }
}
