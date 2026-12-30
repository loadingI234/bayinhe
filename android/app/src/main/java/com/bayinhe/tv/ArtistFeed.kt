package com.bayinhe.tv

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar

/**
 * 歌手页数据：专辑列表 + 热门歌曲（公开接口，后台线程调用）。
 * 2026-12-29 本机出口实测（周杰伦）：
 * - 网易云：歌手搜索 type=100 ✅、/api/artist/{id} 热门 50 首 ✅、/api/album/{id} 专辑歌曲 ✅；
 *   /api/artist/albums/{id} 本机出口返回 -460 风控（电视国内网络可能正常），
 *   失败时回退专辑搜索 type=10（按歌手 id 过滤）+ 热门歌曲按专辑聚合。
 * - 酷狗：search/singer ✅、singer/album ✅（49 张，封面/年份/歌数齐全）、
 *   singer/song ✅、album/song ✅。
 * - 酷我：歌手专辑接口 404，改歌曲搜索 100 首按专辑聚合（封面真图，歌数为已找到数）。
 */
object ArtistFeed {
    data class Album(val name: String, val id: String, val cover: String,
                     val year: String, val count: Int, val countExact: Boolean,
                     val platform: String, val songs: List<Song> = emptyList())
    data class Data(val name: String, val avatar: String, val platform: String,
                    val albums: List<Album>, val hot: List<Song>,
                    val albumTotal: Int, val songTotal: Int)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun yearOf(ms: Long): String {
        if (ms <= 0) return ""
        val c = Calendar.getInstance(); c.timeInMillis = ms
        return c.get(Calendar.YEAR).toString()
    }

    /** 按网易云 > 酷狗 > 酷我顺序，在音源支持的平台里找歌手页；全失败返回 null */
    fun fetch(available: Set<String>, artistName: String): Data? {
        val name = artistName.split("、", "&", ",", "，", "/").first().trim()
        if (name.isEmpty()) return null
        for (plat in listOf("wy", "kg", "kw")) {
            if (plat !in available) continue
            try {
                val d = when (plat) {
                    "wy" -> fetchWy(name); "kg" -> fetchKg(name); else -> fetchKw(name)
                }
                if (d != null && (d.albums.isNotEmpty() || d.hot.isNotEmpty())) return d
            } catch (e: Exception) { }
        }
        return null
    }

    /** 点专辑卡拉歌曲列表（后台线程）；已有 songs 的专辑直接返回 */
    fun albumSongs(album: Album): List<Song> {
        if (album.songs.isNotEmpty()) return album.songs
        return when (album.platform) {
            "wy" -> wyAlbumSongs(album.id, album.name, album.cover)
            "kg" -> kgAlbumSongs(album.id, album.name, album.cover)
            else -> emptyList()
        }
    }

    // ---------- 网易云 ----------
    private fun wyGet(url: String) = JSONObject(HttpUtil.get(url,
        mapOf("Referer" to "https://music.163.com")))

    private fun fetchWy(name: String): Data? {
        val root = wyGet("https://music.163.com/api/cloudsearch/pc?s=${enc(name)}" +
            "&type=100&offset=0&limit=10")
        val artists = root.optJSONObject("result")?.optJSONArray("artists") ?: return null
        var artist: JSONObject? = null
        for (i in 0 until artists.length()) {
            val a = artists.optJSONObject(i) ?: continue
            if (a.optString("name").equals(name, true)) { artist = a; break }
            if (artist == null) artist = a
        }
        artist ?: return null
        val aid = artist.optLong("id")
        if (aid == 0L) return null
        val realName = artist.optString("name").ifEmpty { name }
        val avatar = artist.optString("picUrl").ifEmpty { artist.optString("img1v1Url") }

        // 热门歌曲
        var hot: List<Song> = emptyList()
        var albumTotal = artist.optInt("albumSize")
        var songTotal = artist.optInt("musicSize")
        try {
            val detail = wyGet("https://music.163.com/api/artist/$aid")
            val arr = detail.optJSONArray("hotSongs")
            val list = mutableListOf<Song>()
            for (i in 0 until (arr?.length() ?: 0)) {
                HomeFeed.wyTrack(arr!!.optJSONObject(i) ?: continue)?.let { list.add(it) }
            }
            hot = list
            detail.optJSONObject("artist")?.let {
                albumTotal = it.optInt("albumSize", albumTotal)
                songTotal = it.optInt("musicSize", songTotal)
            }
        } catch (e: Exception) { }

        // 专辑：歌手专辑接口优先（本机出口 -460 风控时走回退）
        val albums = mutableListOf<Album>()
        try {
            val r = wyGet("https://music.163.com/api/artist/albums/$aid?limit=50&offset=0")
            val arr = r.optJSONArray("hotAlbums")
            for (i in 0 until (arr?.length() ?: 0)) {
                val a = arr!!.optJSONObject(i) ?: continue
                val id = a.optLong("id"); if (id == 0L) continue
                albums.add(Album(a.optString("name"), id.toString(),
                    a.optString("picUrl"), yearOf(a.optLong("publishTime")),
                    a.optInt("size"), true, "wy"))
            }
        } catch (e: Exception) { }
        if (albums.isEmpty()) {
            // 回退1：专辑搜索按歌手 id 过滤
            try {
                val r = wyGet("https://music.163.com/api/cloudsearch/pc?s=${enc(realName)}" +
                    "&type=10&offset=0&limit=50")
                val arr = r.optJSONObject("result")?.optJSONArray("albums")
                for (i in 0 until (arr?.length() ?: 0)) {
                    val a = arr!!.optJSONObject(i) ?: continue
                    if (a.optJSONObject("artist")?.optLong("id") != aid) continue
                    val id = a.optLong("id"); if (id == 0L) continue
                    albums.add(Album(a.optString("name"), id.toString(),
                        a.optString("picUrl"), yearOf(a.optLong("publishTime")),
                        a.optInt("size"), true, "wy"))
                }
            } catch (e: Exception) { }
            // 回退2：热门歌曲按专辑聚合补齐（封面真图，歌数为热门中已找到数）
            val seen = albums.map { it.id }.toMutableSet()
            val grouped = hot.filter { it.album.isNotEmpty() }
                .groupBy { it.album }
            for ((albumName, songs) in grouped) {
                val info = try { JSONObject(songs.first().musicInfo) } catch (e: Exception) { null }
                val albumId = info?.optString("albumId") ?: ""
                if (albumId.isNotEmpty() && albumId in seen) continue
                if (albumId.isNotEmpty()) seen.add(albumId)
                albums.add(Album(albumName, albumId, songs.first().img, "",
                    songs.size, false, "wy", songs))
            }
            albums.sortByDescending { it.year }
        }
        if (albums.isEmpty() && hot.isEmpty()) return null
        return Data(realName, avatar, "wy", albums, hot, albumTotal, songTotal)
    }

    private fun wyAlbumSongs(albumId: String, albumName: String, cover: String): List<Song> {
        if (albumId.isEmpty()) return emptyList()
        val root = wyGet("https://music.163.com/api/album/$albumId")
        val al = root.optJSONObject("album") ?: return emptyList()
        val name = al.optString("name").ifEmpty { albumName }
        val pic = al.optString("picUrl").ifEmpty { cover }
        val arr = al.optJSONArray("songs")
        val out = mutableListOf<Song>()
        for (i in 0 until (arr?.length() ?: 0)) {
            val s = HomeFeed.wyTrack(arr!!.optJSONObject(i) ?: continue) ?: continue
            out.add(s.copy(album = s.album.ifEmpty { name },
                img = s.img.ifEmpty { pic }))
        }
        return out
    }

    // ---------- 酷狗 ----------
    private fun kgSong(it: JSONObject, albumName: String = "", cover: String = ""): Song? {
        val hash = it.optString("hash"); if (hash.isEmpty()) return null
        val filename = OnlineSearch.decodeHtml(it.optString("filename"))
        var name = OnlineSearch.decodeHtml(it.optString("songname"))
        var singer = OnlineSearch.decodeHtml(it.optString("singername"))
        if (name.isEmpty() && filename.contains(" - ")) {
            singer = singer.ifEmpty { filename.substringBefore(" - ").trim() }
            name = filename.substringAfter(" - ").trim()
        }
        if (name.isEmpty()) name = filename
        val authors = it.optJSONArray("authors")
        if (singer.isEmpty() && authors != null && authors.length() > 0) {
            singer = (0 until authors.length()).joinToString("、") {
                authors.optJSONObject(it)?.optString("author_name") ?: ""
            }
        }
        val album = OnlineSearch.decodeHtml(it.optString("album_name"))
            .ifEmpty { OnlineSearch.decodeHtml(it.optString("remark")) }
            .ifEmpty { albumName }
        val albumId = it.optString("album_id")
        val sec = it.optLong("duration")
        var img = it.optJSONObject("trans_param")?.optString("union_cover")
            ?.replace("{size}", "800") ?: ""
        if (img.isEmpty()) img = cover
        fun sizeStr(bytes: Long) = if (bytes > 0) "%.2fMB".format(bytes / 1048576.0) else ""
        val types = mutableListOf<Pair<String, String>>()
        val typeHashes = JSONObject()
        fun addType(t: String, h: String, size: Long) {
            if (h.isEmpty()) return
            types.add(t to sizeStr(size))
            typeHashes.put(t, JSONObject().put("hash", h).put("size", sizeStr(size)))
        }
        addType("128k", hash, it.optLong("filesize"))
        addType("320k", it.optString("320hash"), it.optLong("320filesize"))
        addType("flac", it.optString("sqhash"), it.optLong("sqfilesize"))
        if (types.isEmpty()) types.add("128k" to "")
        val songmid = it.optLong("audio_id").toString()
        val info = OnlineSearch.baseInfo("kg", songmid, name, singer, album, albumId, sec, img, types)
        info.put("hash", hash); info.put("_types", typeHashes)
        return OnlineSearch.toSong(hash, name, singer, album, sec, img, "kg", info)
    }

    private fun fetchKg(name: String): Data? {
        val root = JSONObject(HttpUtil.get(
            "http://mobilecdn.kugou.com/api/v3/search/singer?format=json" +
                "&keyword=${enc(name)}&page=1&pagesize=10&showtype=1"))
        val arr = root.optJSONArray("data") ?: return null
        var singerId = 0L; var realName = name
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (a.optString("singername").equals(name, true)) {
                singerId = a.optLong("singerid"); realName = a.optString("singername"); break
            }
            if (singerId == 0L) {
                singerId = a.optLong("singerid"); realName = a.optString("singername").ifEmpty { name }
            }
        }
        if (singerId == 0L) return null
        val albums = mutableListOf<Album>()
        var albumTotal = 0
        try {
            val r = JSONObject(HttpUtil.get(
                "http://mobilecdn.kugou.com/api/v3/singer/album?format=json" +
                    "&singerid=$singerId&page=1&pagesize=50"))
            val data = r.optJSONObject("data")
            albumTotal = data?.optInt("total") ?: 0
            val info = data?.optJSONArray("info")
            for (i in 0 until (info?.length() ?: 0)) {
                val a = info!!.optJSONObject(i) ?: continue
                val id = a.optLong("albumid"); if (id == 0L) continue
                albums.add(Album(OnlineSearch.decodeHtml(a.optString("albumname")),
                    id.toString(),
                    a.optString("imgurl").replace("{size}", "800"),
                    a.optString("publishtime").take(4),
                    a.optInt("songcount"), true, "kg"))
            }
        } catch (e: Exception) { }
        var hot: List<Song> = emptyList()
        var songTotal = 0
        try {
            val r = JSONObject(HttpUtil.get(
                "http://mobilecdn.kugou.com/api/v3/singer/song?format=json" +
                    "&singerid=$singerId&page=1&pagesize=30"))
            val data = r.optJSONObject("data")
            songTotal = data?.optInt("total") ?: 0
            val info = data?.optJSONArray("info")
            val list = mutableListOf<Song>()
            for (i in 0 until (info?.length() ?: 0)) {
                kgSong(info!!.optJSONObject(i) ?: continue)?.let { list.add(it) }
            }
            hot = list
        } catch (e: Exception) { }
        if (albums.isEmpty() && hot.isEmpty()) return null
        val avatar = albums.firstOrNull()?.cover ?: hot.firstOrNull()?.img ?: ""
        return Data(realName, avatar, "kg", albums, hot,
            if (albumTotal > 0) albumTotal else albums.size, songTotal)
    }

    private fun kgAlbumSongs(albumId: String, albumName: String, cover: String): List<Song> {
        if (albumId.isEmpty()) return emptyList()
        val root = JSONObject(HttpUtil.get(
            "http://mobilecdn.kugou.com/api/v3/album/song?format=json" +
                "&albumid=$albumId&page=1&pagesize=100"))
        val info = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until info.length()) {
            kgSong(info.optJSONObject(i) ?: continue, albumName, cover)?.let { out.add(it) }
        }
        return out
    }

    // ---------- 酷我（无专辑接口：歌曲搜索按专辑聚合） ----------
    private fun fetchKw(name: String): Data? {
        val songs = OnlineSearch.search("kw", name, 100)
            .filter { it.artist.contains(name) || name.contains(it.artist) }
        if (songs.isEmpty()) return null
        val albums = songs.filter { it.album.isNotEmpty() }
            .groupBy { it.album }
            .map { (albumName, list) ->
                val info = try { JSONObject(list.first().musicInfo) } catch (e: Exception) { null }
                Album(albumName, info?.optString("albumId") ?: "",
                    list.first().img, "", list.size, false, "kw", list)
            }
            .sortedByDescending { it.count }
        return Data(name, songs.firstOrNull()?.img ?: "", "kw",
            albums, songs.take(30), albums.size, songs.size)
    }
}
