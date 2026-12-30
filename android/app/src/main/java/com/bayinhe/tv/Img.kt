package com.bayinhe.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** 封面图加载：统一升级大图 URL + 内存缓存（按大图 URL）+ 线程池，圆角裁切 */
object Img {
    // 必须按字节计 sizeOf，否则每张只算 1、缓存实际无上限，大封面多了 OOM 闪退
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var appCtx: Context? = null
    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    /**
     * 各平台封面小图 -> 大图（播放页大封面不糊）：
     * 网易云 music.126.net 加 ?param=600y600；QQ gtimg R300x300 -> R800x800；
     * 酷我 albumcover/120|240|500 -> /800；酷狗 stdmusic/{size}|数字 -> /800。
     * 已存的旧小图 URL（喜欢/最近/歌单）加载时也自动升级。
     */
    fun bigUrl(url: String): String {
        if (url.isEmpty() || url.startsWith("content://")) return url
        var u = url.replace("{size}", "800")
        when {
            u.contains("music.126.net") -> {
                u = u.substringBefore("?") + "?param=600y600"
            }
            u.contains("y.gtimg.cn") -> {
                u = u.replace(Regex("R\\d+x\\d+"), "R800x800")
            }
            u.contains("albumcover/") -> {
                u = u.replace(Regex("albumcover/\\d+/"), "albumcover/800/")
            }
            u.contains("imge.kugou.com") -> {
                u = u.replace(Regex("(stdmusic|soft/collection)/\\d+/"), "$1/800/")
            }
        }
        return u
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        // 超大图（如网易云原图 3000px）降采样到约 800，省内存不糊
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 800 && bounds.outHeight / (sample * 2) >= 800) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return try { trimWhiteBorder(bmp) } catch (e: Throwable) { bmp }
    }

    /** 裁掉封面源图自带的白边(左右/上下)，再中心裁方，填充容器不留白边 */
    private fun trimWhiteBorder(bmp: Bitmap): Bitmap {
        val w = bmp.width; val h = bmp.height
        if (w < 40 || h < 40) return bmp
        fun white(px: Int) = android.graphics.Color.red(px) > 242 &&
            android.graphics.Color.green(px) > 242 && android.graphics.Color.blue(px) > 242
        fun colWhite(x: Int): Boolean {
            var n = 0; var tot = 0; var y = 0
            while (y < h) { tot++; if (white(bmp.getPixel(x, y))) n++; y += 8 }
            return n >= tot * 0.98
        }
        fun rowWhite(y: Int): Boolean {
            var n = 0; var tot = 0; var x = 0
            while (x < w) { tot++; if (white(bmp.getPixel(x, y))) n++; x += 8 }
            return n >= tot * 0.98
        }
        var l = 0; while (l < w / 3 && colWhite(l)) l++
        var r = w - 1; while (r > w * 2 / 3 && colWhite(r)) r--
        var tp = 0; while (tp < h / 3 && rowWhite(tp)) tp++
        var bt = h - 1; while (bt > h * 2 / 3 && rowWhite(bt)) bt--
        if (l == 0 && r == w - 1 && tp == 0 && bt == h - 1) return bmp
        val cw = r - l + 1; val ch = bt - tp + 1
        val side = minOf(cw, ch)
        return Bitmap.createBitmap(bmp, l + (cw - side) / 2, tp + (ch - side) / 2, side, side)
    }

    /** 取封面 Bitmap（沉浸唱片模糊外圈用），走同一缓存 */
    fun loadBitmap(rawUrl: String, cb: (Bitmap?) -> Unit) {
        val url = bigUrl(rawUrl)
        cache.get(url)?.let { cb(it); return }
        pool.execute {
            val bmp = try {
                if (url.startsWith("content://")) {
                    appCtx?.contentResolver?.openInputStream(android.net.Uri.parse(url))
                        ?.use { decode(it.readBytes()) }
                } else {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000; conn.readTimeout = 10000
                    conn.setRequestProperty("User-Agent", HttpUtil.UA)
                    conn.inputStream.use { decode(it.readBytes()) }
                }
            } catch (e: Throwable) { null }
            if (bmp != null) cache.put(url, bmp)
            main.post { cb(bmp) }
        }
    }

    fun load(rawUrl: String, iv: ImageView, radiusPx: Int) {
        val url = bigUrl(rawUrl)
        iv.clipToOutline = true
        iv.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx.toFloat())
            }
        }
        iv.tag = url
        val hit = cache.get(url)
        if (hit != null) {
            iv.setImageBitmap(hit); iv.visibility = View.VISIBLE; return
        }
        iv.visibility = View.GONE
        pool.execute {
            val bmp = try {
                if (url.startsWith("content://")) {
                    // 本地音乐内嵌封面（MediaStore albumart）
                    appCtx?.contentResolver?.openInputStream(android.net.Uri.parse(url))
                        ?.use { decode(it.readBytes()) }
                } else {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000; conn.readTimeout = 10000
                    conn.setRequestProperty("User-Agent", HttpUtil.UA)
                    conn.inputStream.use { decode(it.readBytes()) }
                }
            } catch (e: Throwable) { null }
            if (bmp != null) {
                cache.put(url, bmp)
                main.post {
                    if (iv.tag == url) {
                        iv.setImageBitmap(bmp); iv.visibility = View.VISIBLE
                    }
                }
            }
        }
    }
}
