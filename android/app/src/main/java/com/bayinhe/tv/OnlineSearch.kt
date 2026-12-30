package com.bayinhe.tv

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 通用 HTTP（LX 桥与平台搜索共用），后台线程调用 */
object HttpUtil {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    data class Resp(val code: Int, val headers: Map<String, String>, val body: String)

    fun request(urlStr: String, method: String = "GET",
                headers: Map<String, String> = emptyMap(),
                body: ByteArray? = null, timeoutMs: Int = 15000): Resp {
        var url = URL(urlStr)
        var hops = 0
        while (true) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs; readTimeout = timeoutMs
                instanceFollowRedirects = false
                requestMethod = method.uppercase()
                setRequestProperty("User-Agent", UA)
                for ((k, v) in headers) {
                    if (!k.equals("User-Agent", true)) setRequestProperty(k, v)
                    else setRequestProperty("User-Agent", v)
                }
                if (body != null) {
                    doOutput = true
                    if (getRequestProperty("Content-Type") == null)
                        setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    outputStream.use { it.write(body) }
                }
            }
            val code = conn.responseCode
            if (code in 301..308 && code != 304 && method.equals("GET", true)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty() || ++hops > 5) return Resp(code, emptyMap(), "")
                url = URL(url, loc)
                continue
            }
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val bytes = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 8 * 1024 * 1024) break
                }
                out.toByteArray()
            } ?: ByteArray(0)
            val hdrs = HashMap<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v.isNotEmpty()) hdrs[k.lowercase()] = v.joinToString(", ")
            }
            conn.disconnect()
            return Resp(code, hdrs, String(bytes, Charsets.UTF_8))
        }
    }

    /** 展开短链：跟随重定向返回最终地址（不下载正文） */
    fun resolve(urlStr: String): String {
        var url = java.net.URL(urlStr)
        var hops = 0
        while (hops++ < 6) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 10000
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", UA)
            }
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            if (code in 301..308 && code != 304 && !loc.isNullOrEmpty()) {
                url = java.net.URL(url, loc); continue
            }
            break
        }
        return url.toString()
    }

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000): String {
        val r = request(url, "GET", headers, null, timeoutMs)
        if (r.code != 200) throw Exception("HTTP ${r.code}")
        return r.body
    }
}

/**
 * 平台公开搜索接口（LX 规范组装 musicInfo）。
 * kw 酷我 / wy 网易云 / tx QQ音乐 / kg 酷狗 / mg 咪咕。
 * 2026-12-29 本机出口实测：kw、wy、kg(移动端) 正常；tx 返回 500、mg 无数据
 * （疑似出口地区限制，电视国内网络按标准接口请求）。
 */
object OnlineSearch {
    val platformName = mapOf(
        "kw" to "酷我", "wy" to "网易云", "tx" to "QQ音乐", "kg" to "酷狗", "mg" to "咪咕")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun interval(sec: Long) = "%02d:%02d".format(sec / 60, sec % 60)
    fun decodeHtml(s: String) = s.replace("&amp;", "&").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        .replace(Regex("<[^>]+>"), "")

    fun baseInfo(source: String, songmid: String, name: String, singer: String,
                         albumName: String, albumId: String, sec: Long, img: String,
                         types: List<Pair<String, String>>): JSONObject {
        val typesArr = JSONArray()
        val typesObj = JSONObject()
        for ((t, size) in types) {
            typesArr.put(JSONObject().put("type", t).put("size", size))
            typesObj.put(t, JSONObject().put("size", size))
        }
        return JSONObject()
            .put("name", name).put("singer", singer).put("source", source)
            .put("songmid", songmid).put("albumName", albumName).put("albumId", albumId)
            .put("interval", interval(sec)).put("img", img)
            .put("types", typesArr).put("_types", typesObj).put("typeUrl", JSONObject())
    }

    fun toSong(id: String, title: String, artist: String, album: String,
                       sec: Long, img: String, source: String, info: JSONObject) =
        Song(id, title, artist, album, sec * 1000, img = img, source = source,
            musicInfo = info.toString())

    /**
     * 拼音首字母扩展：平台建议词接口把 jn 扩成中文词（江南/渐暖…）。
     * 网易云 suggest + QQ smartbox，取含中文的歌名/歌手名，去重最多 4 个。
     */
    fun suggestTerms(keyword: String): List<String> {
        val terms = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        fun add(t: String) {
            val v = t.trim()
            if (v.isNotEmpty() && v.any { it in '\u4e00'..'\u9fff' }) terms.add(v)
        }
        // 网易云 suggest + QQ smartbox 并行，不再串行等
        val t1 = Thread { try {
            val root = JSONObject(HttpUtil.get(
                "https://music.163.com/api/search/suggest/web?s=${enc(keyword)}",
                mapOf("Referer" to "https://music.163.com"), 4000))
            val r = root.optJSONObject("result")
            for (key in listOf("songs", "artists", "albums")) {
                val arr = r?.optJSONArray(key) ?: continue
                for (i in 0 until minOf(arr.length(), 4))
                    add(arr.optJSONObject(i)?.optString("name") ?: "")
            }
        } catch (e: Exception) { } }
        val t2 = Thread { try {
            val root = JSONObject(HttpUtil.get(
                "https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?key=${enc(keyword)}&format=json",
                emptyMap(), 4000))
            val d = root.optJSONObject("data")
            for (key in listOf("song", "singer", "album")) {
                val arr = d?.optJSONObject(key)?.optJSONArray("itemlist") ?: continue
                for (i in 0 until minOf(arr.length(), 4)) {
                    add(arr.optJSONObject(i)?.optString("name") ?: "")
                    add(arr.optJSONObject(i)?.optString("singer") ?: "")
                }
            }
        } catch (e: Exception) { } }
        t1.start(); t2.start(); t1.join(4500); t2.join(4500)
        return synchronized(terms) { terms.take(4) }
    }

    fun search(source: String, keyword: String, limit: Int = 20): List<Song> = when (source) {
        "kw" -> searchKw(keyword, limit)
        "wy" -> searchWy(keyword, limit)
        "tx" -> searchTx(keyword, limit)
        "kg" -> searchKg(keyword, limit)
        "mg" -> searchMg(keyword, limit)
        else -> emptyList()
    }

    // ---------- 酷我 ----------
    private fun searchKw(keyword: String, limit: Int): List<Song> {
        val url = "http://search.kuwo.cn/r.s?client=kt&all=${enc(keyword)}&pn=0&rn=$limit" +
            "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1" +
            "&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1"
        val root = JSONObject(HttpUtil.get(url, emptyMap(), 6000))
        val list = root.optJSONArray("abslist") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val rid = it.optString("MUSICRID").substringAfter("MUSIC_")
            if (rid.isEmpty()) continue
            val name = decodeHtml(it.optString("NAME"))
            val singer = decodeHtml(it.optString("ARTIST"))
            val album = decodeHtml(it.optString("ALBUM"))
            val sec = it.optString("DURATION").toLongOrNull() ?: 0
            val pic = it.optString("web_albumpic_short")
            val img = if (pic.isNotEmpty())
                "https://img1.kuwo.cn/star/albumcover/800/${pic.substringAfter("/")}" else ""
            val types = mutableListOf<Pair<String, String>>()
            val minfo = it.optString("N_MINFO").ifEmpty { it.optString("MINFO") }
            for (part in minfo.split(";")) {
                val br = Regex("bitrate:(\\d+)").find(part)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val size = Regex("size:([^,]+)").find(part)?.groupValues?.get(1) ?: ""
                val t = when (br) { 128 -> "128k"; 320 -> "320k"; 2000 -> "flac"; else -> null }
                if (t != null && types.none { it.first == t }) types.add(t to size)
            }
            if (types.isEmpty()) types.add("128k" to "")
            val info = baseInfo("kw", rid, name, singer, album,
                it.optString("ALBUMID"), sec, img, types)
            out.add(toSong(rid, name, singer, album, sec, img, "kw", info))
        }
        return out
    }

    // ---------- 网易云 ----------
    private fun searchWy(keyword: String, limit: Int): List<Song> {
        val url = "https://music.163.com/api/cloudsearch/pc?s=${enc(keyword)}&type=1&offset=0&limit=$limit"
        val root = JSONObject(HttpUtil.get(url, mapOf("Referer" to "https://music.163.com"), 6000))
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until songs.length()) {
            val it = songs.optJSONObject(i) ?: continue
            val id = it.optLong("id").toString()
            val name = it.optString("name")
            val ar = it.optJSONArray("ar")
            val singer = (0 until (ar?.length() ?: 0)).joinToString("、") {
                ar!!.optJSONObject(it)?.optString("name") ?: ""
            }
            val al = it.optJSONObject("al")
            val album = al?.optString("name") ?: ""
            val albumId = al?.optLong("id")?.toString() ?: ""
            val img = al?.optString("picUrl") ?: ""
            val sec = it.optLong("dt") / 1000
            val types = mutableListOf<Pair<String, String>>()
            val charges = it.optJSONObject("privilege")?.optJSONArray("chargeInfoList")
            if (charges != null) for (j in 0 until charges.length()) {
                val rate = charges.optJSONObject(j)?.optInt("rate") ?: continue
                val t = when (rate) { 128000 -> "128k"; 320000 -> "320k"; 999000 -> "flac"; else -> null }
                if (t != null && types.none { it.first == t }) types.add(t to "")
            }
            if (types.isEmpty()) { types.add("128k" to ""); types.add("320k" to "") }
            val info = baseInfo("wy", id, name, singer, album, albumId, sec, img, types)
            out.add(toSong(id, name, singer, album, sec, img, "wy", info))
        }
        return out
    }

    // ---------- QQ音乐 ----------
    private fun searchTx(keyword: String, limit: Int): List<Song> {
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?ct=24&qqmusic_ver=1298" +
            "&new_json=1&remoteplace=txt.yqq.song&searchid=123&t=0&aggr=1&cr=1&catZhida=1" +
            "&lossless=0&flag_qc=0&p=1&n=$limit&w=${enc(keyword)}&g_tk=997034911&loginUin=0" +
            "&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0"
        val root = JSONObject(HttpUtil.get(url, mapOf("Referer" to "https://y.qq.com"), 6000))
        val list = root.optJSONObject("data")?.optJSONObject("song")
            ?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val mid = it.optString("mid")
            if (mid.isEmpty()) continue
            val name = decodeHtml(it.optString("name"))
            val singers = it.optJSONArray("singer")
            val singer = (0 until (singers?.length() ?: 0)).joinToString("、") {
                singers!!.optJSONObject(it)?.optString("name") ?: ""
            }
            val albumObj = it.optJSONObject("album")
            val album = albumObj?.optString("name") ?: ""
            val albumMid = albumObj?.optString("mid") ?: ""
            val albumId = albumObj?.optLong("id")?.toString() ?: ""
            val sec = it.optLong("interval")
            val img = if (albumMid.isNotEmpty())
                "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg" else ""
            val file = it.optJSONObject("file")
            val types = mutableListOf<Pair<String, String>>()
            fun sizeStr(bytes: Long) = if (bytes > 0) "%.2fMB".format(bytes / 1048576.0) else ""
            if ((file?.optLong("size_128mp3") ?: 0) > 0)
                types.add("128k" to sizeStr(file!!.optLong("size_128mp3")))
            if ((file?.optLong("size_320mp3") ?: 0) > 0)
                types.add("320k" to sizeStr(file!!.optLong("size_320mp3")))
            if ((file?.optLong("size_flac") ?: 0) > 0)
                types.add("flac" to sizeStr(file!!.optLong("size_flac")))
            if (types.isEmpty()) types.add("128k" to "")
            val info = baseInfo("tx", mid, name, singer, album, albumId, sec, img, types)
            info.put("strMediaMid", file?.optString("media_mid") ?: "")
            info.put("albumMid", albumMid)
            out.add(toSong(mid, name, singer, album, sec, img, "tx", info))
        }
        return out
    }

    // ---------- 酷狗（移动端接口） ----------
    private fun searchKg(keyword: String, limit: Int): List<Song> {
        val url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json" +
            "&keyword=${enc(keyword)}&page=1&pagesize=$limit&showtype=1"
        val root = JSONObject(HttpUtil.get(url, emptyMap(), 6000))
        val list = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val hash = it.optString("hash")
            if (hash.isEmpty()) continue
            val name = decodeHtml(it.optString("songname"))
            val singer = decodeHtml(it.optString("singername"))
            val album = decodeHtml(it.optString("album_name"))
            val albumId = it.optString("album_id")
            val sec = it.optLong("duration")
            val cover = it.optJSONObject("trans_param")?.optString("union_cover") ?: ""
            val img = cover.replace("{size}", "800")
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
            val info = baseInfo("kg", songmid, name, singer, album, albumId, sec, img, types)
            info.put("hash", hash)
            info.put("_types", typeHashes)
            out.add(toSong(hash, name, singer, album, sec, img, "kg", info))
        }
        return out
    }

    // ---------- 咪咕（尽力而为，接口对请求头敏感） ----------
    private fun searchMg(keyword: String, limit: Int): List<Song> {
        val sw = enc("{\"song\":1,\"album\":0,\"singer\":0,\"tagSong\":1,\"mvSong\":0,\"songlist\":0,\"bestShow\":1}")
        val url = "https://pd.musicapp.migu.cn/MIGUM3.0/v1.0/content/search_all.do" +
            "?isCopyright=1&isCorrect=1&searchSwitch=$sw&pageSize=$limit&pageNo=1&sort=1&text=${enc(keyword)}"
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; U; Android 11.0.0; zh-cn; MI 11 Build/OPR1.170623.032) " +
                "AppleWebKit/534.30 (KHTML, like Gecko) Version/4.0 Mobile Safari/534.30",
            "channel" to "0146921")
        val root = JSONObject(HttpUtil.get(url, headers, 6000))
        val resultList = root.optJSONObject("songResultData")
            ?.optJSONArray("resultList") ?: return emptyList()
        val out = mutableListOf<Song>()
        for (i in 0 until resultList.length()) {
            val songs = resultList.optJSONObject(i)?.optJSONArray("songList") ?: continue
            for (j in 0 until songs.length()) {
                val it = songs.optJSONObject(j) ?: continue
                val copyrightId = it.optString("copyrightId")
                val songId = it.optString("songId")
                if (copyrightId.isEmpty() && songId.isEmpty()) continue
                val name = decodeHtml(it.optString("name"))
                val singers = it.optJSONArray("singerList")
                val singer = (0 until (singers?.length() ?: 0)).joinToString("、") {
                    singers!!.optJSONObject(it)?.optString("name") ?: ""
                }
                val album = it.optString("album")
                val albumId = it.optString("albumId")
                val img = it.optString("img3").ifEmpty { it.optString("img2") }
                    .ifEmpty { it.optString("img1") }
                val sec = it.optLong("duration")
                val types = mutableListOf<Pair<String, String>>()
                val rates = it.optJSONArray("rateFormats")
                if (rates != null) for (k in 0 until rates.length()) {
                    val f = rates.optJSONObject(k) ?: continue
                    val t = when (f.optString("formatType")) {
                        "PQ" -> "128k"; "HQ" -> "320k"; "SQ" -> "flac"; else -> null
                    }
                    if (t != null && types.none { it.first == t }) types.add(t to "")
                }
                if (types.isEmpty()) types.add("128k" to "")
                val info = baseInfo("mg", songId, name, singer, album, albumId, sec, img, types)
                info.put("copyrightId", copyrightId)
                out.add(toSong(copyrightId.ifEmpty { songId }, name, singer, album, sec, img, "mg", info))
            }
        }
        return out
    }

    // ---------- 歌词 ----------
    /** 返回 (时间ms, 原文, 译文) 列表，拿不到返回空 */
    fun lyrics(song: Song): List<Triple<Long, String, String>> {
        val info = try { JSONObject(song.musicInfo) } catch (e: Exception) { JSONObject() }
        val mid = info.optString("songmid")
        return try {
            when (song.source) {
                "wy" -> {
                    val root = JSONObject(HttpUtil.get(
                        "https://music.163.com/api/song/lyric?id=$mid&lv=-1&kv=-1&tv=-1",
                        mapOf("Referer" to "https://music.163.com")))
                    val lrc = root.optJSONObject("lrc")?.optString("lyric") ?: ""
                    val tlyric = root.optJSONObject("tlyric")?.optString("lyric") ?: ""
                    mergeLrc(parseLrc(lrc), parseLrc(tlyric))
                }
                "kw" -> {
                    val root = JSONObject(HttpUtil.get(
                        "http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=$mid"))
                    val list = root.optJSONObject("data")?.optJSONArray("lrclist")
                        ?: return emptyList()
                    (0 until list.length()).mapNotNull { i ->
                        val o = list.optJSONObject(i) ?: return@mapNotNull null
                        val t = (o.optString("time").toDoubleOrNull() ?: return@mapNotNull null)
                        Triple((t * 1000).toLong(), o.optString("lineLyric"), "")
                    }.filter { it.second.isNotBlank() }
                }
                "tx" -> {
                    val root = JSONObject(HttpUtil.get(
                        "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                            "?songmid=$mid&format=json&nobase64=1",
                        mapOf("Referer" to "https://y.qq.com/portal/player.html")))
                    mergeLrc(parseLrc(root.optString("lyric")), parseLrc(root.optString("trans")))
                }
                else -> emptyList()
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun parseLrc(lrc: String): List<Pair<Long, String>> {
        if (lrc.isBlank()) return emptyList()
        val re = Regex("\\[(\\d+):(\\d+(?:\\.\\d+)?)]")
        val out = mutableListOf<Pair<Long, String>>()
        for (line in lrc.lines()) {
            val matches = re.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(re, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toDoubleOrNull() ?: continue
                out.add(((min * 60 + sec) * 1000).toLong() to text)
            }
        }
        return out.sortedBy { it.first }
    }

    private fun mergeLrc(main: List<Pair<Long, String>>,
                         trans: List<Pair<Long, String>>): List<Triple<Long, String, String>> {
        val tmap = trans.toMap()
        return main.map { (t, text) ->
            val tr = tmap[t] ?: trans.minByOrNull { Math.abs(it.first - t) }
                ?.takeIf { Math.abs(it.first - t) < 500 }?.second ?: ""
            Triple(t, text, tr)
        }
    }
}
