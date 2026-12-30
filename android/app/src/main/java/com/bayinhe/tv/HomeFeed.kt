package com.bayinhe.tv

import org.json.JSONObject
import java.net.URLDecoder

/**
 * 首页真实数据 + 歌单分享链接解析（公开接口，后台线程调用）。
 * 2026-12-29 本机出口实测：网易云榜单/推荐歌单、酷我榜单/推荐歌单、酷狗榜单均可达；
 * QQ 歌单接口本机返回空（与 QQ 搜索同为出口地区限制），按标准接口解析，电视国内网络复测。
 */
object HomeFeed {
    data class FeedPlaylist(val name: String, val count: Int, val cover: String,
                            val songs: List<Song>, val platform: String)
    data class Feed(val platform: String, val daily: List<FeedPlaylist>,
                    val ranks: List<FeedPlaylist>, val fetchedAt: Long)

    /** 按已启用音源支持的平台选数据源：网易云 > 酷我 > 酷狗 */
    fun pickPlatform(available: Set<String>): String? =
        listOf("wy", "kw", "kg").firstOrNull { it in available }

    fun fetch(platform: String): Feed = when (platform) {
        "wy" -> fetchWy(); "kw" -> fetchKw(); "kg" -> fetchKg()
        else -> throw Exception("平台不支持首页数据")
    }

    private fun parallel(tasks: List<() -> FeedPlaylist>): List<FeedPlaylist> {
        val out = arrayOfNulls<FeedPlaylist>(tasks.size)
        val threads = tasks.mapIndexed { i, t ->
            Thread { try { out[i] = t() } catch (e: Exception) { } }.apply { start() }
        }
        threads.forEach { it.join(25000) }
        return out.filterNotNull().filter { it.songs.isNotEmpty() }
    }

    // ---------- 网易云 ----------
    private fun wyPlaylist(id: Long, nameOverride: String = ""): FeedPlaylist {
        val root = JSONObject(HttpUtil.get(
            "https://music.163.com/api/playlist/detail?id=$id",
            mapOf("Referer" to "https://music.163.com")))
        val pl = root.optJSONObject("result") ?: root.optJSONObject("playlist")
            ?: throw Exception("网易云歌单解析失败")
        val tracks = pl.optJSONArray("tracks")
        val songs = mutableListOf<Song>()
        for (i in 0 until minOf(tracks?.length() ?: 0, 100)) {
            val t = tracks!!.optJSONObject(i) ?: continue
            wyTrack(t)?.let { songs.add(it) }
        }
        return FeedPlaylist(nameOverride.ifEmpty { pl.optString("name") },
            pl.optInt("trackCount", songs.size).takeIf { it > 0 } ?: songs.size,
            pl.optString("coverImgUrl"), songs, "wy")
    }

    fun wyTrack(t: JSONObject): Song? {
        val id = t.optLong("id"); if (id == 0L) return null
        val name = t.optString("name")
        val ar = t.optJSONArray("artists") ?: t.optJSONArray("ar")
        val singer = (0 until (ar?.length() ?: 0)).joinToString("、") {
            ar!!.optJSONObject(it)?.optString("name") ?: ""
        }
        val al = t.optJSONObject("album") ?: t.optJSONObject("al")
        val album = al?.optString("name") ?: ""
        val albumId = al?.optLong("id")?.toString() ?: ""
        val img = al?.optString("picUrl") ?: ""
        val sec = (t.optLong("duration").takeIf { it > 0 } ?: t.optLong("dt")) / 1000
        val types = mutableListOf<Pair<String, String>>()
        if (t.has("lMusic") && !t.isNull("lMusic")) types.add("128k" to "")
        if (t.has("hMusic") && !t.isNull("hMusic")) types.add("320k" to "")
        if (t.has("sqMusic") && !t.isNull("sqMusic")) types.add("flac" to "")
        if (types.isEmpty()) { types.add("128k" to ""); types.add("320k" to "") }
        val info = OnlineSearch.baseInfo("wy", id.toString(), name, singer, album, albumId, sec, img, types)
        return OnlineSearch.toSong(id.toString(), name, singer, album, sec, img, "wy", info)
    }

    private fun fetchWy(): Feed {
        val ranks = parallel(listOf(
            { wyPlaylist(3778678, "热歌榜") },
            { wyPlaylist(3779629, "新歌榜") },
            { wyPlaylist(19723756, "飙升榜") }
        ))
        if (ranks.isEmpty()) throw Exception("网易云榜单加载失败")
        // 每日推荐：平台推荐歌单（封面/歌数真实，点开拉歌单详情）
        val daily = try {
            val root = JSONObject(HttpUtil.get(
                "https://music.163.com/api/personalized/playlist?limit=5",
                mapOf("Referer" to "https://music.163.com")))
            val arr = root.optJSONArray("result")
            val metas = (0 until (arr?.length() ?: 0)).mapNotNull { arr!!.optJSONObject(it) }
            parallel(metas.map { m ->
                { wyPlaylist(m.optLong("id"), m.optString("name")) }
            })
        } catch (e: Exception) { emptyList() }
        return Feed("wy", daily.ifEmpty { ranks }, ranks, System.currentTimeMillis())
    }

    // ---------- 酷我 ----------
    private fun kwTrack(it: JSONObject): Song? {
        val rid = it.optString("id").ifEmpty {
            it.optString("MUSICRID").substringAfter("MUSIC_")
        }
        if (rid.isEmpty()) return null
        val name = OnlineSearch.decodeHtml(it.optString("name").ifEmpty { it.optString("NAME") })
        val singer = OnlineSearch.decodeHtml(it.optString("artist").ifEmpty { it.optString("ARTIST") })
        val album = OnlineSearch.decodeHtml(it.optString("album").ifEmpty { it.optString("ALBUM") })
        val albumId = it.optString("albumid").ifEmpty { it.optString("ALBUMID") }
        val sec = it.optString("song_duration").toLongOrNull()
            ?: it.optString("duration").toLongOrNull() ?: 0
        var img = it.optString("albumpic")
        if (img.isEmpty()) {
            val pic = it.optString("web_albumpic_short")
            if (pic.isNotEmpty()) img = "https://img1.kuwo.cn/star/albumcover/800/${pic.substringAfter("/")}"
        }
        img = img.replace(Regex("/(120|240|500)/"), "/800/")
        val types = mutableListOf<Pair<String, String>>()
        val minfo = it.optString("N_MINFO").ifEmpty { it.optString("MINFO") }
        for (part in minfo.split(";")) {
            val br = Regex("bitrate:(\\d+)").find(part)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val size = Regex("size:([^,]+)").find(part)?.groupValues?.get(1) ?: ""
            val t = when (br) { 128 -> "128k"; 320 -> "320k"; 2000 -> "flac"; else -> null }
            if (t != null && types.none { x -> x.first == t }) types.add(t to size)
        }
        if (types.isEmpty()) {
            val formats = it.optString("formats")
            if ("MP3128" in formats) types.add("128k" to "")
            if ("MP3H" in formats) types.add("320k" to "")
            if ("ALFLAC" in formats) types.add("flac" to "")
        }
        if (types.isEmpty()) types.add("128k" to "")
        val info = OnlineSearch.baseInfo("kw", rid, name, singer, album, albumId, sec, img, types)
        return OnlineSearch.toSong(rid, name, singer, album, sec, img, "kw", info)
    }

    private fun kwBang(id: Int, name: String): FeedPlaylist {
        val root = JSONObject(HttpUtil.get(
            "http://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&pn=0&rn=100&type=bang" +
                "&data=content&id=$id&show_copyright_off=0&pcmp4=1&isbang=1"))
        val list = root.optJSONArray("musiclist")
        val songs = mutableListOf<Song>()
        for (i in 0 until (list?.length() ?: 0)) {
            kwTrack(list!!.optJSONObject(i) ?: continue)?.let { songs.add(it) }
        }
        return FeedPlaylist(name, root.optString("num").toIntOrNull() ?: songs.size,
            root.optString("pic"), songs, "kw")
    }

    private fun fetchKw(): Feed {
        val ranks = parallel(listOf(
            { kwBang(16, "热歌榜") }, { kwBang(17, "新歌榜") }, { kwBang(93, "飙升榜") }
        ))
        if (ranks.isEmpty()) throw Exception("酷我榜单加载失败")
        val daily = try {
            val root = JSONObject(HttpUtil.get(
                "https://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList" +
                    "?loginUid=0&loginSid=0&appUid=76039576&pn=1&rn=5&order=hot"))
            val arr = root.optJSONObject("data")?.optJSONArray("data")
            val metas = (0 until (arr?.length() ?: 0)).mapNotNull { arr!!.optJSONObject(it) }
            parallel(metas.map { m ->
                {
                    val pid = m.optString("id")
                    val detail = JSONObject(HttpUtil.get(
                        "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=$pid&pn=0&rn=100" +
                            "&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1" +
                            "&vipver=MUSIC_9.0.5.0_W1&newver=1"))
                    val list = detail.optJSONArray("musiclist")
                    val songs = mutableListOf<Song>()
                    for (i in 0 until (list?.length() ?: 0)) {
                        kwTrack(list!!.optJSONObject(i) ?: continue)?.let { songs.add(it) }
                    }
                    FeedPlaylist(m.optString("name"),
                        m.optString("total").toIntOrNull() ?: songs.size,
                        m.optString("img"), songs, "kw")
                }
            })
        } catch (e: Exception) { emptyList() }
        return Feed("kw", daily.ifEmpty { ranks }, ranks, System.currentTimeMillis())
    }

    // ---------- 酷狗 ----------
    private fun kgRank(rankId: Int, name: String): FeedPlaylist {
        var body = HttpUtil.get(
            "http://mobilecdn.kugou.com/api/v3/rank/song?version=9108&ranktype=1&plat=0" +
                "&pagesize=100&area_code=1&page=1&volid=0&rankid=$rankId&with_res_tag=1")
        // 接口返回带 <!--KG_TAG_RES_START--> 包裹，截取 JSON 本体
        val start = body.indexOf('{'); val end = body.lastIndexOf('}')
        if (start >= 0 && end > start) body = body.substring(start, end + 1)
        val data = JSONObject(body).optJSONObject("data")
        val list = data?.optJSONArray("info")
        val songs = mutableListOf<Song>()
        for (i in 0 until (list?.length() ?: 0)) {
            val it = list!!.optJSONObject(i) ?: continue
            val hash = it.optString("hash"); if (hash.isEmpty()) continue
            val sname = OnlineSearch.decodeHtml(it.optString("songname"))
            val authors = it.optJSONArray("authors")
            var singer = (0 until (authors?.length() ?: 0)).joinToString("、") {
                authors!!.optJSONObject(it)?.optString("author_name") ?: ""
            }
            if (singer.isEmpty()) singer = OnlineSearch.decodeHtml(
                it.optString("filename").substringBefore(" - "))
            val album = OnlineSearch.decodeHtml(it.optString("remark"))
            val albumId = it.optString("album_id")
            val sec = it.optLong("duration")
            val img = it.optString("album_sizable_cover").replace("{size}", "800")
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
            val info = OnlineSearch.baseInfo("kg", songmid, sname, singer, album, albumId, sec, img, types)
            info.put("hash", hash); info.put("_types", typeHashes)
            songs.add(OnlineSearch.toSong(hash, sname, singer, album, sec, img, "kg", info))
        }
        return FeedPlaylist(name, data?.optInt("total", songs.size) ?: songs.size,
            songs.firstOrNull()?.img ?: "", songs, "kg")
    }

    private fun fetchKg(): Feed {
        val ranks = parallel(listOf(
            { kgRank(8888, "热歌榜") }, { kgRank(74534, "新歌榜") }, { kgRank(6666, "飙升榜") }
        ))
        if (ranks.isEmpty()) throw Exception("酷狗榜单加载失败")
        val daily = parallel(listOf(
            { kgRank(8888, "酷狗 TOP500") }, { kgRank(31308, "内地榜") },
            { kgRank(82831, "网络热歌榜") }, { kgRank(51341, "民谣榜") },
            { kgRank(33160, "电音榜") }
        ))
        return Feed("kg", daily.ifEmpty { ranks }, ranks, System.currentTimeMillis())
    }

    // ---------- 歌单分享链接解析 ----------
    data class Imported(val name: String, val songs: List<Song>, val platform: String)

    /** 解析 QQ/网易云歌单分享链接（后台线程）。失败抛 Exception 带可读原因 */
    fun parsePlaylistLink(raw: String): Imported {
        var link = raw.trim()
        // 从整段分享文案里抽 URL
        Regex("https?://[^\\s]+").find(link)?.let { link = it.value }
        if (link.isEmpty()) throw Exception("没粘贴链接")
        // 短链先展开（163cn.tv / c6.y.qq.com 等）
        if (!link.contains("music.163.com") && !link.contains("y.qq.com") &&
            !link.contains("qq.com")) {
            try { link = HttpUtil.resolve(link) } catch (e: Exception) { }
        }
        return when {
            link.contains("163.com") || link.contains("163cn") -> parseWyLink(link)
            link.contains("qq.com") -> parseQqLink(link)
            else -> throw Exception("只支持 QQ音乐 / 网易云的歌单分享链接")
        }
    }

    private fun parseWyLink(link: String): Imported {
        val id = Regex("playlist\\?id=(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("#/playlist/(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("playlist/(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("[?&]id=(\\d+)").find(link)?.groupValues?.get(1)
            ?: throw Exception("链接里没找到网易云歌单 ID，请粘贴完整分享链接")
        val pl = wyPlaylist(id.toLong())
        if (pl.songs.isEmpty()) throw Exception("歌单是空的或未公开，请把歌单设为公开再导入")
        return Imported(pl.name.ifEmpty { "网易云歌单" }, pl.songs, "wy")
    }

    private fun parseQqLink(link: String): Imported {
        val id = Regex("disstid=(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("taoge\\.html\\?id=(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("playlist/(\\d+)").find(link)?.groupValues?.get(1)
            ?: Regex("[?&]id=(\\d+)").find(link)?.groupValues?.get(1)
            ?: throw Exception("链接里没找到 QQ 歌单 ID，请粘贴完整分享链接")
        val root = JSONObject(HttpUtil.get(
            "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg" +
                "?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid=$id&g_tk=5381" +
                "&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8" +
                "&notice=0&platform=yqq.json&needNewCode=0",
            mapOf("Referer" to "https://y.qq.com")))
        val cd = root.optJSONArray("cdlist")?.optJSONObject(0)
            ?: throw Exception("QQ 歌单解析失败：歌单未公开或链接已失效")
        val list = cd.optJSONArray("songlist")
        val songs = mutableListOf<Song>()
        for (i in 0 until (list?.length() ?: 0)) {
            val it = list!!.optJSONObject(i) ?: continue
            val mid = it.optString("songmid").ifEmpty { it.optString("mid") }
            if (mid.isEmpty()) continue
            val name = OnlineSearch.decodeHtml(
                it.optString("songname").ifEmpty { it.optString("name") })
            val singers = it.optJSONArray("singer")
            val singer = (0 until (singers?.length() ?: 0)).joinToString("、") {
                singers!!.optJSONObject(it)?.optString("name") ?: ""
            }
            val album = OnlineSearch.decodeHtml(
                it.optString("albumname").ifEmpty {
                    it.optJSONObject("album")?.optString("name") ?: ""
                })
            val albumMid = it.optString("albummid").ifEmpty {
                it.optJSONObject("album")?.optString("mid") ?: ""
            }
            val albumId = it.optString("albumid").ifEmpty {
                it.optJSONObject("album")?.optLong("id")?.toString() ?: ""
            }
            val sec = it.optLong("interval")
            val img = if (albumMid.isNotEmpty())
                "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg" else ""
            val types = listOf("128k" to "", "320k" to "")
            val info = OnlineSearch.baseInfo("tx", mid, name, singer, album, albumId, sec, img, types)
            info.put("strMediaMid", it.optString("strMediaMid"))
            info.put("albumMid", albumMid)
            songs.add(OnlineSearch.toSong(mid, name, singer, album, sec, img, "tx", info))
        }
        if (songs.isEmpty()) throw Exception("QQ 歌单是空的或未公开，请把歌单设为公开再导入")
        val name = try {
            URLDecoder.decode(cd.optString("dissname"), "UTF-8")
        } catch (e: Exception) { cd.optString("dissname") }
        return Imported(name.ifEmpty { "QQ音乐歌单" }, songs, "tx")
    }
}
