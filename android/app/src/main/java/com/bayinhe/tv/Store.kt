package com.bayinhe.tv

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class Store(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("bayinhe", Context.MODE_PRIVATE)

    var likes: MutableList<String> = loadList("likes")
    var recent: MutableList<String> = loadList("recent")
    var searchHistory: MutableList<String> = loadList("searchHistory")
    var hiddenLocal: MutableList<String> = loadList("hiddenLocal") // 本地音乐从列表移除（隐藏，不删文件）
    var playlists: MutableList<Playlist> = loadPlaylists()
    var sources: MutableList<SourceScript> = loadSources()

    // 默认卡其色(5)；已选过主题的 key 已存在，不覆盖
    var themePreset: Int get() = sp.getInt("themePreset", 5); set(v) = sp.edit().putInt("themePreset", v).apply()
    var themeImage: String get() = sp.getString("themeImage", "") ?: ""; set(v) = sp.edit().putString("themeImage", v).apply()
    var shadeLevel: Int get() = sp.getInt("shadeLevel", 1); set(v) = sp.edit().putInt("shadeLevel", v).apply()
    var quality: String get() = sp.getString("quality", "高品质") ?: "高品质"; set(v) = sp.edit().putString("quality", v).apply()
    var lyricSize: String get() = sp.getString("lyricSize", "中") ?: "中"; set(v) = sp.edit().putString("lyricSize", v).apply()
    var lyricTrans: Boolean get() = sp.getBoolean("lyricTrans", true); set(v) = sp.edit().putBoolean("lyricTrans", v).apply()
    var playMode: Int get() = sp.getInt("playMode", 0); set(v) = sp.edit().putInt("playMode", v).apply() // 0顺序 1随机 2单曲
    var sleepMinutes: Int get() = sp.getInt("sleepMinutes", 0); set(v) = sp.edit().putInt("sleepMinutes", v).apply()
    var immersive: Boolean get() = sp.getBoolean("immersive", false); set(v) = sp.edit().putBoolean("immersive", v).apply()
    var navAutoHide: Boolean get() = sp.getBoolean("navAutoHide", true); set(v) = sp.edit().putBoolean("navAutoHide", v).apply() // 默认开启
    var infinite: Boolean get() = sp.getBoolean("infinite", false); set(v) = sp.edit().putBoolean("infinite", v).apply()
    var lastQuoteIdx: Int get() = sp.getInt("lastQuoteIdx", -1); set(v) = sp.edit().putInt("lastQuoteIdx", v).apply()
    var localFolderUri: String get() = sp.getString("localFolderUri", "") ?: ""; set(v) = sp.edit().putString("localFolderUri", v).apply()

    // 排序偏好（按页：likes/recent/playlist:<id或标题>）
    fun sortPref(pageKey: String, def: String) = sp.getString("sort:$pageKey", def) ?: def
    fun setSortPref(pageKey: String, v: String) = sp.edit().putString("sort:$pageKey", v).apply()

    // 歌曲元数据：添加时间 / 最近播放时间（播放次数复用 statSongCount）
    fun addedAt(key: String) = sp.getLong("add:$key", 0L)
    fun setAddedAt(key: String, t: Long = System.currentTimeMillis()) {
        if (addedAt(key) == 0L) sp.edit().putLong("add:$key", t).apply()
    }
    fun lastPlayedAt(key: String) = sp.getLong("lp:$key", 0L)
    fun setLastPlayedAt(key: String) = sp.edit().putLong("lp:$key", System.currentTimeMillis()).apply()

    // 听歌统计
    var statSeconds: Long get() = sp.getLong("statSeconds", 0); set(v) = sp.edit().putLong("statSeconds", v).apply()
    var statPlays: Int get() = sp.getInt("statPlays", 0); set(v) = sp.edit().putInt("statPlays", v).apply()
    fun statSongCount(key: String) = sp.getInt("sc:$key", 0)
    fun addStatSong(key: String, artist: String) {
        sp.edit().putInt("sc:$key", statSongCount(key) + 1)
            .putInt("sa:$artist", sp.getInt("sa:$artist", 0) + 1).apply()
    }
    fun topArtist(): String {
        var best = ""; var bestN = 0
        for ((k, v) in sp.all) if (k.startsWith("sa:") && v is Int && v > bestN) { bestN = v; best = k.drop(3) }
        return if (best.isEmpty()) "暂无" else "$best（$bestN 次）"
    }

    private fun loadList(k: String): MutableList<String> {
        val s = sp.getString(k, "[]") ?: "[]"
        val arr = try { JSONArray(s) } catch (e: Exception) { JSONArray() }
        return MutableList(arr.length()) { arr.optString(it) }
    }
    private fun saveList(k: String, v: List<String>) =
        sp.edit().putString(k, JSONArray(v).toString()).apply()

    fun saveLikes() = saveList("likes", likes)
    fun saveRecent() = saveList("recent", recent)
    fun saveHistory() = saveList("searchHistory", searchHistory)
    fun saveHiddenLocal() = saveList("hiddenLocal", hiddenLocal)

    private fun loadPlaylists(): MutableList<Playlist> {
        val s = sp.getString("playlists", "[]") ?: "[]"
        val arr = try { JSONArray(s) } catch (e: Exception) { JSONArray() }
        val out = mutableListOf<Playlist>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val keys = o.optJSONArray("keys") ?: JSONArray()
            out.add(Playlist(o.optString("id"), o.optString("name"),
                MutableList(keys.length()) { keys.optString(it) }))
        }
        return out
    }
    fun savePlaylists() {
        val arr = JSONArray()
        for (p in playlists) arr.put(JSONObject().put("id", p.id).put("name", p.name).put("keys", JSONArray(p.songKeys)))
        sp.edit().putString("playlists", arr.toString()).apply()
    }
    private fun loadSources(): MutableList<SourceScript> {
        val s = sp.getString("sources", "[]") ?: "[]"
        val arr = try { JSONArray(s) } catch (e: Exception) { JSONArray() }
        val out = mutableListOf<SourceScript>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(SourceScript(o.optString("name"), o.optBoolean("enabled"), o.optString("path")))
        }
        return out
    }
    fun saveSources() {
        val arr = JSONArray()
        for (s in sources) arr.put(JSONObject().put("name", s.name).put("enabled", s.enabled).put("path", s.path))
        sp.edit().putString("sources", arr.toString()).apply()
    }

    // 在线歌曲缓存（喜欢/最近/歌单里的在线歌靠它还原 musicInfo）
    val onlineSongs: MutableMap<String, Song> = loadOnlineSongs()
    fun rememberOnline(song: Song) = rememberOnlineBatch(listOf(song))
    fun rememberOnlineBatch(songs: List<Song>) {
        var changed = false
        for (song in songs) if (song.isOnline) { onlineSongs[song.key()] = song; changed = true }
        if (!changed) return
        val arr = JSONArray()
        for (s in onlineSongs.values.take(600)) arr.put(JSONObject()
            .put("id", s.id).put("title", s.title).put("artist", s.artist)
            .put("album", s.album).put("durationMs", s.durationMs)
            .put("img", s.img).put("source", s.source).put("musicInfo", s.musicInfo))
        sp.edit().putString("onlineSongs", arr.toString()).apply()
    }
    // 已下载歌曲（文件在 filesDir/downloads，uri 为本地路径）
    val downloads: MutableList<Song> = loadDownloads()
    fun saveDownloads() {
        val arr = JSONArray()
        for (s in downloads) arr.put(JSONObject()
            .put("id", s.id).put("title", s.title).put("artist", s.artist)
            .put("album", s.album).put("durationMs", s.durationMs)
            .put("uri", s.uri).put("img", s.img))
        sp.edit().putString("downloads", arr.toString()).apply()
    }
    private fun loadDownloads(): MutableList<Song> {
        val out = mutableListOf<Song>()
        val arr = try { JSONArray(sp.getString("downloads", "[]") ?: "[]") }
            catch (e: Exception) { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val uri = o.optString("uri")
            if (uri.isEmpty() || !java.io.File(uri).exists()) continue // 文件没了不显示幽灵记录
            out.add(Song(o.optString("id"), o.optString("title"), o.optString("artist"),
                o.optString("album"), o.optLong("durationMs"), uri = uri, img = o.optString("img")))
        }
        return out
    }

    private fun loadOnlineSongs(): MutableMap<String, Song> {
        val out = mutableMapOf<String, Song>()
        val arr = try { JSONArray(sp.getString("onlineSongs", "[]") ?: "[]") }
            catch (e: Exception) { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val s = Song(o.optString("id"), o.optString("title"), o.optString("artist"),
                o.optString("album"), o.optLong("durationMs"), img = o.optString("img"),
                source = o.optString("source"), musicInfo = o.optString("musicInfo"))
            if (s.isOnline) out[s.key()] = s
        }
        return out
    }
}
