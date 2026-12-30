package com.bayinhe.tv

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * LX（洛雪协议）脚本引擎：隐藏 WebView 执行用户导入的 .js，
 * 注入 assets/lx-shim.js 提供 globalThis.lx（env='tv'）。
 * 选 WebView 而非 Rhino：系统自带零依赖、ES 兼容最好（async/await、Promise、fetch 语法等）。
 */
class LxEngine(private val ctx: Context) {
    val webView: WebView = createWebView()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var ready = false
        private set
    @Volatile var scriptName = ""
        private set
    /** inited 回报的平台 -> 音质列表 */
    @Volatile var sources: Map<String, List<String>> = emptyMap()
        private set
    var onInited: ((Map<String, List<String>>) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private var pendingScript: String? = null
    private var reqSeq = 0
    private val pending = HashMap<Int, (String?, String?) -> Unit>()

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(ctx)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.databaseEnabled = true
        wv.addJavascriptInterface(Bridge(), "AndroidLx")
        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d("LxEngine", "console: ${m.message()}")
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                val script = pendingScript ?: return
                pendingScript = null
                inject(script)
            }
        }
        return wv
    }

    /** 加载已启用脚本文件；文件不存在/为空走 onError */
    fun load(scriptFile: File, name: String) {
        scriptName = name
        ready = false; sources = emptyMap()
        // 脚本文件读取放后台线程，不堵主线程（启动/重进卡顿来源之一）
        Thread {
            val text = try { scriptFile.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
            main.post {
                if (scriptName != name) return@post // 已切换/卸载，丢弃旧加载
                if (text.isBlank()) {
                    ready = false; sources = emptyMap()
                    onError?.invoke("音源脚本读取失败：$name")
                    return@post
                }
                pendingScript = text
                webView.loadDataWithBaseURL("https://bayinhe.local/",
                    "<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body></body></html>",
                    "text/html", "utf-8", null)
            }
        }.start()
        // inited 超时提示
        main.postDelayed({
            if (!ready && scriptName == name)
                onError?.invoke("音源脚本未完成初始化（$name），可能不兼容或已失效")
        }, 15000)
    }

    fun destroy() {
        ready = false; sources = emptyMap(); scriptName = ""; pendingScript = null
        synchronized(pending) { pending.clear() }
        try { webView.stopLoading(); webView.destroy() } catch (e: Exception) { }
    }

    fun unload() {
        ready = false; sources = emptyMap(); scriptName = ""
        pendingScript = null
        main.post { webView.loadUrl("about:blank") }
    }

    private fun inject(script: String) {
        val shim = try {
            ctx.assets.open("lx-shim.js").bufferedReader(Charsets.UTF_8).readText()
        } catch (e: Exception) { "" }
        val nameJson = JSONObject.quote(scriptName)
        webView.evaluateJavascript("window.__lxScriptName=$nameJson;\n$shim", null)
        webView.evaluateJavascript(script, null)
    }

    fun qualities(source: String): List<String> = sources[source] ?: emptyList()

    /**
     * 调脚本 request 事件拿播放地址。
     * payload: {source, action:'musicUrl', info:{musicInfo, type:quality}}
     * 回调在主线程：(url, error)
     */
    fun requestMusicUrl(source: String, musicInfoJson: String, quality: String,
                        cb: (String?, String?) -> Unit) {
        if (!ready) { cb(null, "音源脚本未就绪，请先在「我的-音源管理」导入并启用脚本"); return }
        val info = try { JSONObject(musicInfoJson) } catch (e: Exception) { JSONObject() }
        val payload = JSONObject()
            .put("source", source)
            .put("action", "musicUrl")
            .put("info", JSONObject().put("musicInfo", info).put("type", quality))
        val id = synchronized(pending) { ++reqSeq; pending[reqSeq] = cb; reqSeq }
        main.post {
            webView.evaluateJavascript(
                "window.__lxDispatchRequest($id, ${JSONObject.quote(payload.toString())})", null)
        }
        main.postDelayed({
            val p = synchronized(pending) { pending.remove(id) }
            p?.invoke(null, "音源取链超时，请换一首或检查网络")
        }, 25000)
    }

    inner class Bridge {
        /** 脚本 lx.request 的原生 HTTP 桥（JS 线程调用，内部开线程请求） */
        @JavascriptInterface
        fun httpRequest(id: Int, payloadJson: String) {
            Thread {
                var err: String? = null
                var status = 0
                var headersJson = "{}"
                var body = ""
                try {
                    val p = JSONObject(payloadJson)
                    val headers = HashMap<String, String>()
                    val h = p.optJSONObject("headers")
                    if (h != null) for (k in h.keys()) headers[k] = h.optString(k)
                    val bodyStr = if (p.isNull("body")) null else p.optString("body")
                    val reqUrl = p.optString("url")
                    val resp = try {
                        HttpUtil.request(
                            reqUrl, p.optString("method", "GET"), headers,
                            bodyStr?.toByteArray(Charsets.UTF_8),
                            p.optInt("timeout", 15000).coerceIn(3000, 30000))
                    } catch (e: Exception) {
                        // 部分音源服务器 https 直接断开（IP 主机 vhost 问题）但 http 正常：
                        // https 传输失败时同地址 http 重试一次，仍失败才报错
                        if (!reqUrl.startsWith("https://")) throw e
                        HttpUtil.request(
                            "http://" + reqUrl.removePrefix("https://"),
                            p.optString("method", "GET"), headers,
                            bodyStr?.toByteArray(Charsets.UTF_8),
                            p.optInt("timeout", 15000).coerceIn(3000, 30000))
                    }
                    status = resp.code
                    body = resp.body
                    val hj = JSONObject()
                    for ((k, v) in resp.headers) hj.put(k, v)
                    headersJson = hj.toString()
                } catch (e: Exception) {
                    err = e.message ?: "网络请求失败"
                }
                val js = "window.__lxNativeCallback($id, " +
                    "${if (err == null) "null" else JSONObject.quote(err)}, $status, " +
                    "${JSONObject.quote(headersJson)}, ${JSONObject.quote(body)})"
                main.post { webView.evaluateJavascript(js, null) }
            }.start()
        }

        /** 脚本 lx.send：inited / updateAlert */
        @JavascriptInterface
        fun onSend(event: String, dataJson: String) {
            when (event) {
                "inited" -> {
                    val map = LinkedHashMap<String, List<String>>()
                    try {
                        val data = JSONObject(dataJson)
                        val srcs = data.optJSONObject("sources")
                        if (srcs != null) for (k in srcs.keys()) {
                            val q = srcs.optJSONObject(k)?.optJSONArray("qualitys")
                            map[k] = (0 until (q?.length() ?: 0)).map { q!!.optString(it) }
                        }
                        if (data.has("status") && !data.optBoolean("status", true)) {
                            main.post { onError?.invoke("音源脚本初始化失败") }
                            return
                        }
                    } catch (e: Exception) { }
                    sources = map
                    ready = map.isNotEmpty()
                    main.post {
                        if (ready) onInited?.invoke(map)
                        else onError?.invoke("音源脚本未回报可用平台")
                    }
                }
                "updateAlert" -> Log.d("LxEngine", "updateAlert: $dataJson")
            }
        }

        @JavascriptInterface
        fun onRequestResult(id: Int, resultJson: String) {
            val cb = synchronized(pending) { pending.remove(id) } ?: return
            var url: String? = null
            var err: String? = null
            try {
                val r = JSONObject(resultJson)
                if (r.has("error") && !r.isNull("error")) err = r.optString("error")
                else if (!r.isNull("data")) url = r.optString("data")
            } catch (e: Exception) { err = "音源返回解析失败" }
            if (url.isNullOrEmpty() && err == null) err = "音源没有返回播放地址"
            if (url != null && !url.startsWith("http")) {
                err = "音源返回的不是有效播放地址"; url = null
            }
            main.post { cb(url, err) }
        }

        @JavascriptInterface
        fun onScriptError(msg: String) {
            Log.e("LxEngine", "script error: $msg")
            if (!ready) main.post { onError?.invoke("音源脚本报错：$msg") }
        }

        // ---- utils.crypto 桥 ----
        @JavascriptInterface
        fun md5(str: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(str.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        @JavascriptInterface
        fun randomBytes(size: Int): String {
            val b = ByteArray(size.coerceIn(1, 1024))
            SecureRandom().nextBytes(b)
            return Base64.encodeToString(b, Base64.NO_WRAP)
        }

        /** mode 形如 aes-128-ecb / aes-256-cbc；入参出参均为 base64 */
        @JavascriptInterface
        fun aesEncrypt(dataB64: String, mode: String, keyB64: String, ivB64: String): String {
            val m = mode.lowercase()
            val transformation = when {
                m.contains("ecb") -> "AES/ECB/PKCS5Padding"
                m.contains("cbc") -> "AES/CBC/PKCS5Padding"
                else -> throw Exception("不支持的 AES 模式 $mode")
            }
            val cipher = Cipher.getInstance(transformation)
            val key = SecretKeySpec(Base64.decode(keyB64, Base64.DEFAULT), "AES")
            if (transformation.contains("CBC")) {
                cipher.init(Cipher.ENCRYPT_MODE, key,
                    IvParameterSpec(Base64.decode(ivB64, Base64.DEFAULT)))
            } else cipher.init(Cipher.ENCRYPT_MODE, key)
            val out = cipher.doFinal(Base64.decode(dataB64, Base64.DEFAULT))
            return Base64.encodeToString(out, Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun rsaEncrypt(dataB64: String, publicKey: String): String {
            val keyText = publicKey.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "").replace("\\s".toRegex(), "")
            val spec = X509EncodedKeySpec(Base64.decode(keyText, Base64.DEFAULT))
            val pub = KeyFactory.getInstance("RSA").generatePublic(spec)
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, pub)
            val out = cipher.doFinal(Base64.decode(dataB64, Base64.DEFAULT))
            return Base64.encodeToString(out, Base64.NO_WRAP)
        }
    }
}
