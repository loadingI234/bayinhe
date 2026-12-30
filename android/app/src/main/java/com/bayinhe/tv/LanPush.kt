package com.bayinhe.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/** 电视局域网 IP（优先 wlan/eth 的私有 IPv4），拿不到返回 null */
fun lanIp(): String? {
    data class Cand(val ip: String, val score: Int)
    val cands = mutableListOf<Cand>()
    try {
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            val name = ni.name.lowercase()
            var score = when {
                name.startsWith("wlan") || name.startsWith("eth") -> 30
                name.startsWith("ap") || name.startsWith("p2p") -> 5
                else -> 10
            }
            for (addr in ni.inetAddresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress || !addr.isSiteLocalAddress) continue
                val ip = addr.hostAddress ?: continue
                val s = score + when {
                    ip.startsWith("192.168.") -> 3
                    ip.startsWith("10.") -> 2
                    else -> 1
                }
                cands.add(Cand(ip, s))
            }
        }
    } catch (e: Exception) { }
    return cands.maxByOrNull { it.score }?.ip
}

/** 把文本编码成二维码 Bitmap（白底黑码，含 4 模块静区） */
fun qrBitmap(text: String, sizePx: Int): Bitmap {
    val m = Qr.encode(text)
    val n = m.size
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.WHITE)
    val paint = Paint().apply { color = Color.BLACK }
    val cell = sizePx.toFloat() / (n + 8)
    for (y in 0 until n) for (x in 0 until n) if (m[y][x]) {
        val l = (x + 4) * cell; val t = (y + 4) * cell
        canvas.drawRect(l, t, l + cell + 1f, t + cell + 1f, paint)
    }
    return bmp
}

/**
 * 扫码推送本地 HTTP 服务（ServerSocket 手写，零依赖）。
 * 手机扫码打开页面：上传音源 .js / 粘贴音源链接让电视下载 / 推送搜索文字。
 * 回调在服务线程触发，调用方需切回主线程更新 UI。
 */
class LanServer(
    private val onUpload: (filename: String, data: ByteArray) -> Boolean,
    private val onSearch: (query: String) -> Unit,
    private val onLink: (url: String) -> Pair<Boolean, String>,
    private val onPlaylist: (url: String) -> Pair<Boolean, String> = { false to "不支持" },
    private val onTheme: (filename: String, data: ByteArray) -> Boolean = { _, _ -> false }
) {
    @Volatile private var server: ServerSocket? = null
    var port: Int = 0
        private set
    val running: Boolean get() = server != null

    /** 从 8899 起找空闲端口启动，成功返回端口，失败返回 0 */
    fun start(): Int {
        if (running) return port
        for (p in 8899..8909) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(p))
                server = ss; port = p
                Thread({ acceptLoop(ss) }, "bayinhe-lan").apply { isDaemon = true }.start()
                return p
            } catch (e: Exception) { /* 端口被占，换下一个 */ }
        }
        return 0
    }

    fun stop() {
        try { server?.close() } catch (e: Exception) { }
        server = null; port = 0
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            try {
                val socket = ss.accept()
                Thread({ handle(socket) }, "bayinhe-lan-req").apply { isDaemon = true }.start()
            } catch (e: Exception) {
                if (ss.isClosed) break
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 20000
            val input = socket.getInputStream()
            val headerBytes = readUntilHeaderEnd(input) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length > 16 * 1024 * 1024) {
                respond(socket, 413, resultPage("文件太大了", "音源脚本请控制在 5MB 以内，背景图片请控制在 15MB 以内。"))
                return
            }
            val body = readExact(input, length)
            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(socket, 200, homePage())
                method == "GET" && path == "/favicon.ico" ->
                    respond(socket, 204, "")
                method == "POST" && path == "/search" -> {
                    val q = parseForm(body)["q"]?.trim().orEmpty()
                    if (q.isEmpty()) respond(socket, 400, resultPage("没输入内容", "请输入歌名、歌手或拼音首字母再推送。"))
                    else {
                        onSearch(q)
                        respond(socket, 200, resultPage("已推送到电视", "搜索「${esc(q)}」已显示在电视上。"))
                    }
                }
                method == "POST" && path == "/link" -> {
                    val url = parseForm(body)["url"]?.trim().orEmpty()
                    if (url.isEmpty()) respond(socket, 400, resultPage("没粘贴链接", "请粘贴音源 .js 直链再提交。"))
                    else {
                        val (ok, msg) = onLink(url)
                        if (ok) respond(socket, 200, resultPage("导入成功", esc(msg)))
                        else respond(socket, 400, resultPage("导入失败", esc(msg)))
                    }
                }
                method == "POST" && path == "/playlist" -> {
                    val url = parseForm(body)["url"]?.trim().orEmpty()
                    if (url.isEmpty()) respond(socket, 400, resultPage("没粘贴链接", "请粘贴 QQ音乐 / 网易云歌单分享链接再提交。"))
                    else {
                        val (ok, msg) = onPlaylist(url)
                        if (ok) respond(socket, 200, resultPage("已推送到电视", esc(msg)))
                        else respond(socket, 400, resultPage("导入失败", esc(msg)))
                    }
                }
                method == "POST" && path == "/theme" -> {
                    val boundary = headers["content-type"]
                        ?.substringAfter("boundary=", "")?.trim()?.trim('"').orEmpty()
                    val file = if (boundary.isEmpty()) null else parseMultipart(body, boundary)
                    when {
                        file == null ->
                            respond(socket, 400, resultPage("没收到图片", "请选择一张图片再上传。"))
                        file.second.isEmpty() || file.second.size > 15 * 1024 * 1024 ->
                            respond(socket, 400, resultPage("图片不对", "图片为空或超过 15MB。"))
                        onTheme(file.first, file.second) ->
                            respond(socket, 200, resultPage("背景已生效", "电视背景已换成你上传的图片。"))
                        else ->
                            respond(socket, 400, resultPage("图片不对", "这张图电视读不了，换一张 jpg/png 试试。"))
                    }
                }
                method == "POST" && path == "/upload" -> {
                    val boundary = headers["content-type"]
                        ?.substringAfter("boundary=", "")?.trim()?.trim('"').orEmpty()
                    val file = if (boundary.isEmpty()) null else parseMultipart(body, boundary)
                    when {
                        file == null ->
                            respond(socket, 400, resultPage("没收到文件", "请选择 .js 音源脚本文件再上传。"))
                        !file.first.endsWith(".js", true) ->
                            respond(socket, 400, resultPage("文件不对", "只接受 .js 音源脚本，你选的是「${esc(file.first)}」。"))
                        file.second.isEmpty() || file.second.size > 5 * 1024 * 1024 ->
                            respond(socket, 400, resultPage("文件不对", "脚本为空或超过 5MB。"))
                        onUpload(file.first, file.second) ->
                            respond(socket, 200, resultPage("上传成功", "「${esc(file.first)}」已导入电视并启用。"))
                        else ->
                            respond(socket, 500, resultPage("保存失败", "电视端保存文件失败，请重试。"))
                    }
                }
                else -> respond(socket, 404, resultPage("页面不存在", "请重新扫描电视上的二维码。"))
            }
        } catch (e: Exception) {
            try { respond(socket, 500, resultPage("出错了", "请重试，或重新扫描电视上的二维码。")) }
            catch (ignored: Exception) { }
        } finally {
            try { socket.close() } catch (ignored: Exception) { }
        }
    }

    private fun readUntilHeaderEnd(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 65536) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toByteArray()
            buf.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return buf.toByteArray()
        }
        return buf.toByteArray()
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        return if (off == length) buf else buf.copyOf(off)
    }

    private fun parseForm(body: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        val text = String(body, Charsets.UTF_8)
        for (pair in text.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                out[k] = v
            }
        }
        return out
    }

    /** 解析 multipart，返回 (文件名, 内容)；无文件返回 null */
    private fun parseMultipart(body: ByteArray, boundary: String): Pair<String, ByteArray>? {
        val delim = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        var pos = indexOf(body, delim, 0)
        while (pos >= 0) {
            var start = pos + delim.size
            // 结束标记 --boundary--
            if (start + 1 < body.size && body[start] == '-'.code.toByte() &&
                body[start + 1] == '-'.code.toByte()) break
            if (start + 1 < body.size && body[start] == 13.toByte()) start += 2
            val next = indexOf(body, delim, start)
            if (next < 0) break
            var partEnd = next
            if (partEnd >= 2 && body[partEnd - 2] == 13.toByte() && body[partEnd - 1] == 10.toByte())
                partEnd -= 2
            val headerEnd = indexOf(body, byteArrayOf(13, 10, 13, 10), start)
            if (headerEnd in start until partEnd) {
                val head = String(body, start, headerEnd - start, Charsets.UTF_8)
                val filename = Regex("""filename\*?=(?:UTF-8''|")?([^";\r\n]+)""")
                    .find(head)?.groupValues?.get(1)?.trim()?.trim('"')
                if (!filename.isNullOrEmpty()) {
                    val name = try { URLDecoder.decode(filename, "UTF-8") } catch (e: Exception) { filename }
                    val content = body.copyOfRange(headerEnd + 4, partEnd)
                    return name.substringAfterLast('/').substringAfterLast('\\') to content
                }
            }
            pos = next
        }
        return null
    }

    private fun indexOf(data: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty() || from > data.size - needle.size) return -1
        outer@ for (i in from..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun respond(socket: Socket, code: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"
            404 -> "Not Found"; 413 -> "Payload Too Large"; else -> "Internal Server Error"
        }
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun pageShell(title: String, inner: String) = """
        <!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$title · 八音盒</title><style>
        *{box-sizing:border-box}body{margin:0;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
        background:linear-gradient(160deg,#0b1020,#172554 60%,#2e1065);color:#fff;min-height:100vh;padding:24px 18px}
        h1{font-size:26px;margin:8px 0 4px}.sub{color:rgba(255,255,255,.65);font-size:14px;margin-bottom:22px}
        .card{background:rgba(255,255,255,.10);border:1px solid rgba(255,255,255,.25);border-radius:20px;
        padding:22px;margin-bottom:18px}.card h2{font-size:19px;margin:0 0 6px}
        .card p{color:rgba(255,255,255,.7);font-size:14px;margin:0 0 16px;line-height:1.6}
        input[type=text],input[type=url],input[type=file]{width:100%;font-size:17px;padding:15px;border-radius:14px;
        border:1px solid rgba(255,255,255,.35);background:rgba(0,0,0,.25);color:#fff;margin-bottom:14px}
        button,a.btn{display:block;width:100%;text-align:center;font-size:18px;font-weight:700;padding:16px;
        border:none;border-radius:14px;background:#fff;color:#111827;text-decoration:none;cursor:pointer}
        </style></head><body>$inner</body></html>
    """.trimIndent()

    private fun homePage() = pageShell("扫码推送", """
        <h1>八音盒 · 扫码推送</h1>
        <div class="sub">手机和电视连同一个 WiFi 时可用，操作完电视上立刻生效。</div>
        <div class="card"><h2>上传音源脚本</h2>
        <p>选择你自己获取的洛雪协议 .js 脚本，上传后自动导入并启用。</p>
        <form method="post" action="/upload" enctype="multipart/form-data">
        <input type="file" name="file" accept=".js" required>
        <button type="submit">上传到电视</button></form></div>
        <div class="card"><h2>粘贴音源链接导入</h2>
        <p>粘贴你自己获取的音源 .js 直链（以 http:// 或 https:// 开头），电视会下载并自动导入启用。</p>
        <form method="post" action="/link">
        <input type="url" name="url" placeholder="https://…/xxx.js" required>
        <button type="submit">提交给电视下载</button></form></div>
        <div class="card"><h2>导入歌单链接</h2>
        <p>粘贴 QQ音乐 / 网易云歌单分享链接（歌单需公开），电视解析后在电视上选择导入为普通歌单或合并到喜欢。</p>
        <form method="post" action="/playlist">
        <input type="url" name="url" placeholder="https://music.163.com/playlist?id=… 或 QQ 分享链接" required>
        <button type="submit">推送歌单到电视</button></form></div>
        <div class="card"><h2>上传主题背景图</h2>
        <p>选择一张图片上传，立刻设为电视背景（横图效果最好）。</p>
        <form method="post" action="/theme" enctype="multipart/form-data">
        <input type="file" name="file" accept="image/*" required>
        <button type="submit">上传并设为背景</button></form></div>
        <div class="card"><h2>推送搜索</h2>
        <p>输入歌名、歌手或拼音首字母（如 zjl），推送到电视搜索页。</p>
        <form method="post" action="/search">
        <input type="text" name="q" placeholder="例如：周杰伦 / zjl" required>
        <button type="submit">推送到电视</button></form></div>
    """.trimIndent())

    private fun resultPage(title: String, msg: String) = pageShell(title, """
        <h1>$title</h1><div class="sub">$msg</div>
        <a class="btn" href="/">返回继续操作</a>
    """.trimIndent())
}
