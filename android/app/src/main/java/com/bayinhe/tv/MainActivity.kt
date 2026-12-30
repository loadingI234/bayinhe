package com.bayinhe.tv

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

class MainActivity : Activity() {
    lateinit var ui: Ui
    lateinit var store: Store
    lateinit var player: AudioPlayer
    lateinit var focus: FocusEngine

    private lateinit var root: FrameLayout
    private lateinit var bg: BgView
    private lateinit var bgImage: ImageView
    private lateinit var shade: View
    private lateinit var navBox: LinearLayout
    private lateinit var contentScroll: ScrollView
    private lateinit var pageBox: FrameLayout
    private lateinit var miniBar: LinearLayout
    private lateinit var playerPage: FrameLayout
    private lateinit var dialogLayer: FrameLayout

    val navNames = listOf("首页", "搜索", "喜欢", "最近", "我的")
    var page = 0
    private var navItems = mutableListOf<TextView>()
    private var pageViews = mutableMapOf<String, View>()
    var inPlayer = false
    var dialogOpen = false
    private var lastContentFocus: View? = null
    private var navOpen = false // 导航自动隐藏时是否已唤出
    private var navAnim: android.animation.ValueAnimator? = null
    private var returnFocus: View? = null

    var localSongs: List<Song> = emptyList()
    // 本地音乐「从列表移除」= 隐藏记录（不删文件），列表/首页/搜索都不显示，可恢复
    val visibleLocalSongs: List<Song> get() = localSongs.filter { it.key() !in store.hiddenLocal }
    val hiddenLocalCount: Int get() = localSongs.count { it.key() in store.hiddenLocal }
    // 无种子演示歌：喜欢/最近/首页只显示真实歌曲（本地/已下载/在线），空时给引导
    val allSongs: List<Song> get() = visibleLocalSongs
    fun songByKey(k: String) = allSongs.firstOrNull { it.key() == k }
        ?: store.downloads.firstOrNull { it.key() == k } ?: store.onlineSongs[k]

    // LX 音源引擎（隐藏 WebView 执行用户导入脚本）
    lateinit var lx: LxEngine
    private var lxStatus = "未导入"

    // 前台状态：退到桌面后异步回调（引擎加载/取链/定时/下载/扫码）不得再弹 toast/弹窗到桌面
    @Volatile private var inForeground = false
    private var currentToast: Toast? = null
    private var pendingToast: String? = null // 后台攒下的最新一条提示，回前台再弹
    private var lastBackAt = 0L // 首页双击返回退出计时
    private var scanningLocal = false

    private val handler = Handler(Looper.getMainLooper())
    private var tickCount = 0
    private var sleepDeadline = 0L
    private val ticker = object : Runnable {
        override fun run() {
            tickCount++
            if (player.isPlaying) {
                if (tickCount % 5 == 0) store.statSeconds += 5
                if (inForeground) updateProgress() // 后台不刷 UI/歌词动画，免回前台动画堆积卡顿
            }
            if (sleepDeadline > 0 && System.currentTimeMillis() > sleepDeadline) {
                sleepDeadline = 0; store.sleepMinutes = 0
                if (player.isPlaying) { player.pause(); toast("定时关闭：已暂停播放") }
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        C.applyPalette(if (store.themeImage.isEmpty()) store.themePreset else 0)
        Img.init(this)
        player = AudioPlayer(this)
        val dm = resources.displayMetrics
        val scale = dm.widthPixels / 1920f
        ui = Ui(this, scale)
        focus = FocusEngine(ui) { v -> paintFocus(v) }
        focus.zoneOf = { v -> (v.getTag(R.id.tag_zone) as? String) ?: "content" }
        focus.allowZones = { from, to, dir ->
            when {
                dialogOpen -> to == "dialog"
                inPlayer -> to == "player"
                from == "search-left" -> when (dir) {
                    0, 1 -> to == "search-left"
                    2 -> to == "search-left" || to == "nav"
                    else -> to == "search-left" || to == "search-right"
                }
                from == "search-right" -> when (dir) {
                    0, 1 -> to == "search-right"
                    2 -> to == "search-right" || to == "search-left"
                    else -> to == "search-right"
                }
                from == "nav" -> to == "nav" || (dir == 3 && (to == "content" || to == "search-left"))
                from == "mini" -> to == "mini" || (dir == 0 && to == "content") || (dir == 2 && to == "content")
                to == "nav" -> dir == 2
                else -> true
            }
        }
        player.onStateChanged = { refreshMini(); if (inPlayer) refreshPlayer() }
        player.onCompleted = { onPlaybackCompleted() }
        player.onError = { toast(it) }
        // 在线歌取链 + 多音源自动兜底：当前平台取不到（无版权/失败）时，
        // 自动按歌名+歌手去其他已启用平台搜索匹配并逐个试播，全部失败才报错
        player.urlResolver = { song, cb ->
            toast("正在向音源取播放地址…")
            fun fallback(firstErr: String?) {
                Thread {
                    val tried = mutableSetOf(song.source + song.id)
                    val plats = (listOf("wy", "kw", "kg", "tx", "mg") - song.source) +
                        listOf(song.source)
                    var lastErr = firstErr
                    for (plat in plats) {
                        if (plat !in lx.sources) continue
                        val cands = try {
                            OnlineSearch.search(plat, "${song.title} ${song.artist}", 8)
                        } catch (e: Exception) { emptyList() }
                        val sorted = cands.sortedByDescending { c ->
                            var sc = 0
                            if (c.title == song.title) sc += 4
                            else if (c.title.contains(song.title) || song.title.contains(c.title)) sc += 2
                            if (song.artist.isNotEmpty() &&
                                (c.artist.contains(song.artist) || song.artist.contains(c.artist))) sc += 3
                            sc
                        }
                        for (cand in sorted) {
                            if (!tried.add(cand.source + cand.id)) continue
                            if (cand.title != song.title &&
                                !cand.title.contains(song.title) &&
                                !song.title.contains(cand.title)) continue
                            val latch = java.util.concurrent.CountDownLatch(1)
                            var gotUrl: String? = null; var gotErr: String? = null
                            runOnUiThread {
                                lx.requestMusicUrl(cand.source, cand.musicInfo, qualityFor(cand)) { u, e ->
                                    gotUrl = u; gotErr = e; latch.countDown()
                                }
                            }
                            latch.await(25, java.util.concurrent.TimeUnit.SECONDS)
                            if (!gotUrl.isNullOrEmpty()) {
                                store.rememberOnline(cand)
                                runOnUiThread {
                                    toast("已切换来源：${OnlineSearch.platformName[cand.source] ?: cand.source}「${cand.title}」")
                                    cb(gotUrl, null)
                                }
                                return@Thread
                            }
                            lastErr = gotErr ?: lastErr
                        }
                    }
                    runOnUiThread {
                        cb(null, "播放失败：各音源都没取到「${song.title}」" +
                            (lastErr?.let { "（$it）" } ?: ""))
                    }
                }.start()
            }
            if (song.isOnline && lx.ready && song.source in lx.sources) {
                lx.requestMusicUrl(song.source, song.musicInfo, qualityFor(song)) { url, err ->
                    if (!url.isNullOrEmpty()) cb(url, null) else fallback(err)
                }
            } else if (song.isOnline && lx.ready) {
                fallback("当前音源不支持${OnlineSearch.platformName[song.source] ?: song.source}")
            } else {
                cb(null, "还没有可用音源，先到「我的」导入并启用")
            }
        }

        root = FrameLayout(this)
        root.setBackgroundColor(C.BG)
        bg = BgView(this); root.addView(bg, FrameLayout.LayoutParams(-1, -1))
        bgImage = ImageView(this); bgImage.scaleType = ImageView.ScaleType.CENTER_CROP
        bgImage.visibility = View.GONE; root.addView(bgImage, FrameLayout.LayoutParams(-1, -1))
        shade = View(this); shade.visibility = View.GONE; root.addView(shade, FrameLayout.LayoutParams(-1, -1))

        buildNav()
        contentScroll = NoFocusScrollView(this)
        contentScroll.isVerticalScrollBarEnabled = false
        pageBox = FrameLayout(this)
        contentScroll.addView(pageBox, ViewGroup.LayoutParams(-1, -2))
        root.addView(contentScroll, ui.flp(1636, 1080, Gravity.TOP or Gravity.LEFT, 236, 0))
        buildMini()
        applyNavAuto()
        playerPage = FrameLayout(this); playerPage.visibility = View.GONE
        root.addView(playerPage, FrameLayout.LayoutParams(-1, -1))
        dialogLayer = FrameLayout(this); dialogLayer.visibility = View.GONE
        root.addView(dialogLayer, FrameLayout.LayoutParams(-1, -1))

        // LX 引擎隐藏 WebView（1x1 不可见，挂在根布局保证 JS 定时器运行）
        lx = LxEngine(this)
        lx.onInited = { srcs ->
            val names = srcs.keys.joinToString("/") {
                OnlineSearch.platformName[it] ?: it
            }
            lxStatus = "已加载 · $names"
            toast("音源已加载：$names，可在线搜索播放")
            if (inForeground && page == 4 && !dialogOpen && !inPlayer) showPage(4)
            if (page == 1 && searchQuery.isNotEmpty()) scheduleOnlineSearch()
            maybeRefreshHomeFeed(force = true) // 导入/切换音源后首页推荐自动刷新
        }
        lx.onError = { msg -> lxStatus = msg; toast(msg) }
        lx.webView.visibility = View.INVISIBLE
        root.addView(lx.webView, FrameLayout.LayoutParams(1, 1))

        noClip(root)
        setContentView(root)
        try { applyTheme() } catch (e: Throwable) { }
        requestPerms()
        try { scanLocalAsync() } catch (e: Throwable) { }
        try { showPage(0) } catch (e: Throwable) { try { showPage(4) } catch (e2: Throwable) { } }
        // 定时关闭跨重启恢复：设置里留着分钟数就重新计时，不出现"显示开着却不生效"
        if (store.sleepMinutes > 0)
            sleepDeadline = System.currentTimeMillis() + store.sleepMinutes * 60000L
        handler.post(ticker)
        try { loadEnabledSource() } catch (e: Throwable) { lxStatus = "音源加载失败" }
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        lastBackAt = 0L
        try { lx.webView.onResume() } catch (e: Exception) { }
        if (qrUploaded) { qrUploaded = false; showPage(4) } // 后台扫码导入的刷新回前台再做
        // 退后台关弹窗后焦点曾指向已移除的弹窗项，回前台必须恢复落点，否则方向键全无反应像卡死
        restoreFocusIfNeeded()
        refreshMini()
        if (player.isPlaying) spinAnim?.resume()
        if (inPlayer) { refreshPlayer(); updateProgress(); if (store.immersive) { if (immHidden) hideControlsNow() else wakeControls() } }
        if (page == 0 && !inPlayer && !inList) maybeRefreshHomeFeed()
        pendingToast?.let { pendingToast = null; toast(it) }
    }

    override fun onPause() {
        inForeground = false
        lastBackAt = 0L
        centerDownView = null; centerLongFired = false; keyRepeat = false // 防 OK 按下状态跨后台残留
        scrollAnim?.cancel(); navAnim?.cancel(); handler.removeCallbacks(hideRunnable); spinAnim?.pause()
        currentToast?.cancel(); currentToast = null // 已弹出的 toast 立刻撤下，不留在桌面
        if (dialogOpen) closeDialog() // 弹窗/菜单随退后台关闭（closeDialog 内含停扫码服务）
        lanServer?.stop() // 双保险：扫码局域网服务退后台即停，手机推送不再回调
        try { lx.webView.onPause() } catch (e: Exception) { }
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker); handler.removeCallbacks(hideRunnable)
        lanServer?.stop(); player.release()
        try { lx.destroy() } catch (e: Exception) { }
        super.onDestroy()
    }

    /** 焦点是否还挂在当前界面上（弹窗/页面重建后旧 View 已脱离窗口） */
    private fun focusAlive(v: View?): Boolean =
        v != null && v.isAttachedToWindow && v.isShown

    /** 回前台/按键前焦点兜底：弹窗返回点→播放按钮→上次内容→当前页首项→当前导航 */
    fun restoreFocusIfNeeded() {
        if (focusAlive(focus.focused)) { paintFocus(focus.focused); return }
        val target = when {
            dialogOpen -> firstFocusable(dialogLayer)
            focusAlive(dialogReturn) -> dialogReturn
            inPlayer -> if (::pPlayBtn.isInitialized) pPlayBtn else firstFocusable(playerPage)
            focusAlive(lastContentFocus) -> lastContentFocus
            focusAlive(returnFocus) -> returnFocus
            else -> firstFocusable(pageBox) ?: navItems.getOrNull(page)
        }
        if (target != null) focus.setFocus(target)
    }

    /** 关闭全链路裁切：聚焦放大(scale)不被父容器切边（卡片/键帽/瓷砖统一） */
    fun noClip(v: View) {
        if (v is ViewGroup) {
            // ScrollView/HorizontalScrollView 保留裁切（关掉滚动内容会溢出画到容器外），只处理其子级
            if (v !is ScrollView && v !is HorizontalScrollView) { v.clipChildren = false; v.clipToPadding = false }
            for (i in 0 until v.childCount) noClip(v.getChildAt(i))
        }
    }

    fun toast(msg: String) {
        if (!inForeground) { pendingToast = msg; return } // 后台只记状态，回前台再提示
        currentToast?.cancel()
        currentToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    /** 加载已启用的音源脚本到 LX 引擎（启动/导入/切换启用时调用） */
    fun loadEnabledSource() {
        val src = store.sources.firstOrNull { it.enabled }
        if (src == null || src.path.isEmpty()) {
            lxStatus = if (store.sources.isEmpty()) "未导入" else "未启用"
            lx.unload()
            homeFeed = null; homeFeedKey = "" // 停用/删除音源后首页回本地/演示
            return
        }
        lxStatus = "加载中…"
        lx.load(File(src.path), src.name)
    }

    /** 音质设置 → LX quality：标准128k/高品质320k/无损flac，按脚本支持降档 */
    fun qualityFor(song: Song): String {
        val want = when (store.quality) { "标准" -> "128k"; "无损" -> "flac"; else -> "320k" }
        val order = listOf("128k", "320k", "flac", "flac24bit")
        val avail = lx.qualities(song.source).ifEmpty {
            try {
                val types = org.json.JSONObject(song.musicInfo).optJSONArray("types")
                (0 until (types?.length() ?: 0)).map {
                    types!!.optJSONObject(it)?.optString("type") ?: ""
                }
            } catch (e: Exception) { listOf("128k", "320k") }
        }
        if (want in avail) return want
        val wantIdx = order.indexOf(want)
        return avail.filter { order.indexOf(it) in 0..wantIdx }
            .maxByOrNull { order.indexOf(it) }
            ?: avail.firstOrNull() ?: "128k"
    }

    private fun requestPerms() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
            else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(perm), 1)
    }
    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        scanLocalAsync { if (inForeground) showPage(page) }
    }

    /** MediaStore 查询放后台线程：电视上歌多时主线程查询会让启动/重进看起来卡住 */
    fun scanLocalAsync(onDone: (() -> Unit)? = null) {
        if (scanningLocal) return
        scanningLocal = true
        Thread {
            scanLocal()
            handler.post {
                scanningLocal = false
                onDone?.invoke()
                // 首页本地精选/我的页数量依赖扫描结果，前台且不在弹窗/播放页时刷新当前页
                if (onDone == null && inForeground && !dialogOpen && !inPlayer &&
                    (page == 0 || page == 4)) showPage(page)
            }
        }.start()
    }
    fun scanLocal() {
        val out = mutableListOf<Song>()
        try {
            val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val cols = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.ALBUM_ID)
            val sel = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
            contentResolver.query(uri, cols, sel, null, "${MediaStore.Audio.Media.TITLE} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val title = c.getString(1) ?: "未知歌曲"
                    val artist = c.getString(2)?.takeIf { it != "<unknown>" } ?: "未知歌手"
                    val albumId = c.getLong(5)
                    out.add(Song(id.toString(), title, artist, c.getString(3) ?: "",
                        c.getLong(4), uri = "$uri/$id", pinyin = Pinyin.initials(title + artist),
                        img = if (albumId > 0) "content://media/external/audio/albumart/$albumId" else ""))
                }
            }
        } catch (e: Exception) { }
        localSongs = out.distinctBy { it.uri }
    }

    // ---------- 导航 ----------
    private fun buildNav() {
        navBox = ui.vbox()
        navBox.background = ui.glass(70, C.NAV_BG, C.GLASS_LINE)
        navBox.gravity = Gravity.CENTER // 五项等距、上下留白均衡（原底部空距大）
        navBox.setPadding(ui.px(4), ui.px(45), ui.px(4), ui.px(45)) // 同网页 #nav:宽140,项132x82,左右留白4,上下45
        navItems.clear()
        for ((i, name) in navNames.withIndex()) {
            val tv = ui.text(name, 36f, C.WHITE60, true)
            tv.gravity = Gravity.CENTER
            tv.setTag(R.id.tag_zone, "nav")
            ui.focusable(tv, {
                showPage(i)
                if (store.navAutoHide) firstFocusable(pageBox)?.let { focus.setFocus(it) }
            })
            navBox.addView(tv, ui.lp(132, 82, 0, 0, 0, if (i < 4) 36 else 0)) // pitch118,同网页 top=45+i*118
            navItems.add(tv)
        }
        root.addView(navBox, ui.flp(140, 644, Gravity.LEFT or Gravity.CENTER_VERTICAL, 44, 0)) // 同网页 left44 top218(居中) 140x644
    }

    private fun paintNav() {
        for ((i, tv) in navItems.withIndex()) {
            val selected = i == page
            val focusedHere = focus.focused === tv
            tv.background = when {
                selected && focusedHere -> ui.solid(C.PILL, 41)
                selected -> ui.solid(C.PILL, 41)
                else -> null
            }
            tv.setTextColor(if (selected) C.PILL_TEXT else C.WHITE60)
            // 聚焦描边与胶囊同宽同圆角（41，同网页 #navPill），明亮/深色主题都贴合不溢出
            tv.foreground = if (focusedHere)
                FocusRingDrawable(ui.px(41).toFloat(),
                    Color.argb(if (C.light) 224 else 184, Color.red(C.ACCENT), Color.green(C.ACCENT), Color.blue(C.ACCENT)),
                    ui.px(3).toFloat().coerceAtLeast(2f), ui.px(14).toFloat()) else null
        }
        if (prevNavPage != page && prevNavPage >= 0) {
            val tv = navItems.getOrNull(page)
            tv?.let {
                it.scaleX = 0.92f; it.scaleY = 0.92f
                it.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(android.view.animation.OvershootInterpolator(0.65f)).start()
            }
        }
        prevNavPage = page
    }

    fun applyNavAuto() {
        if (!::navBox.isInitialized || !::contentScroll.isInitialized) return
        val collapsed = store.navAutoHide && !navOpen && !inPlayer
        val ease = android.view.animation.PathInterpolator(0.22f, 0.61f, 0.21f, 1f)
        navBox.animate().cancel(); navAnim?.cancel()
        navBox.visibility = View.VISIBLE
        navBox.animate().translationX(if (collapsed) -ui.px(196).toFloat() else 0f) // 同网页 translateX(-196)
            .alpha(if (collapsed) 0f else 1f).setDuration(450).setInterpolator(ease)
            .withEndAction { if (store.navAutoHide && !navOpen && !inPlayer) navBox.visibility = View.GONE }.start()
        // 内容区限宽1720居中(隐藏时左右各100),不拉满免空旷;
        // 迷你条同网页 left260 宽1400 高110 bottom32,导航隐藏不拉长不移位。
        val cFrom = (contentScroll.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: ui.px(236)
        val cWFrom = (contentScroll.layoutParams as? FrameLayout.LayoutParams)?.width ?: ui.px(1636)
        val cTo = ui.px(if (collapsed) 100 else 236)
        val cWTo = ui.px(if (collapsed) 1720 else 1636)
        val mFrom = if (::miniBar.isInitialized)
            (miniBar.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: ui.px(260) else ui.px(260)
        val mTo = ui.px(260)
        if (cFrom == cTo && cWFrom == cWTo && mFrom == mTo) return
        navAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450; interpolator = ease
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                val cl = (cFrom + (cTo - cFrom) * t).toInt()
                val cw = (cWFrom + (cWTo - cWFrom) * t).toInt()
                contentScroll.layoutParams = FrameLayout.LayoutParams(
                    cw, ui.px(1080), Gravity.TOP or Gravity.LEFT
                ).apply { leftMargin = cl }
                if (::miniBar.isInitialized) {
                    val ml = (mFrom + (mTo - mFrom) * t).toInt()
                    miniBar.layoutParams = FrameLayout.LayoutParams(
                        ui.px(1400), ui.px(110), Gravity.BOTTOM or Gravity.LEFT
                    ).apply { leftMargin = ml; bottomMargin = ui.px(32) }
                }
            }
            start()
        }
    }
    fun showPage(i: Int) {
        page = i; inPlayer = false; inList = false; listBack = null
        if (i == 0) maybeRefreshHomeFeed() // 重进首页刷新（30 分钟缓存防频繁请求）
        playerPage.visibility = View.GONE
        navBox.visibility = View.VISIBLE; miniBar.visibility = View.VISIBLE
        contentScroll.visibility = View.VISIBLE; applyNavAuto()
        pageBox.removeAllViews(); pageViews.clear()
        val v = when (i) {
            0 -> buildHome(); 1 -> buildSearch(); 2 -> buildLikes()
            3 -> buildRecent(); else -> buildMine()
        }
        pageBox.addView(v, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
        contentScroll.scrollTo(0, 0)
        if (inForeground) {
            v.alpha = 0f; v.translationY = ui.px(24).toFloat()
            v.animate().alpha(1f).translationY(0f).setDuration(280)
                .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        } else { v.alpha = 1f; v.translationY = 0f } // 后台重建不播动画，免回前台停在透明帧
        paintNav()
        val first = firstFocusable(v)
        val cur = focus.focused
        if (cur != null && cur.isAttachedToWindow && focus.zoneOf(cur) == "nav") paintNav()
        else if (first != null) focus.setFocus(first)
        paintFocus(focus.focused)
    }

    fun firstFocusable(v: View): View? {
        if (v.isFocusable && v.isShown) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }
    fun collectFocusables(v: View, out: MutableList<View>) {
        if (v.visibility != View.VISIBLE) return
        if (v.isFocusable) out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) collectFocusables(v.getChildAt(i), out)
    }
    fun allFocusables(): List<View> {
        val out = mutableListOf<View>()
        when {
            dialogOpen -> collectFocusables(dialogLayer, out)
            inPlayer -> collectFocusables(playerPage, out)
            else -> { collectFocusables(navBox, out); collectFocusables(pageBox, out); collectFocusables(miniBar, out) }
        }
        return out
    }

    private var prevFocused: View? = null
    private var keyRepeat = false
    private var scrollAnim: android.animation.ObjectAnimator? = null
    private var lastLyricIdx = -1
    private var lastBgKey = ""
    private var prevNavPage = -1
    fun paintFocus(v: View?) {
        if (v != null) ui.noFocusHalo(v) // 兜底：任何路径聚焦都关系统白晕
        prevFocused?.let {
            restoreBg(it)
            it.animate().cancel()
            if (keyRepeat) { it.scaleX = 1f; it.scaleY = 1f }
            else it.animate().scaleX(1f).scaleY(1f).setDuration(100)
                .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
            it.elevation = 0f // 全应用无外投影，防滚动容器阴影裁切竖痕
        }
        if (v != null && focus.zoneOf(v) != "nav") {
            v.animate().cancel()
            // 与网页版统一：行 1.01 / 瓷砖芯片 1.02 / 小按钮 1.05；搜索区不放大（网页 #searchWrap 同）
            val target = when {
                (v.getTag(R.id.tag_scale) as? Float) != null -> v.getTag(R.id.tag_scale) as Float
                focus.zoneOf(v) in listOf("search-left", "search-right") -> 1f
                focus.zoneOf(v) == "dialog" -> 1.01f
                v.width > ui.px(560) -> 1.01f
                v.width > ui.px(300) -> 1.02f
                else -> 1.05f
            }
            if (keyRepeat) { v.scaleX = target; v.scaleY = target }
            else v.animate().scaleX(target).scaleY(target).setDuration(140)
                .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
            v.elevation = 0f // 选中只描边+放大，不投影
        }
        if (v != null && focus.zoneOf(v) != "nav") {
            // 前景描边画在子 View 之上：封面不会盖住高亮框上半部（真机照片问题）
            var anc: View? = v
            while (anc != null) {
                if (anc is ViewGroup && anc !is ScrollView && anc !is HorizontalScrollView) {
                    anc.clipChildren = false; anc.clipToPadding = false
                }
                anc = anc.parent as? View
            }
            val tagRad = (v.getTag(R.id.tag_radius) as? Int)?.toFloat()
            // 圆角优先读背景 drawable 本身，与按钮/卡片背景一致，不再方形错位
            // getCornerRadius 是 API24+，minSdk23 老电视直调会 NoSuchMethodError 闪退，必须守卫
            val bgRad = if (android.os.Build.VERSION.SDK_INT >= 24)
                (v.background as? android.graphics.drawable.GradientDrawable)
                    ?.cornerRadius?.div(ui.s) else null
            val rad = bgRad?.takeIf { it > 0f } ?: tagRad
                ?: if (v.width > 0 && v.width == v.height && v.width <= ui.px(120))
                    v.width / 2 / ui.s else 20f
            val isPlayBtn = (::miniPlayBtn.isInitialized && v === miniPlayBtn) || (::pPlayBtn.isInitialized && v === pPlayBtn)
            val baseStroke = when {
                // 播放钮:明亮主题深底白环;深色/沉浸白底深环(同网页,白环在白底看不见)
                isPlayBtn && C.light && !(store.immersive && inPlayer) -> Color.WHITE
                isPlayBtn -> Color.rgb(17, 17, 17)
                store.immersive && inPlayer -> Color.WHITE
                C.light -> C.ACCENT
                else -> C.WHITE
            }
            // 与网页版同规格：明亮主题强调色 88%、深色白 72%，3 设计px 内描边（无阴影）
            val alpha = if (isPlayBtn) 255 else if (C.light) 224 else 184
            val strokeColor = Color.argb(alpha, Color.red(baseStroke), Color.green(baseStroke), Color.blue(baseStroke))
            // 圆角与背景 drawable 完全一致（旧 glass() 会再 +6 造成双轮廓白晕）
            v.foreground = FocusRingDrawable(ui.px(rad.toInt().coerceAtLeast(8)).toFloat(),
                strokeColor, ui.px(3).toFloat().coerceAtLeast(2f), ui.px(14).toFloat())
            ensureVisible(v)
            if (dialogOpen) v.post {
                v.requestRectangleOnScreen(android.graphics.Rect(0, 0, v.width, v.height), false)
            }
        }
        if (v != null && focus.zoneOf(v) in listOf("content", "search-left", "search-right")) lastContentFocus = v
        if (store.navAutoHide && !inPlayer && !dialogOpen && v != null) {
            val open = focus.zoneOf(v) == "nav"
            if (open != navOpen) { navOpen = open; applyNavAuto() }
        }
        prevFocused = v
        paintNav()
    }
    private fun restoreBg(v: View) {
        if (focus.zoneOf(v) != "nav") v.foreground = null
    }
    /** 横向行容器：超宽可横向滚动，焦点跟随完整露出（见 ensureHVisible） */
    fun hScrollRow(row: LinearLayout): HorizontalScrollView {
        val hs = NoFocusHScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        hs.isFocusable = false; hs.isFocusableInTouchMode = false
        hs.clipChildren = false; hs.clipToPadding = false // 不裁切，防竖痕
        hs.setPadding(ui.px(28), 0, ui.px(28), 0)
        hs.addView(row, ViewGroup.LayoutParams(-2, -2))
        return hs
    }
    /** 焦点在横向行内时滚动到完整露出，留 16 设计px 边距覆盖聚焦放大描边 */
    private fun ensureHVisible(v: View) {
        var anc: View? = v.parent as? View
        var hs: HorizontalScrollView? = null
        while (anc != null) { if (anc is HorizontalScrollView) { hs = anc; break }; anc = anc.parent as? View }
        if (hs == null || hs.width == 0 || v.width == 0) return
        var x = 0; var cur: View? = v
        while (cur != null && cur !== hs) { x += cur.left; cur = cur.parent as? View }
        val margin = ui.px(28)
        val target = when {
            x - margin < hs.scrollX -> x - margin
            x + v.width + margin > hs.scrollX + hs.width -> x + v.width + margin - hs.width
            else -> return
        }.coerceAtLeast(0)
        if (keyRepeat) hs.scrollTo(target, 0) else hs.smoothScrollTo(target, 0)
    }
    private fun ensureVisible(v: View) {
        ensureHVisible(v)
        if (dialogOpen || inPlayer) return
        if (focus.zoneOf(v) == "mini") return // 迷你条是悬浮层，聚焦它不滚动内容区
        var y = 0; var cur: View? = v
        while (cur != null && cur !== pageBox) { y += cur.top; cur = cur.parent as? View }
        val top = contentScroll.scrollY
        val bottomLimit = top + ui.px(892)
        // 焦点回到最顶行（上方再无可聚焦行）时页面必须滚回 0，
        // 否则下滑后再上滑页面停在半路、标题被切掉回不去
        val isTopRow = top > 0 && run {
            val all = mutableListOf<View>(); collectFocusables(pageBox, all)
            all.none { o -> o !== v && o.isShown && o.width > 0 &&
                contentPos(o).second + o.height <= y + ui.px(12) }
        }
        val maxScroll = ((contentScroll.getChildAt(0)?.height ?: 0) - contentScroll.height)
            .coerceAtLeast(0)
        val target = when {
            isTopRow -> 0
            y + v.height > bottomLimit -> y + v.height - ui.px(892)
            y < top + ui.px(60) -> (y - ui.px(120)).coerceAtLeast(0)
            else -> return
        }.coerceIn(0, maxScroll)
        if (target == top) return
        scrollAnim?.cancel()
        if (keyRepeat) contentScroll.scrollTo(0, target)
        else scrollAnim = android.animation.ObjectAnimator.ofInt(contentScroll, "scrollY", top, target).apply {
            duration = 220
            interpolator = android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)
            start()
        }
    }

    /** View 在 pageBox 内容坐标系中的位置（不受滚动/迷你条遮挡影响） */
    private fun contentPos(v: View): Pair<Int, Int> {
        var x = 0; var y = 0; var cur: View? = v
        while (cur != null && cur !== pageBox) {
            x += cur.left; y += cur.top
            cur = cur.parent as? View
        }
        return x to y
    }

    /**
     * 纵向焦点逐行移动：按内容坐标找下一行（顶边最近 + 横向重叠优先），
     * 底部行（统计卡/列表尾/卡片行）不会被悬浮迷你条抢走；
     * 只有当前已是最后一行时下键才进迷你条，迷你条上键回最后一行。
     */
    /** 同行左侧是否还有可达候选（副轴区间距<=40设计px，同网页横向同行规则） */
    private fun hasLeftNeighbor(before: View): Boolean {
        val zones = when (focus.zoneOf(before)) {
            "search-right" -> listOf("search-right", "search-left")
            "search-left" -> listOf("search-left")
            else -> listOf("content")
        }
        val bl = IntArray(2); before.getLocationOnScreen(bl)
        return allFocusables().any { v ->
            if (v === before || !v.isShown || v.width == 0 || focus.zoneOf(v) !in zones) false
            else {
                val loc = IntArray(2); v.getLocationOnScreen(loc)
                val perp = maxOf(bl[1] - (loc[1] + v.height), loc[1] - (bl[1] + before.height), 0)
                loc[0] + v.width <= bl[0] + ui.px(10) && perp <= ui.px(40)
            }
        }
    }

    private fun moveVertical(dir: Int, before: View): Boolean {
        val contents = mutableListOf<View>(); collectFocusables(pageBox, contents)
        val visible = contents.filter { it.isShown && it.width > 0 }
        fun centerX(v: View): Int {
            val loc = IntArray(2); v.getLocationOnScreen(loc); return loc[0] + v.width / 2
        }
        if (focus.zoneOf(before) == "mini") {
            if (dir == 1) return true // 迷你条下键停留
            // 上键：回内容最后一行（底边最大的一行里横向最近的）
            if (visible.isEmpty()) return true
            val maxBottom = visible.maxOf { contentPos(it).second + it.height }
            val lastRow = visible.filter {
                contentPos(it).second + it.height > maxBottom - ui.px(40)
            }
            val target = lastContentFocus?.takeIf { it in lastRow }
                ?: lastRow.minByOrNull { Math.abs(centerX(it) - centerX(before)) }
            target?.let { focus.setFocus(it) }
            return true
        }
        // 搜索结果逐行：结果行上下按顺序逐行走，走完才到下一分区/迷你条，不跳行跳区
        if (focus.zoneOf(before) == "search-right" && before is LinearLayout &&
            ::searchRight.isInitialized) {
            val rows = mutableListOf<View>(); collectFocusables(searchRight, rows)
            val rowList = rows.filter { it is LinearLayout && it.isShown }
            val idx = rowList.indexOf(before)
            val next = rowList.getOrNull(idx + if (dir == 1) 1 else -1)
            if (idx >= 0 && next != null) { focus.setFocus(next); return true }
            // 首行上键/末行下键放行下方逻辑（上一分区 chip / 迷你条）
        }
        val (bx, by) = contentPos(before)
        val bBottom = by + before.height
        val tol = ui.px(12)
        val beforeZone = focus.zoneOf(before)
        val candidates = visible.filter { v ->
            if (v === before) return@filter false
            // 搜索页上下只在自己区内走：键盘区不跳结果、结果区不跳键盘（左右才跨区）
            if (beforeZone == "search-left" || beforeZone == "search-right") {
                if (focus.zoneOf(v) != beforeZone) return@filter false
            }
            val (_, vy) = contentPos(v)
            if (dir == 1) vy >= bBottom - tol else vy + v.height <= by + tol
        }
        if (candidates.isEmpty()) {
            if (dir == 1) {
                // 已是最后一行，下键进迷你条（横向最近的停靠点）
                lastContentFocus = before
                val minis = mutableListOf<View>(); collectFocusables(miniBar, minis)
                val target = minis.filter { it.isShown }
                    .minByOrNull { Math.abs(centerX(it) - centerX(before)) } ?: miniInfo
                focus.setFocus(target)
            }
            return true // 上键到顶停留（左键回导航）
        }
        fun xGap(v: View): Int {
            val (vx, _) = contentPos(v)
            return when {
                vx + v.width < bx -> bx - (vx + v.width)
                vx > bx + before.width -> vx - (bx + before.width)
                else -> 0
            }
        }
        val target = candidates.minWithOrNull(compareBy(
            { v: View ->
                val (_, vy) = contentPos(v)
                if (dir == 1) vy - bBottom else by - (vy + v.height)
            },
            { v: View -> xGap(v) * 4 },
            { v: View -> Math.abs(centerX(v) - centerX(before)) }
        ))
        target?.let { focus.setFocus(it) }
        return true
    }

    // ---------- 按键 ----------
    private var centerDownView: View? = null
    private var centerLongFired = false
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val isCenter = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (e.action == KeyEvent.ACTION_UP && isCenter) {
            val f = centerDownView; centerDownView = null
            if (f != null && !centerLongFired) {
                val baseScale = f.scaleX
                f.animate().cancel()
                f.animate().scaleX(baseScale * 0.95f).scaleY(baseScale * 0.95f).setDuration(70)
                    .withEndAction {
                        f.animate().scaleX(baseScale).scaleY(baseScale).setDuration(110)
                            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f)).start()
                    }.start()
                @Suppress("UNCHECKED_CAST")
                (f.getTag(R.id.tag_ok) as? () -> Unit)?.invoke()
            }
            centerLongFired = false
            return true
        }
        if (e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        if (searchImeOpen) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                hideSearchIme(); return true
            }
            return super.dispatchKeyEvent(e) // 系统键盘打开时方向/确认/打字都归键盘
        }
        // 焦点指向已移除视图（弹窗/页面重建）时先恢复落点，本次按键只恢复不误触发
        if ((e.keyCode in intArrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) &&
            !focusAlive(focus.focused)) {
            restoreFocusIfNeeded(); return true
        }
        if (inPlayer && store.immersive &&
            e.keyCode != KeyEvent.KEYCODE_BACK && e.keyCode != KeyEvent.KEYCODE_ESCAPE) wakeControls()
        val dir = when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> 0; KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_LEFT -> 2; KeyEvent.KEYCODE_DPAD_RIGHT -> 3
            else -> -1
        }
        keyRepeat = e.repeatCount > 2
        if (dir >= 0) {
            val before = focus.focused
            // 播放页/沉浸页进度条聚焦时左右键快退/快进10秒，长按连发加速 10→20→30
            if (inPlayer && before != null && before === playerProgBox && (dir == 2 || dir == 3)) {
                val step = when {
                    e.repeatCount < 4 -> 10_000
                    e.repeatCount < 10 -> 20_000
                    else -> 30_000
                }
                player.seekBy(if (dir == 3) step else -step)
                updateProgress()
                return true
            }
            // 迷你条内左右键按顺序行走：封面区↔上一首↔播放↔下一首↔喜欢↔模式↔队列
            if (before != null && focus.zoneOf(before) == "mini" && (dir == 2 || dir == 3)) {
                val minis = mutableListOf<View>(); collectFocusables(miniBar, minis)
                minis.sortBy { v -> val loc = IntArray(2); v.getLocationOnScreen(loc); loc[0] }
                val idx = minis.indexOf(before)
                val target = minis.getOrNull(idx + if (dir == 3) 1 else -1)
                if (target != null) { focus.setFocus(target); return true }
                if (dir == 2) { // 封面区再左：回内容区
                    val back = lastContentFocus?.takeIf { it.isShown }
                        ?: firstFocusable(pageBox) ?: navItems.getOrNull(page)
                    back?.let { focus.setFocus(it) }
                }
                return true
            }
            // 导航隐藏时焦点在最左按左键唤出导航（同网页），不必只靠返回键；
            // 同行左侧还有候选时正常左移（搜索右区左移先回键盘区）
            if (dir == 2 && store.navAutoHide && !navOpen && !dialogOpen && !inPlayer &&
                before != null && focus.zoneOf(before) in listOf("content", "search-left", "search-right") &&
                !hasLeftNeighbor(before)) {
                navOpen = true; applyNavAuto(); focus.setFocus(navItems[page])
                return true
            }
            // 纵向逐行走（内容坐标）：任何内容行不得被跳过直接进迷你条，
            // 迷你条只在最后一行再下时进入；迷你条上键回最后一行。
            if ((dir == 0 || dir == 1) && !dialogOpen && !inPlayer && before != null &&
                focus.zoneOf(before) != "nav") {
                if (moveVertical(dir, before)) return true
                return true // 纵向无处可去时停留，不让空间算法乱跳
            }
            if (focus.move(dir, allFocusables())) {
                val now = focus.focused
                if (now != null && focus.zoneOf(now) == "nav") {
                    val idx = navItems.indexOf(now)
                    if (idx >= 0 && idx != page) { showPage(idx); focus.setFocus(now) }
                }
                return true
            }
            // 迷你条左端/上/下 回内容区（下键在底栏无处可去时也回内容，不卡住）
            if (before != null && focus.zoneOf(before) == "mini" && dir != 3) {
                val target = lastContentFocus?.takeIf { it.isShown }
                    ?: firstFocusable(pageBox) ?: navItems.getOrNull(page)
                target?.let { focus.setFocus(it); return true }
            }
            return true
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) {
                    centerDownView = focus.focused; centerLongFired = false
                } else if (!centerLongFired && e.eventTime - e.downTime > 550) {
                    // 长按 OK 触发长按菜单（歌单重命名/删除、歌曲菜单），松开不再触发 OK
                    val f = centerDownView
                    @Suppress("UNCHECKED_CAST")
                    val longAct = f?.getTag(R.id.tag_long) as? () -> Unit
                    if (longAct != null) { centerLongFired = true; longAct.invoke() }
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                val f = focus.focused
                @Suppress("UNCHECKED_CAST")
                (f?.getTag(R.id.tag_long) as? () -> Unit)?.invoke()
                return true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { onBack(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { player.toggle(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (player.next(store.playMode, true)) onTrackStarted(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (player.prev()) onTrackStarted(); return true }
        }
        return super.dispatchKeyEvent(e)
    }

    fun onBack() {
        when {
            dialogOpen -> { lastBackAt = 0L; closeDialog() }
            // 沉浸：无论控制条隐藏还是显示，返回直接退出沉浸回普通播放页，不先唤出
            inPlayer && store.immersive -> {
                lastBackAt = 0L
                toggleImmersive()
            }
            inPlayer -> { lastBackAt = 0L; closePlayer() }
            inList -> {
                lastBackAt = 0L
                val back = listBack
                if (back != null) { listBack = null; back() }
                else { val rp = listReturnPage; showPage(rp); focus.setFocus(navItems[rp]) }
            }
            store.navAutoHide && !inList -> {
                lastBackAt = 0L
                if (!navOpen) { navOpen = true; applyNavAuto(); focus.setFocus(navItems[page]) }
                else {
                    val target = lastContentFocus?.takeIf { it.isShown } ?: firstFocusable(pageBox)
                    if (target != null) focus.setFocus(target)
                }
            }
            page != 0 -> { lastBackAt = 0L; showPage(0); focus.setFocus(navItems[0]) }
            else -> {
                // 首页：按两次返回退出（2 秒内），不弹确认窗、不逐层退
                val now = System.currentTimeMillis()
                if (now - lastBackAt <= 2000) finish()
                else { lastBackAt = now; toast("再按一次退出") }
            }
        }
    }
    override fun onBackPressed() = onBack()

    // ---------- 迷你播放条 ----------
    private lateinit var miniInfo: LinearLayout
    private lateinit var miniCover: TextView
    private lateinit var miniCoverImg: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniTime: TextView
    private lateinit var miniDur: TextView
    private lateinit var miniPlayBtn: IconView
    private lateinit var miniLikeBtn: IconView
    private lateinit var miniModeBtn: IconView
    var miniProgress: View? = null
    private lateinit var miniProgressFill: View

    /** 圆形矢量图标按钮（不用 emoji/汉字字形，电视字体下不糊） */
    private fun roundBtn(icon: String, size: Int, font: Float = 0f, zone: String,
                         onOk: () -> Unit): IconView {
        val iv = IconView(this, icon)
        iv.iconScale = when (size) { // SVG盒/按钮,同网页 .ctlBtn svg/.playBtn svg
            58 -> 34f / 58f; 72 -> 42f / 72f; 76 -> 40f / 76f
            84 -> 40f / 84f; 110 -> 52f / 110f; else -> 0.58f }
        if (size == 84 || size == 110) iv.setTag(R.id.tag_scale, 1.1f) // 同网页 .playBtn.focused
        val imm = store.immersive && zone == "player"
        iv.iconColor = if (imm) Color.WHITE else C.WHITE
        // 按钮底跟随主题：沉浸半透明白底+白图标，深色半透明白底+白图标，明亮主题色底+深图标
        val fill = if (imm) Color.argb(48, 255, 255, 255) else C.BTN
        iv.background = ui.solid(fill, size / 2)
        iv.setTag(R.id.tag_zone, zone)
        iv.setTag(R.id.tag_radius, size / 2)
        ui.focusable(iv, onOk)
        return iv
    }
    fun modeIcon(): String = when (store.playMode) { 1 -> "shuffle"; 2 -> "repeatOne"; else -> "repeat" }

    private fun buildMini() {
        miniBar = ui.hbox()
        miniBar.background = ui.glass(55, C.PANEL, C.GLASS_LINE)
        miniBar.gravity = Gravity.CENTER_VERTICAL
        miniBar.setPadding(ui.px(34), 0, ui.px(34), 0) // 同网页 #mini padding 0 34,高110
        // 封面+歌名合并为一个可聚焦停靠点：OK/点击进播放页。
        // 左右内边距12 + 右外边距12，聚焦放大1.03的描边完整落在留白内不被裁/不压进度区。
        miniInfo = ui.hbox()
        miniInfo.gravity = Gravity.CENTER_VERTICAL
        miniInfo.setPadding(ui.px(8), ui.px(8), ui.px(16), ui.px(8)) // 同网页 #miniOpen padding 8 16 8 8
        miniInfo.setTag(R.id.tag_zone, "mini")
        ui.focusable(miniInfo, { openPlayer() })
        miniCover = ui.text("♪", 32f, C.WHITE, true)
        miniCover.gravity = Gravity.CENTER
        miniCover.background = ui.gradient(C.BLUE, C.PURPLE, 42)
        val miniCoverBox = FrameLayout(this)
        miniCoverBox.addView(miniCover, FrameLayout.LayoutParams(-1, -1))
        miniCoverImg = ImageView(this)
        miniCoverImg.scaleType = ImageView.ScaleType.CENTER_CROP
        miniCoverImg.visibility = View.GONE
        miniCoverBox.addView(miniCoverImg, FrameLayout.LayoutParams(-1, -1))
        miniInfo.addView(miniCoverBox, ui.lp(72, 72))
        val meta = ui.vbox()
        miniTitle = ui.text("未在播放", 31f, C.WHITE, true)
        miniTitle.maxLines = 1; miniTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        miniArtist = ui.text("选一首歌开始", 24f, C.WHITE60)
        miniArtist.maxLines = 1; miniArtist.ellipsize = android.text.TextUtils.TruncateAt.END
        meta.addView(miniTitle); meta.addView(miniArtist)
        miniInfo.addView(meta, ui.lp(210, -2, 24, 0, 0, 0))
        miniInfo.setTag(R.id.tag_scale, 1.05f) // 同网页通用 .focused
        miniInfo.setTag(R.id.tag_radius, 55)
        miniBar.addView(miniInfo, ui.lp(342, 100, 0, 0, 24, 0))

        val progBox = ui.hbox(); progBox.gravity = Gravity.CENTER_VERTICAL
        miniTime = ui.text("00:00", 22f, C.WHITE60)
        progBox.addView(miniTime, ui.lp(64, -2))
        val track = FrameLayout(this); track.clipChildren = false; track.clipToPadding = false
        track.background = ui.solid(C.GLASS_LINE, 3)
        miniProgressFill = View(this); miniProgressFill.background = ui.solid(C.WHITE, 3)
        track.addView(miniProgressFill, FrameLayout.LayoutParams(0, -1))
        progBox.addView(track, ui.lp(288, 6, 16, 0, 16, 0))
        miniDur = ui.text("00:00", 22f, C.WHITE60)
        progBox.addView(miniDur, ui.lp(64, -2))
        progBox.setTag(R.id.tag_zone, "mini")
        progBox.isFocusable = false // 迷你条进度仅显示，不可聚焦/不可点
        progBox.isClickable = false
        miniProgress = progBox
        miniBar.addView(progBox, ui.lp(448, 80, 0, 0, 24, 0))

        // 钮58/播放84,gap24,同网页 .ctlBtn/.playBtn/#mini gap
        miniBar.addView(roundBtn("prev", 58, 0f, "mini") { if (player.prev()) onTrackStarted() }, ui.lp(58, 58, 0, 0, 24, 0))
        miniPlayBtn = roundBtn("play", 84, 0f, "mini") { player.toggle() }
        miniPlayBtn.background = ui.solid(C.PILL, 42); miniPlayBtn.iconColor = C.PILL_TEXT
        miniBar.addView(miniPlayBtn, ui.lp(84, 84, 0, 0, 24, 0))
        miniBar.addView(roundBtn("next", 58, 0f, "mini") { if (player.next(store.playMode, true)) onTrackStarted() }, ui.lp(58, 58, 0, 0, 24, 0))
        miniLikeBtn = roundBtn("heart", 58, 0f, "mini") { toggleLikeCurrent() }
        miniBar.addView(miniLikeBtn, ui.lp(58, 58, 0, 0, 24, 0))
        miniModeBtn = roundBtn(modeIcon(), 58, 0f, "mini") { cycleMode() }
        miniBar.addView(miniModeBtn, ui.lp(58, 58, 0, 0, 24, 0))
        miniBar.addView(roundBtn("list", 58, 0f, "mini") { showQueue() }, ui.lp(58, 58, 0, 0, 0, 0))
        root.addView(miniBar, ui.flp(1400, 110, Gravity.BOTTOM or Gravity.LEFT, 260, 0, 0, 32))
    }

    fun modeLabel(): String {
        val base = when (store.playMode) { 1 -> "随机"; 2 -> "单曲"; else -> "顺序" }
        return if (store.infinite) "$base∞" else base
    }
    fun onPlaybackCompleted() {
        if (player.next(store.playMode, false)) { onTrackStarted(); return }
        if (store.infinite && infiniteNext()) { onTrackStarted(); return }
        refreshMini(); if (inPlayer) refreshPlayer()
    }
    /** 无限播放：队列播完按同歌手>同专辑>随机（避开最近10首）从本地曲库续播 */
    fun infiniteNext(): Boolean {
        val cur = player.current ?: return false
        val pool = (player.queue + visibleLocalSongs + store.downloads + store.onlineSongs.values)
            .distinctBy { it.key() }.filter { it.key() != cur.key() }
        if (pool.isEmpty()) return false
        val recentKeys = store.recent.take(10).toSet()
        val pick = pool.filter { it.artist == cur.artist && it.key() !in recentKeys }.randomOrNull()
            ?: pool.filter { it.artist == cur.artist }.randomOrNull()
            ?: pool.filter { it.album.isNotEmpty() && it.album == cur.album && it.key() !in recentKeys }.randomOrNull()
            ?: pool.filter { it.key() !in recentKeys }.randomOrNull()
            ?: pool.random()
        val q = player.queue.toMutableList(); q.add(pick); player.queue = q
        player.queue = q
        player.playAt(q.size - 1)
        toast("无限播放：续播 ${pick.title}")
        return true
    }
    fun cycleMode() {
        store.playMode = (store.playMode + 1) % 3
        miniModeBtn.icon = modeIcon(); miniModeBtn.badge = if (store.infinite) "∞" else ""
        toast("播放模式：${modeLabel()}")
        if (inPlayer) refreshPlayer()
    }
    fun fmt(ms: Int): String { val s = ms / 1000; return "%02d:%02d".format(s / 60, s % 60) }

    fun refreshMini() {
        val cur = player.current
        miniTitle.text = cur?.title ?: "未在播放"
        miniArtist.text = cur?.artist ?: "选一首歌开始"
        miniCover.text = cur?.title?.take(1) ?: "♪"
        if (cur != null && cur.img.isNotEmpty()) Img.load(cur.img, miniCoverImg, ui.px(42))
        else miniCoverImg.visibility = View.GONE
        miniPlayBtn.icon = if (player.isPlaying) "pause" else "play"
        val likedMini = cur != null && store.likes.contains(cur.key())
        miniLikeBtn.icon = if (likedMini) "heartFill" else "heart"
        miniLikeBtn.iconColor = if (likedMini) C.RED else C.WHITE
        miniModeBtn.icon = modeIcon()
        miniModeBtn.badge = if (store.infinite) "∞" else ""
        updateProgress()
    }
    fun updateProgress() {
        val dur = player.durationMs; val pos = player.positionMs
        miniTime.text = fmt(pos); if (::miniDur.isInitialized) miniDur.text = fmt(dur)
        val w = if (dur > 0) (ui.px(288) * pos / dur) else 0
        miniProgressFill.layoutParams = FrameLayout.LayoutParams(w, -1)
        if (inPlayer) updatePlayerProgress(pos, dur)
    }

    fun playSong(song: Song, queue: List<Song>) {
        queue.forEach { store.rememberOnline(it) }
        player.play(song, queue); onTrackStarted()
    }
    fun onTrackStarted() {
        val cur = player.current ?: return
        store.recent.remove(cur.key()); store.recent.add(0, cur.key())
        if (store.recent.size > 100) store.recent = store.recent.take(100).toMutableList()
        store.saveRecent()
        store.statPlays += 1
        store.addStatSong(cur.key(), cur.artist)
        store.setLastPlayedAt(cur.key())
        store.setAddedAt(cur.key())
        refreshMini(); if (inPlayer) refreshPlayer()
    }
    fun toggleLike(song: Song) {
        if (store.likes.contains(song.key())) { store.likes.remove(song.key()); toast("已取消喜欢") }
        else { store.likes.add(0, song.key()); store.setAddedAt(song.key()); toast("已加入喜欢") }
        store.saveLikes(); refreshMini()
    }
    fun toggleLikeCurrent() { player.current?.let { toggleLike(it) } ?: toast("还没有在播的歌") }

    // ---------- 通用组件 ----------
    fun pageTitle(title: String, sub: String = ""): View {
        val box = ui.hbox(); box.gravity = Gravity.CENTER_VERTICAL
        box.addView(ui.text(title, 52f, C.WHITE, true))
        if (sub.isNotEmpty()) box.addView(ui.text(sub, 26f, C.WHITE60), ui.lp(-2, -2, 32, 8, 0, 0))
        return box
    }
    fun sectionTitle(t: String): View {
        val tv = ui.text(t, 36f, C.WHITE, true)
        tv.layoutParams = ui.lp(-2, -2, 0, 44, 0, 20)
        return tv
    }
    val coverColors = listOf(
        Color.parseColor("#0E7490") to Color.parseColor("#1D4ED8"),
        Color.parseColor("#1E40AF") to Color.parseColor("#6D28D9"),
        Color.parseColor("#6D28D9") to Color.parseColor("#9F1239"),
        Color.parseColor("#B45309") to Color.parseColor("#9F1239"),
        Color.parseColor("#047857") to Color.parseColor("#0E7490"),
        Color.parseColor("#BE185D") to Color.parseColor("#6D28D9")
    )
    /** 封面：有在线封面图显示图片，否则彩色字块回退 */
    fun coverView(song: Song?, size: Int, radius: Int = 20): View {
        val box = FrameLayout(this)
        val tv = ui.text(song?.title?.take(1) ?: "♪", size * 0.42f, C.WHITE, true)
        tv.gravity = Gravity.CENTER
        val (c1, c2) = coverColors[Math.abs((song?.key() ?: "").hashCode()) % coverColors.size]
        tv.background = ui.gradient(c1, c2, radius)
        box.addView(tv, FrameLayout.LayoutParams(-1, -1))
        if (song != null && song.img.isNotEmpty()) {
            val iv = ImageView(this)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            box.addView(iv, FrameLayout.LayoutParams(-1, -1))
            Img.load(song.img, iv, ui.px(radius))
        }
        return box
    }

    fun songRow(song: Song, index: Int, queue: List<Song>,
                listKind: String = "", listPageKey: String = "",
                rebuildList: (() -> Unit)? = null): View {
        val row = ui.hbox(); row.gravity = Gravity.CENTER_VERTICAL
        row.background = ui.glass(24, Color.TRANSPARENT, Color.TRANSPARENT) // 同网页 .songRow 透明底
        row.setPadding(ui.px(24), ui.px(10), ui.px(24), ui.px(10))
        row.addView(ui.text("${index + 1}", 28f, C.WHITE60, true), ui.lp(56, -2))
        row.addView(coverView(song, 72, 14), ui.lp(72, 72, 0, 0, 24, 0))
        val meta = ui.vbox()
        val t = ui.text(song.title, 30f, C.WHITE, true); t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
        val a = ui.text(song.artist + if (song.album.isNotEmpty()) " · ${song.album}" else "", 24f, C.WHITE60)
        a.maxLines = 1; a.ellipsize = android.text.TextUtils.TruncateAt.END
        meta.addView(t); meta.addView(a)
        row.addView(meta, ui.lp(980, -2))
        val liked = store.likes.contains(song.key())
        val heart = IconView(this, if (liked) "heartFill" else "heart")
        heart.iconColor = if (liked) C.RED else C.WHITE40
        row.addView(heart, ui.lp(48, 48, 6, 0, 6, 0))
        row.addView(ui.text(if (song.durationMs > 0) fmt(song.durationMs.toInt()) else "--:--", 26f, C.WHITE60), ui.lp(110, -2))
        row.setTag(R.id.tag_zone, "content")
        ui.focusable(row, { playSong(song, queue) },
            { showSongMenu(song, queue, listKind, listPageKey, rebuildList) })
        row.layoutParams = ui.lp(1480, 100, 0, 4, 0, 4)
        return row
    }

    // ---------- 排序 ----------
    fun sortOptions(kind: String): List<String> = when (kind) {
        "likes" -> listOf("最近添加", "最早添加", "歌名", "歌手", "播放次数")
        "recent" -> listOf("最近播放", "播放次数", "歌名", "歌手")
        else -> listOf("歌单顺序", "最近添加", "最早添加", "歌名", "歌手", "播放次数")
    }
    fun sortedSongs(songs: List<Song>, kind: String, pageKey: String): List<Song> {
        val mode = store.sortPref(pageKey, sortOptions(kind).first())
        val idx = songs.withIndex().associate { it.value.key() to it.index }
        fun added(sg: Song) = store.addedAt(sg.key()).takeIf { it > 0 }
            ?: (Long.MAX_VALUE / 2 - (idx[sg.key()] ?: 0) * 1000L)
        fun played(sg: Song) = store.lastPlayedAt(sg.key()).takeIf { it > 0 }
            ?: (Long.MAX_VALUE / 2 - (idx[sg.key()] ?: 0) * 1000L)
        val coll = java.text.Collator.getInstance(java.util.Locale.CHINA)
        return when (mode) {
            "最近添加" -> songs.sortedByDescending { added(it) }
            "最早添加" -> songs.sortedBy { added(it) }
            "最近播放" -> songs.sortedByDescending { played(it) }
            "歌名" -> songs.sortedWith(compareBy(coll) { it.title })
            "歌手" -> songs.sortedWith(compareBy(coll) { it.artist })
            "播放次数" -> songs.sortedWith(
                compareByDescending<Song> { store.statSongCount(it.key()) }
                    .thenByDescending { played(it) })
            else -> songs
        }
    }

    fun songListPage(title: String, songsIn: List<Song>, emptyTip: String,
                     kind: String = "playlist", pageKey: String = "playlist:$title"): View {
        val songs = sortedSongs(songsIn, kind, pageKey)
        val box = ui.vbox(); box.setPadding(ui.px(64), ui.px(48), ui.px(64), ui.px(180))
        val head = ui.hbox(); head.gravity = Gravity.CENTER_VERTICAL
        val titleTv = ui.text(title, 52f, C.WHITE, true)
        titleTv.maxLines = 1; titleTv.ellipsize = android.text.TextUtils.TruncateAt.END
        val hasClear = kind == "recent" && songs.isNotEmpty()
        head.addView(titleTv, ui.lp(if (hasClear) 900 else 1100, -2)) // 标题限宽省略，按钮收进右安全边距（内宽1512）
        head.addView(ui.text("${songs.size} 首", 26f, C.WHITE60), ui.lp(-2, -2, 32, 8, 0, 0))
        val curSort = store.sortPref(pageKey, sortOptions(kind).first())
        // 排序是小号文字按钮（无底框）
        val sortBtn = ui.text("排序：$curSort ▾", 24f, C.WHITE60, true)
        sortBtn.gravity = Gravity.CENTER
        sortBtn.setTag(R.id.tag_zone, "content")
        ui.focusable(sortBtn, {
            showDialog("排序方式", sortOptions(kind).map { opt ->
                (if (opt == curSort) "✓ " else "") + opt to {
                    store.setSortPref(pageKey, opt); closeDialog()
                    // 重建当前列表页并把焦点放回排序入口
                    val v = songListPage(title, songsIn, emptyTip, kind, pageKey)
                    pageBox.removeAllViews()
                    pageBox.addView(v, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
                    val lst = mutableListOf<View>(); collectFocusables(v, lst)
                    lst.firstOrNull { it is TextView && it.text.toString().startsWith("排序") }
                        ?.let { focus.setFocus(it) }
                }
            })
        })
        head.addView(sortBtn, ui.lp(if (hasClear) 220 else 240, 56, 24, 0, 0, 0))
        if (kind == "recent" && songs.isNotEmpty()) {
            val clearBtn = ui.text("清空记录", 28f, C.WHITE, true)
            clearBtn.gravity = Gravity.CENTER; clearBtn.background = ui.glass(36)
            clearBtn.setTag(R.id.tag_zone, "content")
            ui.focusable(clearBtn, {
                showDialog("清空最近播放", listOf(
                    "确认清空" to {
                        store.recent.clear(); store.saveRecent(); closeDialog()
                        showPage(3); toast("最近播放已清空")
                    },
                    "取消" to { closeDialog() }
                ), "只清播放记录，不删歌曲和喜欢")
            })
            head.addView(clearBtn, ui.lp(200, 72, 20, 0, 0, 0))
        }
        box.addView(head)
        box.addView(ui.spacer(1, 28))
        if (songs.isEmpty()) {
            box.addView(ui.text(emptyTip, 30f, C.WHITE60))
            val btn = ui.text("去首页逛逛", 30f, C.WHITE, true)
            btn.gravity = Gravity.CENTER; btn.background = ui.glass(36)
            btn.setTag(R.id.tag_zone, "content")
            ui.focusable(btn, { showPage(0); focus.setFocus(navItems[0]) })
            box.addView(btn, ui.lp(320, 84, 0, 36, 0, 0))
        } else songs.forEachIndexed { i, sg ->
            box.addView(songRow(sg, i, songs, kind, pageKey) {
                // 移歌/移除/删下载后按最新数据重建本列表，焦点落回同位置附近
                val fresh = when {
                    kind == "likes" -> store.likes.mapNotNull { songByKey(it) }
                    kind == "recent" -> store.recent.mapNotNull { songByKey(it) }
                    pageKey == "downloads" -> store.downloads.toList()
                    pageKey == "local" -> visibleLocalSongs
                    pageKey.startsWith("playlist:") -> store.playlists
                        .firstOrNull { it.id == pageKey.removePrefix("playlist:") }
                        ?.songKeys?.mapNotNull { songByKey(it) } ?: emptyList()
                    else -> songsIn.filter { it.key() != sg.key() }
                }
                val v = songListPage(title, fresh, emptyTip, kind, pageKey)
                pageBox.removeAllViews()
                pageBox.addView(v, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
                val lst = mutableListOf<View>(); collectFocusables(v, lst)
                val rows = lst.filter { it.layoutParams?.height == ui.px(100) }
                (rows.getOrNull(i.coerceAtMost((rows.size - 1).coerceAtLeast(0)))
                    ?: lst.firstOrNull())?.let { focus.setFocus(it) }
            })
        }
        if (pageKey == "local" && hiddenLocalCount > 0) {
            val btn = ui.text("恢复已移除的 $hiddenLocalCount 首（不删文件）", 28f, C.WHITE, true)
            btn.gravity = Gravity.CENTER; btn.background = ui.glass(36)
            btn.setTag(R.id.tag_zone, "content")
            ui.focusable(btn, {
                val n = hiddenLocalCount
                store.hiddenLocal.clear(); store.saveHiddenLocal()
                val v = songListPage(title, visibleLocalSongs, emptyTip, kind, pageKey)
                pageBox.removeAllViews()
                pageBox.addView(v, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
                firstFocusable(v)?.let { focus.setFocus(it) }
                toast("已恢复 $n 首本地音乐")
            })
            box.addView(btn, ui.lp(560, 84, 0, 32, 0, 0))
        }
        return box
    }

    fun playlistCard(name: String, count: Int, first: Song?, onOk: () -> Unit,
                     onLong: (() -> Unit)? = null, keyTag: String? = null,
                     coverImg: String = ""): View {
        val card = ui.vbox()
        card.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(8))
        val coverSong = if (coverImg.isNotEmpty())
            Song("cover", name, "", img = coverImg) else first
        card.addView(coverView(coverSong, 260), ui.lp(260, 260))
        val t = ui.text(name, 28f, C.WHITE, true); t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
        card.addView(t, ui.lp(260, -2, 0, 14, 0, 4))
        card.addView(ui.text("$count 首", 24f, C.WHITE60))
        card.setTag(R.id.tag_zone, "content")
        if (keyTag != null) card.setTag(R.id.tag_key, keyTag)
        ui.focusable(card, onOk, onLong)
        card.layoutParams = ui.lp(276, 376, 0, 0, 20, 0)
        return card
    }

    // ---------- 首页真实数据（音源平台榜单/推荐，30 分钟缓存） ----------
    private var homeFeed: HomeFeed.Feed? = null
    private var homeFeedKey = ""
    private var homeFeedLoading = false
    private var homeFeedFailToastAt = 0L

    fun maybeRefreshHomeFeed(force: Boolean = false) {
        if (!::lx.isInitialized || !lx.ready) return
        val platform = HomeFeed.pickPlatform(lx.sources.keys) ?: return
        val key = lx.sources.keys.sorted().joinToString(",")
        val fresh = homeFeed != null && homeFeedKey == key &&
            System.currentTimeMillis() - homeFeed!!.fetchedAt < 30 * 60 * 1000L
        if (fresh && !force) return
        if (homeFeedLoading) return
        homeFeedLoading = true
        val hadFeed = homeFeed != null
        Thread {
            try {
                val feed = HomeFeed.fetch(platform)
                store.rememberOnlineBatch(
                    (feed.daily + feed.ranks).flatMap { it.songs }.distinctBy { it.key() })
                runOnUiThread {
                    homeFeedLoading = false
                    homeFeed = feed; homeFeedKey = key
                    // 首次拿到数据立刻刷新首页；已有数据时不打断正在浏览的焦点，下次进首页生效
                    val focusInContent = focus.focused != null &&
                        focus.zoneOf(focus.focused!!) == "content"
                    if (inForeground && page == 0 && !dialogOpen && !inPlayer && !inList &&
                        (!hadFeed || !focusInContent)) showPage(0)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    homeFeedLoading = false
                    // 失败回退本地/演示，30 分钟内只提示一次不刷屏
                    if (System.currentTimeMillis() - homeFeedFailToastAt > 30 * 60 * 1000L) {
                        homeFeedFailToastAt = System.currentTimeMillis()
                        toast("首页推荐加载失败，已显示本地内容，检查电视网络")
                    }
                }
            }
        }.start()
    }

    // ---------- 首页 ----------
    fun buildHome(): View {
        val box = ui.vbox(); box.setPadding(ui.px(64), ui.px(48), ui.px(64), ui.px(180))
        val head = ui.hbox(); head.gravity = Gravity.CENTER_VERTICAL
        head.addView(ui.text("首页", 52f, C.WHITE, true))
        val quote = ui.text(Quotes.launch(store), 26f, C.WHITE60)
        quote.maxLines = 1; quote.ellipsize = android.text.TextUtils.TruncateAt.END
        head.addView(quote, ui.lp(1100, -2, 36, 10, 0, 0))
        box.addView(head)

        val feed = homeFeed
        val platName = feed?.let { OnlineSearch.platformName[it.platform] ?: it.platform }
        box.addView(sectionTitle(
            if (feed != null) "每日推荐 · $platName" else "每日推荐（本地）"))
        val dailyRow = ui.hbox(); dailyRow.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12))
        if (feed != null) {
            for (pl in feed.daily) {
                dailyRow.addView(playlistCard(pl.name, pl.count, pl.songs.firstOrNull(), {
                    if (pl.songs.isEmpty()) toast("这个歌单还是空的")
                    else openList(pl.name, pl.songs, "feed:${pl.name}")
                }, coverImg = pl.cover))
            }
        } else {
            val pools = listOf(
                "本地音乐" to visibleLocalSongs,
                "已下载" to store.downloads,
                "最近在听" to store.recent.mapNotNull { songByKey(it) },
                "我的喜欢" to store.likes.mapNotNull { songByKey(it) }
            )
            for ((name, songs) in pools) {
                dailyRow.addView(playlistCard(name, songs.size, songs.firstOrNull(), {
                    if (songs.isEmpty() && name != "本地音乐") toast("这里还没有歌：导入音源搜歌，或把音乐文件放进电视/U盘")
                    else openList(name, songs, if (name == "本地音乐") "local" else "playlist:$name")
                }))
            }
        }
        box.addView(hScrollRow(dailyRow))

        box.addView(sectionTitle(
            if (feed != null) "排行榜 · $platName" else "排行榜（本地播放统计）"))
        val rankRow = ui.hbox(); rankRow.setPadding(ui.px(12), ui.px(10), ui.px(12), ui.px(10))
        val ranks = listOf(
            Triple("热歌榜", "flame", Color.rgb(239,68,68)), Triple("新歌榜", "star", Color.rgb(168,85,247)), Triple("飙升榜", "trend", Color.rgb(34,211,238))
        )
        val sorted = allSongs.sortedByDescending { store.statSongCount(it.key()) }
        for ((ri, r) in ranks.withIndex()) {
            val feedRank = feed?.ranks?.getOrNull(ri)
            val rankSongs = feedRank?.songs ?: sorted
            val card = ui.vbox()
            card.background = ui.glass(32, Color.argb(41, Color.red(r.third), Color.green(r.third), Color.blue(r.third)), Color.TRANSPARENT, 0) // 无描边/投影，防竖痕
            card.elevation = 0f; card.outlineProvider = null
            card.setPadding(ui.px(28), ui.px(22), ui.px(28), ui.px(22))
            val h = ui.hbox(); h.gravity = Gravity.CENTER_VERTICAL
            val badge = IconView(this, r.second); badge.iconColor = Color.WHITE; badge.iconScale = 34f / 52f
            badge.background = ui.solid(if (ri == 2) Color.rgb(8, 145, 178) else if (ri == 0) Color.rgb(220, 38, 38) else Color.rgb(147, 51, 234), 15); badge.elevation = 0f; badge.outlineProvider = null
            h.addView(badge, ui.lp(52, 52, 0, 0, 16, 0))
            h.addView(ui.text(r.first, 32f, C.WHITE, true), ui.lp(232, -2))
            h.addView(ui.text("查看 >", 24f, C.WHITE60))
            card.addView(h)
            val top = if (feedRank != null) rankSongs.take(3) else sorted.drop(ri).take(3)
            if (top.isEmpty()) card.addView(ui.text("导入音源或添加本地音乐后显示", 26f, C.WHITE60), ui.lp(-2, -2, 0, 18, 0, 0))
            top.forEachIndexed { i, s ->
                val line = ui.hbox()
                line.gravity = Gravity.CENTER_VERTICAL
                line.addView(ui.text("${i + 1}", 28f, if (i == 0) (if (ri == 2) Color.rgb(8, 145, 178) else r.third) else C.WHITE60, true), ui.lp(36, -2))
                line.addView(coverView(s, 44, 8), ui.lp(44, 44, 0, 0, 14, 0))
                val t = ui.text("${s.title} - ${s.artist}", 26f, C.WHITE)
                t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
                line.addView(t, ui.lp(292, -2))
                card.addView(line, ui.lp(-2, -2, 0, 14, 0, 0))
            }
            card.setTag(R.id.tag_zone, "content"); card.setTag(R.id.tag_scale, 1.05f)
            ui.focusable(card, {
                if (rankSongs.isEmpty()) toast("暂无数据")
                else openList(r.first, rankSongs, "rank:${r.first}")
            })
            card.layoutParams = ui.lp(452, 292, 0, 0, 28, 0)
            rankRow.addView(card)
        }
        box.addView(hScrollRow(rankRow))

        box.addView(sectionTitle("我的歌单"))
        var myRow = ui.hbox(); myRow.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12))
        box.addView(hScrollRow(myRow))
        var inRow = 0
        for (p in store.playlists) {
            if (inRow == 5) {
                myRow = ui.hbox(); myRow.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12))
                box.addView(hScrollRow(myRow)); inRow = 0
            }
            val songs = p.songKeys.mapNotNull { songByKey(it) }
            myRow.addView(playlistCard(p.name, songs.size, songs.firstOrNull(),
                { openList(p.name, songs, "playlist:${p.id}") }, { showPlaylistMenu(p) }, p.id))
            inRow++
        }
        if (inRow == 5) {
            myRow = ui.hbox(); myRow.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12))
            box.addView(hScrollRow(myRow))
        }
        val newCard = ui.vbox(); newCard.gravity = Gravity.CENTER_HORIZONTAL
        newCard.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(8))
        val plus = ui.text("＋", 72f, C.WHITE60, true); plus.gravity = Gravity.CENTER
        plus.background = ui.glass(24)
        newCard.addView(plus, ui.lp(260, 260))
        newCard.addView(ui.text("新建歌单", 28f, C.WHITE, true), ui.lp(260, -2, 0, 14, 0, 0))
        newCard.setTag(R.id.tag_zone, "content")
        ui.focusable(newCard, { createPlaylist() })
        newCard.layoutParams = ui.lp(276, 376, 0, 0, 20, 0)
        myRow.addView(newCard)
        return box
    }

    fun createPlaylist() {
        showPlaylistNameDialog("新建歌单", "我的歌单 ${store.playlists.size + 1}", "创建") { name ->
            val p = Playlist(System.currentTimeMillis().toString(), name)
            store.playlists.add(p); store.savePlaylists()
            closeDialog(); showPage(0); focusPlaylistCard(p.id)
            toast("已创建「${p.name}」，长按歌曲可加入")
        }
    }
    fun focusPlaylistCard(id: String) {
        val lst = mutableListOf<View>(); collectFocusables(pageBox, lst)
        lst.firstOrNull { it.getTag(R.id.tag_key) == id }?.let { focus.setFocus(it) }
    }
    /** 长按歌单卡菜单：重命名/删除 */
    fun showPlaylistMenu(p: Playlist) {
        showDialog(p.name, listOf(
            "重命名" to {
                showPlaylistNameDialog("重命名歌单", p.name, "保存") { name ->
                    p.name = name; store.savePlaylists()
                    closeDialog(); showPage(0); focusPlaylistCard(p.id)
                    toast("已重命名为「$name」")
                }
            },
            "删除歌单" to {
                showDialog("删除歌单", listOf(
                    "确认删除「${p.name}」" to {
                        store.playlists.remove(p); store.savePlaylists()
                        closeDialog(); showPage(0)
                        toast("已删除「${p.name}」")
                    },
                    "取消" to { closeDialog() }
                ), "歌单里的歌曲不会被删除")
            }
        ), "${p.songKeys.size} 首 · 长按/菜单键打开")
    }
    /** 歌单命名弹窗：输入框（遥控器/软键盘/扫码外接键盘均可输）+ 确定/取消 */
    fun showPlaylistNameDialog(title: String, initial: String, confirmLabel: String,
                               onConfirm: (String) -> Unit) {
        if (!inForeground) return
        if (!dialogOpen) dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(175, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.setPadding(ui.px(48), ui.px(36), ui.px(48), ui.px(36))
        panel.addView(ui.text(title, 42f, C.WHITE, true))
        panel.addView(ui.text("输入歌单名称，确定后保存", 26f, C.WHITE60), ui.lp(754, -2, 0, 12, 0, 24))
        val edit = EditText(this); ui.noFocusHalo(edit)
        edit.setText(initial); edit.setSelection(initial.length)
        edit.hint = "歌单名称"; edit.setHintTextColor(C.WHITE40)
        edit.setTextColor(C.WHITE); edit.textSize = ui.sp(32f)
        edit.background = ui.glass(20); edit.isSingleLine = true
        edit.filters = arrayOf(android.text.InputFilter.LengthFilter(30))
        edit.setPadding(ui.px(28), ui.px(18), ui.px(28), ui.px(18))
        edit.setTag(R.id.tag_zone, "dialog")
        fun confirm() {
            val name = edit.text.toString().trim()
            if (name.isEmpty()) { toast("名称不能为空"); return }
            if (name != initial && store.playlists.any { it.name == name }) {
                toast("已有同名歌单，换个名字"); return
            }
            onConfirm(name)
        }
        edit.isFocusable = true
        edit.setTag(R.id.tag_ok, { confirm() })
        panel.addView(edit, ui.lp(754, 92))
        val btnRow = ui.hbox()
        val okBtn = ui.text(confirmLabel, 30f, C.PILL_TEXT, true); okBtn.gravity = Gravity.CENTER
        okBtn.background = ui.solid(C.PILL, 40); okBtn.setTag(R.id.tag_zone, "dialog")
        okBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(okBtn, { confirm() })
        btnRow.addView(okBtn, ui.lp(360, 84, 0, 28, 24, 0))
        val cancelBtn = ui.text("取消", 30f, C.WHITE, true); cancelBtn.gravity = Gravity.CENTER
        cancelBtn.background = ui.glass(40); cancelBtn.setTag(R.id.tag_zone, "dialog")
        cancelBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(cancelBtn, { closeDialog() })
        btnRow.addView(cancelBtn, ui.lp(360, 84, 0, 28, 0, 0))
        panel.addView(btnRow)
        dialogLayer.addView(panel, ui.flp(850, 470, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        focus.setFocus(edit)
        edit.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // 二级列表页（歌单详情/本地/下载等），Esc 回来源页
    private var listReturnPage = 0
    private var inList = false
    private var listBack: (() -> Unit)? = null // 二级页返回动作（如专辑列表回歌手页），空则回来源页
    fun openList(title: String, songs: List<Song>, pageKey: String = "playlist:$title",
                 back: (() -> Unit)? = null) {
        if (back == null) listReturnPage = page
        listBack = back; inList = true
        pageBox.removeAllViews()
        val tip = when (pageKey) {
            "downloads" -> "还没有下载的歌，长按在线歌曲选「下载到本地」"
            "local" -> "电视/U盘里没扫到本地音乐，把 mp3/flac 放进电视存储或插 U 盘再进来"
            else -> "这里还没有歌，长按歌曲选「加入歌单」添加"
        }
        val v = songListPage(title, songs, tip, "playlist", pageKey)
        pageBox.addView(v, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
        contentScroll.scrollTo(0, 0)
        firstFocusable(v)?.let { focus.setFocus(it) }
    }

    fun buildLikes(): View = songListPage("喜欢", store.likes.mapNotNull { songByKey(it) },
        "还没有喜欢的歌，长按歌曲或点迷你条爱心添加", "likes", "likes")
    fun buildRecent(): View = songListPage("最近播放", store.recent.mapNotNull { songByKey(it) },
        "还没有播放记录，导入音源搜一首歌播放后会出现在这里", "recent", "recent")

    // ---------- 搜索 ----------
    private var searchQuery = ""
    private lateinit var searchInput: EditText
    private var searchImeOpen = false
    private var searchSyncing = false
    private fun hideSearchIme() {
        searchImeOpen = false
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }
    private lateinit var searchRight: LinearLayout
    private val searchRenderRunnable = Runnable { refreshSearchRight() }
    private var lastOnlineRenderAt = 0L
    /** 打字不阻塞按键：输入框立即更新，右侧结果防抖180ms再渲染 */
    private fun scheduleSearchRender() {
        handler.removeCallbacks(searchRenderRunnable)
        handler.postDelayed(searchRenderRunnable, 180)
    }

    fun buildSearch(): View {
        val box = ui.hbox(); box.setPadding(ui.px(64), ui.px(48), ui.px(64), ui.px(160))
        val left = ui.vbox()
        // 搜索框可选中：OK/点击调电视自带键盘（系统 IME）输入，同步搜索；
        // 也可用下方字母键盘/扫码。上下只在左区走，右键才跨到结果区。
        searchInput = EditText(this)
        searchInput.setText(searchQuery); searchInput.setSelection(searchQuery.length)
        searchInput.hint = "输入首字母、全拼或中文（OK 用电视键盘）"
        searchInput.setHintTextColor(C.WHITE40); searchInput.setTextColor(C.WHITE)
        searchInput.textSize = ui.sp(29f); searchInput.isSingleLine = true
        searchInput.background = ui.glass(44)
        ui.noFocusHalo(searchInput); searchInput.setShadowLayer(0f, 0f, 0f, 0)
        searchInput.gravity = Gravity.CENTER_VERTICAL
        searchInput.setPadding(ui.px(32), 0, ui.px(32), 0)
        searchInput.setTag(R.id.tag_zone, "search-left")
        searchInput.setTag(R.id.tag_radius, 44)
        searchInput.isFocusable = true; searchInput.isClickable = true
        searchInput.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        searchInput.setOnEditorActionListener { _, _, _ -> hideSearchIme(); true }
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                if (searchSyncing) return
                val q = e?.toString() ?: ""
                if (q != searchQuery) { searchQuery = q; refreshSearch() }
            }
        })
        fun openIme() {
            focus.setFocus(searchInput); searchInput.requestFocus()
            searchImeOpen = true
            searchInput.post {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(searchInput, InputMethodManager.SHOW_FORCED)
            }
        }
        searchInput.setTag(R.id.tag_ok, { openIme() })
        searchInput.setOnClickListener { openIme() }
        left.addView(searchInput, ui.lp(600, 86, 0, 0, 0, 28))
        val funcRow = ui.hbox()
        // 与网页版统一：清空/扫码输入/+=@/删除 四键 + 6 列字母键盘
        for ((label, act) in listOf(
            "清空" to { searchQuery = ""; refreshSearch() },
            "扫码输入" to { showQrDialog("search") },
            "+=@" to {
                showDialog("符号", "+=@#&-_'.".map { c ->
                    c.toString() to {
                        if (searchQuery.length < 18) searchQuery += c
                        closeDialog(); refreshSearch()
                    }
                })
            },
            "删除" to { if (searchQuery.isNotEmpty()) { searchQuery = searchQuery.dropLast(1); refreshSearch() } }
        )) {
            val b = ui.text(label, 26f, C.WHITE, true); b.gravity = Gravity.CENTER
            b.background = ui.glass(22); b.setTag(R.id.tag_zone, "search-left")
            ui.focusable(b, act)
            funcRow.addView(b, ui.lp(138, 74, 0, 0, 16, 0))
        }
        left.addView(funcRow)
        val keys = listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ1234", "567890")
        for (rowStr in keys) {
            val row = ui.hbox()
            for (ch in rowStr) {
                val k = ui.text(ch.toString(), 32f, C.WHITE, true); k.gravity = Gravity.CENTER
                k.background = ui.glass(20); k.setTag(R.id.tag_zone, "search-left")
                ui.focusable(k, { if (searchQuery.length < 18) { searchQuery += ch.lowercaseChar(); refreshSearch() } })
                row.addView(k, ui.lp(88, 86, 0, 14, 14, 0))
            }
            left.addView(row)
        }
        box.addView(left, ui.lp(640, -2, 0, 0, 48, 0))
        searchRight = ui.vbox()
        box.addView(searchRight, ui.lp(800, -2))
        refreshSearchRight()
        return box
    }

    // 在线搜索状态（音源平台合并结果）
    private var onlineResults: List<Song> = emptyList()
    private var onlineState = "" // "" 未搜 / searching / error:msg / done
    private var onlineSeq = 0
    private val onlineRunnable = Runnable { runOnlineSearch() }

    fun refreshSearch() {
        if (::searchInput.isInitialized && searchInput.text.toString() != searchQuery) {
            searchSyncing = true
            searchInput.setText(searchQuery)
            searchInput.setSelection(searchQuery.length)
            searchSyncing = false
        }
        if (searchQuery.isEmpty()) {
            onlineResults = emptyList(); onlineState = ""
            handler.removeCallbacks(onlineRunnable)
        } else scheduleOnlineSearch()
        scheduleSearchRender()
    }

    fun scheduleOnlineSearch() {
        handler.removeCallbacks(onlineRunnable)
        handler.postDelayed(onlineRunnable, 250) // 防抖 700->250ms
    }

    private val onlineCache = java.util.concurrent.ConcurrentHashMap<String, List<Song>>()
    private fun runOnlineSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty() || !::lx.isInitialized || !lx.ready) return
        // 缓存命中直接出结果，不发请求
        onlineCache[q]?.let {
            onlineResults = it; onlineState = "done"
            if (page == 1 && !dialogOpen) refreshSearchRight()
            return
        }
        val seq = ++onlineSeq
        onlineState = "searching"
        if (page == 1) refreshSearchRight()
        val platforms = lx.sources.keys.toList()
        Thread {
            val merged = java.util.Collections.synchronizedList(mutableListOf<Song>())
            val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
            // 汉字直搜单路；只有纯字母首字母才走建议词扩展多路
            val isInitials = q.length >= 2 && q.all { it in 'a'..'z' || it in 'A'..'Z' }
            val terms = if (isInitials) {
                val sug = try { OnlineSearch.suggestTerms(q) } catch (e: Exception) { emptyList() }
                (sug + q).distinct()
            } else listOf(q)
            val jobs = platforms.flatMap { src -> terms.map { term -> src to term } }
            val remaining = java.util.concurrent.atomic.AtomicInteger(jobs.size)
            // 各平台并行，先回来的先上屏，不等最慢的平台
            for ((src, term) in jobs) {
                Thread {
                    try {
                        val r = OnlineSearch.search(src, term, if (term == q) 10 else 12)
                        merged.addAll(r)
                    } catch (e: Exception) {
                        errors.add("${OnlineSearch.platformName[src] ?: src}失败")
                    }
                    val left = remaining.decrementAndGet()
                    val snapshot = synchronized(merged) { merged.toList() }
                    runOnUiThread {
                        if (seq != onlineSeq || q != searchQuery.trim()) return@runOnUiThread
                        onlineResults = rankSearchResults(
                            snapshot.distinctBy { it.source + it.id }, q)
                        onlineState = when {
                            left > 0 -> "searching"
                            snapshot.isNotEmpty() -> "done"
                            errors.isNotEmpty() ->
                                "error:在线搜索失败（${errors.joinToString("、")}），检查电视网络"
                            else -> "done"
                        }
                        if (left == 0 && snapshot.isNotEmpty())
                            onlineCache[q] = onlineResults
                        val now = System.currentTimeMillis()
                        if (page == 1 && !dialogOpen &&
                            (left == 0 || now - lastOnlineRenderAt > 350)) {
                            lastOnlineRenderAt = now; refreshSearchRight()
                        }
                    }
                }.start()
            }
            if (jobs.isEmpty()) runOnUiThread {
                if (seq == onlineSeq) { onlineState = "done"; if (page == 1) refreshSearchRight() }
            }
        }.start()
    }

    /** 首字母输入时中文优先：歌名/歌手拼音首字母匹配 > 其他中文 > 英文靠后 */
    fun rankSearchResults(list: List<Song>, q: String): List<Song> {
        val query = q.lowercase()
        val isInitials = query.length >= 2 && query.all { it in 'a'..'z' }
        if (!isInitials) return list
        fun hasZh(t: String) = t.any { it in '\u4e00'..'\u9fff' }
        fun score(sg: Song): Int {
            val tInit = Pinyin.initials(sg.title)
            val aInit = Pinyin.initials(sg.artist)
            return when {
                tInit.startsWith(query) -> 0
                aInit.startsWith(query) -> 1
                tInit.contains(query) || aInit.contains(query) -> 2
                hasZh(sg.title) || hasZh(sg.artist) -> 3
                else -> 4 // 英文结果靠后
            }
        }
        return list.withIndex()
            .sortedWith(compareBy({ score(it.value) }, { it.index }))
            .map { it.value }
    }

    fun searchResults(): List<Song> {
        if (searchQuery.isEmpty()) return emptyList()
        val q = searchQuery.lowercase()
        return allSongs.filter {
            it.pinyin.startsWith(q) || it.pinyin.contains(q) ||
                it.title.lowercase().contains(q) || it.artist.lowercase().contains(q)
        }
    }

    fun refreshSearchRight() {
        if (!::searchRight.isInitialized) return
        searchRight.removeAllViews()
        refreshSearchRightInner()
        noClip(searchRight)
    }
    private fun refreshSearchRightInner() {
        if (searchQuery.isEmpty()) {
            searchRight.addView(ui.text("搜索历史", 36f, C.WHITE, true))
            val chipRow = ui.hbox(); chipRow.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8))
            if (store.searchHistory.isEmpty())
                chipRow.addView(ui.text("暂无历史", 26f, C.WHITE40), ui.lp(-2, -2, 0, 20, 0, 0))
            for (h in store.searchHistory.take(5)) {
                val chip = ui.text(h, 28f, C.WHITE); chip.gravity = Gravity.CENTER
                chip.maxLines = 1; chip.ellipsize = android.text.TextUtils.TruncateAt.END
                chip.background = ui.glass(34); chip.setTag(R.id.tag_zone, "search-right")
                ui.focusable(chip, { searchQuery = h; refreshSearch() }, {
                    store.searchHistory.remove(h); store.saveHistory()
                    refreshSearchRight()
                    val lst = mutableListOf<View>(); collectFocusables(searchRight, lst)
                    (lst.firstOrNull { it.isShown } ?: searchInput).let { focus.setFocus(it) }
                    toast("已删除这条搜索历史")
                })
                chipRow.addView(chip, ui.lp(150, 68, 0, 20, 16, 0))
            }
            if (store.searchHistory.isNotEmpty()) {
                val clear = ui.text("清空历史", 26f, C.WHITE60); clear.gravity = Gravity.CENTER
                clear.background = ui.glass(34); clear.setTag(R.id.tag_zone, "search-right")
                ui.focusable(clear, {
                    store.searchHistory.clear(); store.saveHistory(); refreshSearchRight()
                    val lst = mutableListOf<View>(); collectFocusables(searchRight, lst)
                    (lst.firstOrNull { it.isShown } ?: searchInput).let { focus.setFocus(it) }
                    toast("搜索历史已清空")
                })
                chipRow.addView(clear, ui.lp(150, 68, 0, 20, 0, 0))
            }
            searchRight.addView(hScrollRow(chipRow))
            val feedHot = homeFeed?.ranks?.firstOrNull()?.songs?.take(8)
            searchRight.addView(ui.text(
                if (feedHot != null) "热门歌曲 · ${OnlineSearch.platformName[homeFeed!!.platform] ?: ""}"
                else "热门搜索（本地统计）", 34f, C.WHITE, true), ui.lp(-2, -2, 0, 48, 0, 22))
            val hot = feedHot
                ?: allSongs.sortedByDescending { store.statSongCount(it.key()) }.take(8)
            hot.forEachIndexed { i, s ->
                val row = ui.hbox(); row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(ui.px(20), 0, ui.px(20), 0) // 同网页 .hotRow padding 0 20px，名次不被选中框切
                val rankColor = when (i) { // 与网页 .hotRow .no 同色
                    0 -> Color.parseColor(if (C.light) "#DC2626" else "#F87171")
                    1 -> Color.parseColor(if (C.light) "#D97706" else "#FBBF24")
                    2 -> Color.parseColor(if (C.light) "#0891B2" else "#67E8F9")
                    else -> if (C.light) Color.argb(189, 38, 48, 43) else Color.argb(217, 255, 255, 255) }
                row.addView(ui.text("${i + 1}", 30f, rankColor, true), ui.lp(36, -2, 0, 0, 24, 0))
                val t = ui.text("${s.title} - ${s.artist}", 30f, C.WHITE)
                t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
                row.addView(t, ui.lp(660, -2))
                row.setTag(R.id.tag_zone, "search-right")
                row.setTag(R.id.tag_radius, 22)
                ui.focusable(row, { playSong(s, hot) }, { showSongMenu(s, hot) })
                searchRight.addView(row, ui.lp(780, 76, 8, 0, 8, 0)) // 行高/pitch76同网页;左右留8选中框不被裁
            }
            if (hot.isEmpty()) searchRight.addView(ui.text("暂无热门，先去听几首歌", 26f, C.WHITE40))
        } else {
            val results = searchResults()
            fun searchRow(s: Song, queue: List<Song>, sub: String) {
                val row = ui.hbox(); row.gravity = Gravity.CENTER_VERTICAL
                row.background = ui.glass(22, Color.TRANSPARENT, Color.TRANSPARENT) // 同网页搜索行透明底
                row.setPadding(ui.px(20), ui.px(8), ui.px(20), ui.px(8))
                row.addView(coverView(s, 64, 12), ui.lp(64, 64, 0, 0, 20, 0))
                val meta = ui.vbox()
                val t = ui.text(s.title, 30f, C.WHITE, true)
                t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
                meta.addView(t)
                val a = ui.text(sub, 24f, C.WHITE60)
                a.maxLines = 1; a.ellipsize = android.text.TextUtils.TruncateAt.END
                meta.addView(a)
                row.addView(meta, ui.lp(620, -2))
                row.setTag(R.id.tag_zone, "search-right")
                ui.focusable(row, {
                    store.searchHistory.remove(searchQuery)
                    store.searchHistory.add(0, searchQuery); store.saveHistory()
                    playSong(s, queue)
                }, { showSongMenu(s, queue) })
                searchRight.addView(row, ui.lp(764, 92, 8, 6, 8, 6)) // 左右留边：选中边框+阴影不被裁
            }
            // 歌手入口：结果里的歌手可直接进歌手页看专辑
            val artistNames = (results + onlineResults).map {
                it.artist.split("、", "&", ",", "，", "/").first().trim()
            }.filter { it.isNotEmpty() && it != "未知歌手" }.distinct().take(3)
            if (artistNames.isNotEmpty()) {
                searchRight.addView(ui.text("歌手", 36f, C.WHITE, true))
                val chipRow = ui.hbox(); chipRow.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8))
                for (an in artistNames) {
                    val chip = ui.text("$an ›", 28f, C.WHITE, true); chip.gravity = Gravity.CENTER
                    chip.background = ui.glass(34); chip.setTag(R.id.tag_zone, "search-right")
                    chip.maxLines = 1; chip.ellipsize = android.text.TextUtils.TruncateAt.END
                    ui.focusable(chip, {
                        store.searchHistory.remove(searchQuery)
                        store.searchHistory.add(0, searchQuery); store.saveHistory()
                        openArtistPage(an)
                    })
                    chipRow.addView(chip, ui.lp(240, 68, 0, 16, 16, 0))
                }
                searchRight.addView(hScrollRow(chipRow))
            }
            if (results.isNotEmpty()) {
                searchRight.addView(ui.text("本地音乐（${results.size}）", 36f, C.WHITE, true),
                    ui.lp(-2, -2, 0, if (artistNames.isEmpty()) 0 else 28, 0, 0))
                for (s in results.take(5)) searchRow(s, results, s.artist)
            }
            // 在线结果（音源平台）
            val onlineTitle = when {
                !::lx.isInitialized || !lx.ready -> "在线结果"
                onlineState == "searching" -> "在线结果 · 搜索中…"
                else -> "在线结果（${onlineResults.size}）"
            }
            searchRight.addView(ui.text(onlineTitle, 36f, C.WHITE, true),
                ui.lp(-2, -2, 0, if (results.isEmpty()) 0 else 36, 0, 12))
            when {
                !::lx.isInitialized || !lx.ready -> searchRight.addView(
                    ui.text("还没有可用音源：到「我的-导入音源」导入并启用洛雪脚本后可在线搜索播放",
                        28f, C.WHITE60), ui.lp(760, -2, 0, 8, 0, 0))
                onlineState == "searching" -> searchRight.addView(
                    ui.text("正在向 ${lx.sources.keys.joinToString("/") {
                        OnlineSearch.platformName[it] ?: it }} 搜索…", 28f, C.WHITE60),
                    ui.lp(-2, -2, 0, 8, 0, 0))
                onlineState.startsWith("error:") -> searchRight.addView(
                    ui.text(onlineState.removePrefix("error:"), 28f, C.RED),
                    ui.lp(760, -2, 0, 8, 0, 0))
                onlineResults.isEmpty() -> searchRight.addView(
                    ui.text("在线没找到，换个关键词试试（中文歌名/歌手更准）", 28f, C.WHITE60),
                    ui.lp(760, -2, 0, 8, 0, 0))
                else -> for (s in onlineResults.take(20)) {
                    val plat = OnlineSearch.platformName[s.source] ?: s.source
                    searchRow(s, onlineResults,
                        "${s.artist}${if (s.album.isNotEmpty()) " · ${s.album}" else ""} · $plat")
                }
            }
        }
    }

    // ---------- 我的 ----------
    fun wideRow(icon: String, title: String, sub: String, right: String,
                onLong: (() -> Unit)? = null, onOk: () -> Unit): View {
        val row = ui.hbox(); row.gravity = Gravity.CENTER_VERTICAL
        row.background = ui.glass(28, C.GLASS, Color.TRANSPARENT)
        row.setPadding(ui.px(30), ui.px(14), ui.px(30), ui.px(14))
        val ic = IconView(this, icon)
        ic.background = ui.gradient(C.BLUE, C.PURPLE, 16)
        row.addView(ic, ui.lp(64, 64, 0, 0, 24, 0))
        val meta = ui.vbox()
        meta.addView(ui.text(title, 30f, C.WHITE, true))
        if (sub.isNotEmpty()) meta.addView(ui.text(sub, 24f, C.WHITE60))
        row.addView(meta, ui.lp(1050, -2))
        row.addView(ui.text(right, 26f, C.WHITE60))
        row.setTag(R.id.tag_zone, "content")
        ui.focusable(row, onOk, onLong)
        row.layoutParams = ui.lp(1480, 96, 0, 6, 0, 6)
        return row
    }
    fun tile(icon: String, title: String, sub: String, w: Int = 464, marginR: Int = 32, onOk: () -> Unit): View {
        val card = ui.hbox(); card.gravity = Gravity.CENTER_VERTICAL
        card.background = ui.glass(32, C.GLASS, Color.TRANSPARENT); card.elevation = 0f; card.outlineProvider = null
        card.setPadding(ui.px(32), ui.px(14), ui.px(32), ui.px(14)) // 同网页 .tile padding 0 32
        val ic = IconView(this, icon); ic.iconColor = C.WHITE; ic.iconScale = 36f / 68f
        ic.background = ui.solid(C.BTN, 34)
        card.addView(ic, ui.lp(68, 68, 0, 0, 24, 0))
        val meta = ui.vbox()
        val t1 = ui.text(title, 30f, C.WHITE, true)
        t1.maxLines = 1; t1.ellipsize = android.text.TextUtils.TruncateAt.END
        meta.addView(t1)
        val t2 = ui.text(sub, 24f, C.WHITE60)
        t2.maxLines = 1; t2.ellipsize = android.text.TextUtils.TruncateAt.END
        meta.addView(t2)
        card.addView(meta, ui.lp(w - 170, -2))
        card.addView(ui.text("›", 36f, C.WHITE40))
        card.setTag(R.id.tag_zone, "content")
        ui.focusable(card, onOk)
        card.layoutParams = ui.lp(w, 118, 0, 6, marginR, 6)
        return card
    }

    fun buildMine(): View {
        val box = ui.vbox(); box.setPadding(ui.px(64), ui.px(48), ui.px(64), ui.px(180))
        box.addView(pageTitle("我的"))
        box.addView(sectionTitle("音源管理"))
        if (store.sources.isEmpty())
            box.addView(ui.text("还没有导入音源，导入洛雪协议 .js 脚本后可在线搜索播放", 28f, C.WHITE60),
                ui.lp(-2, -2, 0, 0, 0, 16))
        for (src in store.sources) {
            val row = wideRow("note", src.name,
                (if (src.enabled) "洛雪协议 · $lxStatus" else "已导入 · 洛雪协议") + " · 长按/菜单键管理",
                if (src.enabled) "● 已启用" else "○ 未启用",
                onLong = { showSourceMenu(src) }) {
                if (!src.enabled) enableSource(src)
            }
            row.setTag(R.id.tag_key, "src:" + src.name)
            box.addView(row)
        }
        val importRow = wideRow("plus", "导入音源", "扫码上传 / 链接导入 / 本地选 .js 文件", "›") { showImportSource() }
        importRow.setTag(R.id.tag_key, "import-source")
        box.addView(importRow)

        box.addView(sectionTitle("本地与下载"))
        val row1 = ui.hbox(); row1.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8))
        row1.addView(tile("folder", "本地音乐",
            "${visibleLocalSongs.size} 首" + if (hiddenLocalCount > 0) " · 已隐藏 $hiddenLocalCount 首" else "", 472, 16) {
            openList("本地音乐", visibleLocalSongs, "local")
        })
        row1.addView(tile("download", "已下载", "${store.downloads.size} 首", 472, 16) {
            openList("已下载", store.downloads.toList(), "downloads")
        })
        row1.addView(tile("playlist", "导入歌单", "扫码/粘贴分享链接", 472, 16) { showImportPlaylist() })
        box.addView(hScrollRow(row1))

        box.addView(sectionTitle("设置"))
        val row2 = ui.hbox(); row2.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8))
        val setTile = tile("gear", "设置", "主题 · 检查更新 · 导航自动隐藏 · 关于", 1464, 16) { showSettingsDialog() }
        setTile.setTag(R.id.tag_key, "settings"); row2.addView(setTile)
        box.addView(hScrollRow(row2))

        box.addView(sectionTitle("听歌统计"))
        val hours = store.statSeconds / 3600; val mins = (store.statSeconds % 3600) / 60
        val stat = ui.hbox()
        stat.background = ui.glass(32, C.GLASS, Color.TRANSPARENT); stat.elevation = 0f; stat.outlineProvider = null
        stat.setPadding(ui.px(36), ui.px(28), ui.px(36), ui.px(28))
        fun statItem(label: String, value: String): View {
            val v = ui.vbox()
            v.addView(ui.text(value, 44f, C.WHITE, true))
            v.addView(ui.text(label, 26f, C.WHITE60), ui.lp(-2, -2, 0, 8, 0, 0))
            v.layoutParams = ui.lp(340, -2)
            return v
        }
        stat.addView(statItem("累计听歌", "${hours}小时${mins}分"))
        stat.addView(statItem("播放次数", "${store.statPlays} 次"))
        stat.addView(statItem("最爱歌手", store.topArtist()))
        stat.addView(statItem("喜欢歌曲", "${store.likes.size} 首"))
        stat.setTag(R.id.tag_zone, "content")
        ui.focusable(stat, { toast("统计为本地真实累计") })
        stat.layoutParams = ui.lp(1464, 170, 12, 6, 0, 6)
        box.addView(stat)
        return box
    }

    fun enableSource(src: SourceScript) {
        store.sources.forEach { it.enabled = false }
        src.enabled = true; store.saveSources(); showPage(4)
        focusMineRow("src:" + src.name)
        loadEnabledSource(); toast("已启用 ${src.name}，正在加载音源…")
    }
    fun focusMineRow(key: String) {
        val lst = mutableListOf<View>(); collectFocusables(pageBox, lst)
        (lst.firstOrNull { it.getTag(R.id.tag_key) == key }
            ?: lst.firstOrNull { it.getTag(R.id.tag_key) == "import-source" }
            ?: lst.firstOrNull())?.let { focus.setFocus(it) }
    }
    /** 长按/菜单键音源行：启用/停用、删除 */
    fun showSourceMenu(src: SourceScript) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (src.enabled) items.add("停用音源" to {
            src.enabled = false; store.saveSources()
            closeDialog(); showPage(4); focusMineRow("src:" + src.name)
            loadEnabledSource() // 无启用脚本 -> 卸载引擎
            toast("已停用 ${src.name}，在线搜索播放已关闭")
        }) else items.add("启用音源" to { closeDialog(); enableSource(src) })
        items.add("删除音源" to {
            showDialog("删除音源", listOf(
                "确认删除「${src.name}」" to { deleteSource(src) },
                "取消" to { closeDialog() }
            ), if (src.enabled) "这是当前启用的音源，删除后在线搜索播放将关闭，脚本文件一并删除"
               else "脚本文件和导入记录一并删除")
        })
        showDialog(src.name, items,
            (if (src.enabled) "已启用 · $lxStatus" else "未启用") + " · 长按/菜单键打开")
    }
    fun deleteSource(src: SourceScript) {
        val wasEnabled = src.enabled
        val idx = store.sources.indexOf(src)
        store.sources.remove(src); store.saveSources()
        // 只删私有 sources 目录内的脚本文件，防 path 异常误删
        try {
            if (src.path.isNotEmpty()) {
                val f = File(src.path)
                val dir = File(filesDir, "sources").canonicalFile
                if (f.canonicalFile.parentFile == dir) f.delete()
            }
        } catch (e: Exception) { }
        closeDialog(); showPage(4)
        val next = store.sources.getOrNull(idx.coerceAtLeast(0))
            ?: store.sources.lastOrNull()
        focusMineRow(if (next != null) "src:" + next.name else "import-source")
        if (wasEnabled) {
            loadEnabledSource() // 无启用脚本 -> lx.unload()，lxStatus 更新
            toast("已删除并卸载「${src.name}」，在线搜索播放已关闭")
        } else toast("已删除「${src.name}」")
    }

    /** 大图降采样解码，避免自定义背景原图在主线程全尺寸解码卡住启动/进播放页 */
    fun decodeSampled(path: String, reqW: Int, reqH: Int): android.graphics.Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH)
                sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Throwable) { null }
    }
    fun themeName() = when {
        store.themeImage.isNotEmpty() -> "自定义背景"
        store.themePreset == 1 -> "纯深色"; store.themePreset == 2 -> "紫夜"
        store.themePreset == 3 -> "青绿"; store.themePreset == 4 -> "晨光白"
        store.themePreset == 5 -> "卡其色"; store.themePreset == 6 -> "薄荷绿"
        store.themePreset == 7 -> "奶油黄"; store.themePreset == 8 -> "浅灰"
        else -> "青蓝紫"
    }
    fun applyTheme() {
        C.applyPalette(if (store.themeImage.isEmpty()) store.themePreset else 0)
        root.setBackgroundColor(C.BG)
        if (::navBox.isInitialized) navBox.background = ui.glass(70, C.NAV_BG, C.GLASS_LINE)
        if (::miniBar.isInitialized) {
            miniBar.background = ui.glass(55, C.PANEL, C.GLASS_LINE)
            miniTitle.setTextColor(C.WHITE); miniArtist.setTextColor(C.WHITE60)
            miniTime.setTextColor(C.WHITE60); if (::miniDur.isInitialized) miniDur.setTextColor(C.WHITE60)
            miniPlayBtn.background = ui.solid(C.PILL, 42)
            miniPlayBtn.iconColor = C.PILL_TEXT
            miniProgressFill.background = ui.solid(C.WHITE, 3)
            // 迷你条其余圆钮图标色/玻璃底随主题
            fun recolor(v: View) {
                if (v is IconView && v !== miniPlayBtn) {
                    if (v !== miniLikeBtn || !store.likes.contains(player.current?.key() ?: ""))
                        v.iconColor = C.WHITE
                    v.background = ui.solid(C.BTN, 36)
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) recolor(v.getChildAt(i))
            }
            recolor(miniBar)
            paintNav(); refreshMini()
        }
        bg.preset = store.themePreset
        if (store.themeImage.isNotEmpty() && File(store.themeImage).exists()) {
            val bmp = decodeSampled(store.themeImage, 1920, 1080)
            if (bmp != null) {
                bgImage.setImageBitmap(bmp); bgImage.visibility = View.VISIBLE
                shade.visibility = View.VISIBLE
                val alpha = when (store.shadeLevel) { 0 -> 133; 2 -> 199; else -> 168 }
                shade.setBackgroundColor(Color.argb(alpha, 0, 0, 0))
                bg.visibility = View.GONE
                return
            }
        }
        bgImage.visibility = View.GONE; shade.visibility = View.GONE; bg.visibility = View.VISIBLE
        bg.invalidate()
    }

    // ---------- 播放页 ----------
    var playerProgress: View? = null
    private lateinit var pCover: FrameLayout
    private var pCoverSize = 600
    private lateinit var pTitle: TextView
    private lateinit var pArtist: TextView
    private lateinit var pLyricPrev: TextView
    private lateinit var pLyricCur: TextView
    private lateinit var pLyricTrans: TextView
    private lateinit var pLyricNext: TextView
    private lateinit var pTime: TextView
    private var pDur: TextView? = null
    private var pKnob: View? = null
    private var pTrackW = 1396
    private lateinit var pPlayBtn: IconView
    private lateinit var pLikeBtn: IconView
    private lateinit var pModeBtn: IconView
    private lateinit var pProgressFill: View
    private var pLyricSlotH = 88
    private var lyricViewLine = mutableListOf(-999, -999, -999, -999, -999)
    private var lyricAnimKey = ""
    private var pLyricPrev2: TextView? = null
    private var pLyricNext2: TextView? = null
    private var playerControls: View? = null
    private var playerGear: View? = null
    private var playerExpand: View? = null
    private var playerProgBox: View? = null
    private var spinAnim: android.animation.ObjectAnimator? = null
    private var pVinyl: FrameLayout? = null
    private var pTonearm: TonearmView? = null
    private var pArmTarget = -1f
    private var pInfoBox: View? = null
    private var pHeadBox: View? = null
    private var pImmBackdrop: View? = null
    private var immHidden = false
    /** 沉浸控制显示态内容上移避让控制区；隐藏后回落。显示:唱片上移缩小/标题上移/歌词上移，底部不再重叠 */
    private fun shiftImmContent(shown: Boolean, animate: Boolean) {
        if (!store.immersive) return
        val coverTy = if (shown) -ui.px(86).toFloat() else 0f
        val coverScale = if (shown) 0.87f else 1f
        val headTy = if (shown) -ui.px(150).toFloat() else 0f
        val infoTy = if (shown) -ui.px(104).toFloat() else 0f
        val views = listOf(
            Triple<View?, Float, Float>(if (::pCover.isInitialized) pCover else null, coverTy, coverScale),
            Triple<View?, Float, Float>(pHeadBox, headTy, 1f),
            Triple<View?, Float, Float>(pInfoBox, infoTy, 1f))
        for ((v, ty, sc) in views) {
            if (v == null) continue
            v.animate().cancel()
            if (animate) v.animate().translationY(ty).scaleX(sc).scaleY(sc).setDuration(420)
                .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
            else { v.translationY = ty; v.scaleX = sc; v.scaleY = sc }
        }
    }
    private val hideRunnable: Runnable = object : Runnable {
        override fun run() {
        if (inPlayer && store.immersive) {
            if (dialogOpen) { // 弹窗开着先不藏，关弹窗后 wakeControls 重新计时
                handler.postDelayed(this, 1000)
            } else {
                immHidden = true
                shiftImmContent(false, true)
                for (v in listOf(playerControls, playerProgBox, playerGear, playerExpand, pImmBackdrop)) {
                    v?.animate()?.cancel()
                    v?.animate()?.alpha(0f)?.translationY(ui.px(26).toFloat())
                        ?.setDuration(380)?.withEndAction {
                            if (immHidden) v.visibility = View.GONE
                        }?.start()
                }
                // 隐藏后内容平滑回落居中
            }
        }
        }
    }
    /** 进入沉浸直接落最终状态：唱片居中放大+控制条隐藏，不先显示控制条等 4 秒。
     *  之后的按键走 wakeControls 唤出，4 秒无操作再由 hideRunnable 隐藏 */
    fun hideControlsNow() {
        handler.removeCallbacks(hideRunnable)
        immHidden = true
        shiftImmContent(false, false)
        for (v in listOf(playerControls, playerProgBox, playerGear, playerExpand, pImmBackdrop)) {
            if (v == null) continue
            v.animate().cancel(); v.alpha = 0f
            v.translationY = if (v === pImmBackdrop) 0f else ui.px(26).toFloat(); v.visibility = View.GONE
        }
    }
    fun wakeControls() {
        immHidden = false
        shiftImmContent(true, true)
        for (v in listOf(playerControls, playerProgBox, playerGear, playerExpand, pImmBackdrop)) {
            if (v == null) continue
            v.animate().cancel(); v.visibility = View.VISIBLE
            v.animate().alpha(1f).translationY(0f).setDuration(320).start()
        }
        // 唤出时内容上移避让+底衬淡入，进度/按钮不压标题歌词
        handler.removeCallbacks(hideRunnable)
        if (inPlayer && store.immersive) handler.postDelayed(hideRunnable, 4000)
    }
    fun toggleImmersive() {
        store.immersive = !store.immersive
        buildPlayerPage()
        focus.setFocus(pPlayBtn)
        if (store.immersive) hideControlsNow() // 状态直达最终
        else handler.removeCallbacks(hideRunnable) // 退出沉浸直达普通播放页，不唤出中间态
        // 双向柔和过渡：整页淡化+轻缩放，不生硬跳切
        playerPage.animate().cancel()
        playerPage.alpha = 0.12f; playerPage.scaleX = 0.992f; playerPage.scaleY = 0.992f
        playerPage.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(520)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
    }

    fun openPlayer() {
        if (player.current == null) { toast("先选一首歌播放"); return }
        returnFocus = focus.focused
        inPlayer = true
        navBox.visibility = View.GONE; miniBar.visibility = View.GONE; contentScroll.visibility = View.GONE
        buildPlayerPage()
        playerPage.visibility = View.VISIBLE
        focus.setFocus(pPlayBtn)
        if (store.immersive) hideControlsNow() else wakeControls()
        playerPage.alpha = 0f; playerPage.scaleX = 0.992f; playerPage.scaleY = 0.992f
        playerPage.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(500)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
    }
    fun closePlayer() {
        spinAnim?.cancel(); spinAnim = null
        handler.removeCallbacks(hideRunnable)
        inPlayer = false
        playerPage.visibility = View.GONE
        navBox.visibility = View.VISIBLE; miniBar.visibility = View.VISIBLE; contentScroll.visibility = View.VISIBLE; applyNavAuto()
        miniBar.alpha = 0f; miniBar.translationY = ui.px(24).toFloat()
        miniBar.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        val rf = returnFocus
        // 从迷你条封面区进播放页，返回时焦点回到封面区；其余情况回原焦点
        if (rf != null && rf.isAttachedToWindow && rf.isShown) focus.setFocus(rf)
        else focus.setFocus(miniInfo)
        refreshMini()
    }


    /** 歌手胶囊文案(两端统一): 沉浸只歌手名,播放页歌手+专辑(专辑为空省略),统一 › */
    fun artistCapsule(song: Song?, immersive: Boolean): String {
        val a = song?.artist ?: ""
        val al = song?.album ?: ""
        return if (!immersive && al.isNotEmpty()) "$a | 专辑：$al ›" else "$a ›"
    }

    /** 播放页/沉浸页歌手名可聚焦：控制行上键到歌手名，确认进歌手专辑页；迷你条不加防误触 */
    fun makeArtistFocusable(tv: TextView, immersive: Boolean = false) {
        tv.setPadding(ui.px(18), ui.px(10), ui.px(18), ui.px(10))
        // 胶囊去白底/白边: 深色半透明底(沉浸黑.30/明亮主题墨.08/深色主题黑.25),无描边
        tv.background = ui.glass(18, when {
            immersive -> Color.argb(77, 0, 0, 0)
            C.light -> Color.argb(20, 38, 48, 43)
            else -> Color.argb(64, 0, 0, 0)
        }, Color.TRANSPARENT)
        tv.setTag(R.id.tag_zone, "player")
        tv.setTag(R.id.tag_radius, 18)
        ui.focusable(tv, {
            val artist = player.current?.artist ?: ""
            if (artist.isBlank()) toast("这首歌没有歌手信息")
            else { closePlayer(); openArtistPage(artist) }
        })
    }

    private fun buildPlayerPage() {
        miniBar.visibility = View.GONE // 播放页（含沉浸）不显示底部迷你条，返回时恢复
        spinAnim?.cancel(); spinAnim = null
        pLyricPrev2 = null; pLyricNext2 = null
        if (store.immersive) { buildImmersivePage(); return }
        playerPage.removeAllViews()
        val pbg = BgView(this); pbg.preset = store.themePreset
        playerPage.addView(pbg, FrameLayout.LayoutParams(-1, -1))
        if (store.themeImage.isNotEmpty() && File(store.themeImage).exists()) {
            val iv = ImageView(this); iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.setImageBitmap(decodeSampled(store.themeImage, 1920, 1080))
            playerPage.addView(iv, FrameLayout.LayoutParams(-1, -1))
            val sh = View(this)
            val alpha = when (store.shadeLevel) { 0 -> 133; 2 -> 199; else -> 168 }
            sh.setBackgroundColor(Color.argb(alpha, 0, 0, 0))
            playerPage.addView(sh, FrameLayout.LayoutParams(-1, -1))
        }
        val cur = player.current
        pVinyl = null; pTonearm = null; pArmTarget = -1f; immHidden = false; pImmBackdrop = null; pInfoBox = null
        pCoverSize = 600
        pCover = FrameLayout(this)
        pCover.addView(coverView(cur, 600, 36), FrameLayout.LayoutParams(-1, -1))
        pCover.elevation = ui.px(24).toFloat()
        playerPage.addView(pCover, ui.flp(600, 600, Gravity.TOP or Gravity.LEFT, 140, 110))

        pHeadBox = null
        val right = ui.vbox()
        pTitle = ui.text(cur?.title ?: "", 64f, C.WHITE, true)
        pTitle.maxLines = 1; pTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        right.addView(pTitle)
        pArtist = ui.text(artistCapsule(cur, false), 32f, C.WHITE60)
        pArtist.maxLines = 1; pArtist.ellipsize = android.text.TextUtils.TruncateAt.END
        makeArtistFocusable(pArtist)
        right.addView(pArtist, ui.lp(-2, -2, 0, 20, 0, 0))
        val ls = when (store.lyricSize) { "大" -> 48f; "小" -> 34f; else -> 40f }
        fun lyricLineN(size: Float, color: Int, bold: Boolean = false): TextView {
            val tv = ui.text(" ", size, color, bold)
            tv.maxLines = 1
            tv.gravity = Gravity.CENTER_VERTICAL
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            return tv
        }
        // 当前行上下各2行共5行（与沉浸页一致）；空行占位见 updatePlayerProgress
        pLyricPrev2 = lyricLineN(ls * 0.72f, C.WHITE40)
        pLyricPrev = lyricLineN(ls * 0.8f, C.WHITE40)
        pLyricCur = lyricLineN(ls, C.WHITE, true)
        pLyricTrans = lyricLineN(26f, C.WHITE60)
        pLyricNext = lyricLineN(ls * 0.8f, C.WHITE40)
        pLyricNext2 = lyricLineN(ls * 0.72f, C.WHITE40)
        // 五行等高槽位(88)绝对定位，换行整列平滑上移滚动；翻译收进当前行
        pLyricSlotH = 88; lyricViewLine = mutableListOf(-999, -999, -999, -999, -999); lyricAnimKey = ""
        val lyrBoxN = FrameLayout(this); lyrBoxN.clipChildren = false
        listOf(pLyricPrev2, pLyricPrev, pLyricCur, pLyricNext, pLyricNext2).forEachIndexed { k, tv ->
            if (tv != null) lyrBoxN.addView(tv, ui.flp(860, 88, Gravity.TOP or Gravity.LEFT, 0, k * 88))
        }
        right.addView(lyrBoxN, ui.lp(860, 440, 0, 28, 0, 0))
        pInfoBox = right
        playerPage.addView(right, ui.flp(880, 720, Gravity.TOP or Gravity.LEFT, 920, 120))

        // 控制区半透明渐变底衬（显示态垫在进度/按钮下，隐藏态随之淡出）
        val backdrop = View(this)
        backdrop.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.argb(26, 5, 7, 15), Color.argb(51, 5, 7, 15)))
        pImmBackdrop = backdrop
        playerPage.addView(backdrop, ui.flp(-1, 320, Gravity.BOTTOM or Gravity.LEFT, 0, 0))

        val gear = roundBtn("gear", 76, 0f, "player") { showPlayerSettings() }
        playerGear = gear
        playerPage.addView(gear, ui.flp(76, 76, Gravity.TOP or Gravity.RIGHT, 0, 56, 64, 0))

        val progBox = ui.hbox(); progBox.gravity = Gravity.CENTER_VERTICAL
        pTime = ui.text("00:00", 26f, C.WHITE60); pTime.gravity = Gravity.CENTER
        progBox.addView(pTime, ui.lp(80, -2, 0, 0, 22, 0))
        pTrackW = 1396
        val track = FrameLayout(this); track.clipChildren = false; track.clipToPadding = false
        track.background = ui.solid(C.GLASS_LINE, 4)
        pProgressFill = View(this); pProgressFill.background = ui.solid(C.WHITE, 4)
        track.addView(pProgressFill, FrameLayout.LayoutParams(0, -1))
        pKnob = View(this); pKnob!!.background = ui.solid(C.WHITE, 10)
        track.addView(pKnob, ui.flp(20, 20, Gravity.CENTER_VERTICAL or Gravity.LEFT, -10, 0))
        progBox.addView(track, ui.lp(1396, 8, 0, 0, 22, 0))
        pDur = ui.text("00:00", 26f, C.WHITE60); pDur!!.gravity = Gravity.CENTER
        progBox.addView(pDur, ui.lp(80, -2))
        progBox.setTag(R.id.tag_zone, "player")
        progBox.setTag(R.id.tag_radius, 32)
        progBox.background = null // 与网页一致:无胶囊底/无白边,只有时间+轨道+时间
        progBox.elevation = 0f; progBox.outlineProvider = null; progBox.stateListAnimator = null
        progBox.setPadding(ui.px(20), 0, ui.px(20), 0)
        // 播放页/沉浸页进度可控：遥控左右键快退/快进，鼠标点击/拖动跳转
        ui.focusable(progBox, { toast("左右键快退/快进10秒，长按加速") })
        progBox.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val loc = IntArray(2); track.getLocationOnScreen(loc)
                    if (track.width > 0 && player.durationMs > 0) {
                        val ratio = ((ev.rawX - loc[0]) / track.width).coerceIn(0f, 1f)
                        player.seekTo((ratio * player.durationMs).toInt())
                        updateProgress()
                    }
                    focus.setFocus(progBox)
                    true
                }
                else -> true
            }
        }
        playerProgress = progBox; playerProgBox = progBox
        playerPage.addView(progBox, ui.flp(1640, 64, Gravity.BOTTOM or Gravity.LEFT, 140, 0, 0, 212))

        // 控制行居中对称：左 音质/模式/上一首 | 播放（屏幕正中心）| 右 下一首/喜欢/队列；沉浸按钮移右上齿轮旁
        playerExpand = null
        val controls = ui.hbox(); controls.gravity = Gravity.CENTER
        pModeBtn = roundBtn(modeIcon(), 72, 0f, "player") { cycleMode() }
        controls.addView(pModeBtn, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("list", 72, 0f, "player") { showQueue() }, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("prev", 72, 0f, "player") { if (player.prev()) onTrackStarted() }, ui.lp(72, 72, 0, 0, 56, 0))
        pPlayBtn = roundBtn(if (player.isPlaying) "pause" else "play", 110, 0f, "player") { player.toggle() }
        pPlayBtn.background = ui.solid(C.PILL, 55); pPlayBtn.iconColor = C.PILL_TEXT
        pPlayBtn.elevation = ui.px(16).toFloat()
        controls.addView(pPlayBtn, ui.lp(110, 110, 0, 0, 56, 0))
        controls.addView(roundBtn("next", 72, 0f, "player") { if (player.next(store.playMode, true)) onTrackStarted() }, ui.lp(72, 72, 0, 0, 56, 0))
        pLikeBtn = roundBtn("heart", 72, 0f, "player") { toggleLikeCurrent(); refreshPlayer() }
        controls.addView(pLikeBtn, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("expand", 72, 0f, "player") { toggleImmersive() }, ui.lp(72, 72))
        playerControls = controls
        playerPage.addView(controls, ui.flp(1300, 140, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 0, 0, 40))
        noClip(playerPage)
        refreshPlayer()
    }

    /** 沉浸唱片定稿三层：外圈封面模糊柔边 / 中圈黑色黑胶环 / 中心清晰封面(直径55%)，整体转动 */
    private fun buildVinylContent(vinyl: FrameLayout, cur: Song?) {
        vinyl.removeAllViews()
        val (c1, c2) = coverColors[Math.abs((cur?.key() ?: "").hashCode()) % coverColors.size]
        val disc = VinylDiscView(this, ui.s, c1, c2)
        vinyl.addView(disc, FrameLayout.LayoutParams(-1, -1))
        if (cur != null && cur.img.isNotEmpty())
            Img.loadBitmap(cur.img) { bmp -> if (bmp != null) disc.setCover(bmp) }
        val label = coverView(cur, 330, 165)
        vinyl.addView(label, ui.flp(330, 330, Gravity.CENTER))
        val labelRing = View(this)
        labelRing.background = ui.glass(169, Color.TRANSPARENT, Color.argb(220, 0, 0, 0), 3)
        vinyl.addView(labelRing, ui.flp(338, 338, Gravity.CENTER))
    }

    private fun buildImmersivePage() {
        playerPage.removeAllViews()
        val cur = player.current
        val (c1, c2) = coverColors[Math.abs((cur?.key() ?: "").hashCode()) % coverColors.size]
        val pbg = BgView(this); pbg.preset = store.themePreset; pbg.coverC1 = c1; pbg.coverC2 = c2; pbg.dim = 0.20f
        playerPage.addView(pbg, FrameLayout.LayoutParams(-1, -1))

        // 左：黑胶唱片（沟槽盘面+封面唱片标+右上唱臂，整体转动/落针抬起）；右：标题/歌手 + 5 行歌词
        immHidden = false
        pCoverSize = 600
        pCover = FrameLayout(this)
        pCover.clipChildren = false; pCover.clipToPadding = false // 唱臂枢轴在盘外右上
        val vinyl = FrameLayout(this)
        buildVinylContent(vinyl, cur)
        pVinyl = vinyl
        pCover.addView(vinyl, FrameLayout.LayoutParams(-1, -1))
        // 光泽（不随唱片转，暖白斜光）
        val gloss = View(this)
        gloss.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.TRANSPARENT, Color.argb(34, 255, 240, 214),
                Color.TRANSPARENT, Color.TRANSPARENT,
                Color.argb(22, 255, 240, 214), Color.TRANSPARENT))
        gloss.clipToOutline = true
        gloss.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, ui.px(300).toFloat())
            }
        }
        pCover.addView(gloss, FrameLayout.LayoutParams(-1, -1))
        // 中心圆孔（古铜轴心）
        val hole = View(this)
        hole.background = ui.glass(13, Color.rgb(17, 17, 17), Color.argb(160, 0, 0, 0), 2)
        pCover.addView(hole, ui.flp(26, 26, Gravity.CENTER))
        // 唱臂：播放落针（0°）、暂停抬起（14°），绕枢轴动画
        val arm = TonearmView(this, ui.s)
        arm.pivotX = ui.px(584).toFloat(); arm.pivotY = ui.px(16).toFloat()
        pArmTarget = if (player.isPlaying) 0f else 14f
        arm.rotation = pArmTarget
        pTonearm = arm
        pCover.addView(arm, FrameLayout.LayoutParams(-1, -1))
        pCover.elevation = 0f // 去投影白边残留
        playerPage.addView(pCover, ui.flp(600, 600, Gravity.TOP or Gravity.LEFT, 120, 162)) // 左侧整体垂直居中，上下留白均衡
        spinAnim = android.animation.ObjectAnimator.ofFloat(vinyl, "rotation", 0f, 360f).apply {
            duration = 18000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
            if (!player.isPlaying) pause()
        }
        // 歌名+歌手在唱片正下方居中；右侧只剩歌词五行整体垂直居中
        val head = ui.vbox(); head.gravity = Gravity.CENTER_HORIZONTAL
        pTitle = ui.text(cur?.title ?: "", 60f, Color.WHITE, true)
        pTitle.maxLines = 1; pTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        pTitle.gravity = Gravity.CENTER
        head.addView(pTitle, ui.lp(700, -2))
        pArtist = ui.text(artistCapsule(cur, true), 32f, Color.argb(217, 255, 255, 255))
        pArtist.maxLines = 1; pArtist.ellipsize = android.text.TextUtils.TruncateAt.END
        pArtist.gravity = Gravity.CENTER
        makeArtistFocusable(pArtist, immersive = true)
        head.addView(pArtist, ui.lp(-2, -2, 0, 14, 0, 0))
        pHeadBox = head
        playerPage.addView(head, ui.flp(700, 150, Gravity.TOP or Gravity.LEFT, 70, 780))
        val right = ui.vbox()
        val ls = when (store.lyricSize) { "大" -> 78f; "小" -> 58f; else -> 68f }
        fun lyricLine(size: Float, color: Int, bold: Boolean = false): TextView {
            val tv = ui.text("", size, color, bold)
            tv.maxLines = 1
            tv.gravity = Gravity.CENTER // 沉浸歌词区居中对齐,短句右留白不再过大
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            return tv
        }
        pLyricPrev2 = lyricLine(ls * 0.72f, Color.argb(158, 255, 255, 255))
        pLyricPrev = lyricLine(ls * 0.82f, Color.argb(168, 255, 255, 255))
        pLyricCur = lyricLine(ls, Color.WHITE, true)
        pLyricTrans = lyricLine(26f, Color.argb(170, 255, 255, 255))
        pLyricNext = lyricLine(ls * 0.82f, Color.argb(168, 255, 255, 255))
        pLyricNext2 = lyricLine(ls * 0.72f, Color.argb(158, 255, 255, 255))
        pLyricSlotH = 144; lyricViewLine = mutableListOf(-999, -999, -999, -999, -999); lyricAnimKey = ""
        val lyrBox = FrameLayout(this); lyrBox.clipChildren = false
        listOf(pLyricPrev2, pLyricPrev, pLyricCur, pLyricNext, pLyricNext2).forEachIndexed { k, tv ->
            if (tv != null) lyrBox.addView(tv, ui.flp(1120, 144, Gravity.TOP or Gravity.LEFT, 0, k * 144))
        }
        right.addView(lyrBox, ui.lp(1120, 720))
        pInfoBox = right
        // 五行槽高144*5=720，top180垂直居中占满右侧；显示/隐藏控制同位置不跳变
        playerPage.addView(right, ui.flp(1120, 720, Gravity.TOP or Gravity.LEFT, 760, 180))
        // 控制区轻透明渐变底衬（与网页一致：0→.10→.20，不压暗画面）
        val immBackdrop = View(this)
        immBackdrop.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.argb(26, 5, 7, 15), Color.argb(51, 5, 7, 15)))
        pImmBackdrop = immBackdrop
        playerPage.addView(immBackdrop, ui.flp(-1, 320, Gravity.BOTTOM or Gravity.LEFT, 0, 0))


        val gear = roundBtn("gear", 76, 0f, "player") { showPlayerSettings() }
        playerGear = gear
        playerPage.addView(gear, ui.flp(76, 76, Gravity.TOP or Gravity.RIGHT, 0, 56, 64, 0))

        val progBox = ui.hbox(); progBox.gravity = Gravity.CENTER_VERTICAL
        pTime = ui.text("00:00", 26f, Color.argb(215, 255, 255, 255)); pTime.gravity = Gravity.CENTER
        progBox.addView(pTime, ui.lp(80, -2, 0, 0, 22, 0))
        pTrackW = 1496
        val track = FrameLayout(this); track.clipChildren = false; track.clipToPadding = false
        track.background = ui.solid(Color.argb(90, 255, 255, 255), 4)
        pProgressFill = View(this); pProgressFill.background = ui.solid(Color.WHITE, 4)
        track.addView(pProgressFill, FrameLayout.LayoutParams(0, -1))
        pKnob = View(this); pKnob!!.background = ui.solid(Color.WHITE, 10)
        track.addView(pKnob, ui.flp(20, 20, Gravity.CENTER_VERTICAL or Gravity.LEFT, -10, 0))
        progBox.addView(track, ui.lp(1496, 8, 0, 0, 22, 0))
        pDur = ui.text("00:00", 26f, Color.argb(215, 255, 255, 255)); pDur!!.gravity = Gravity.CENTER
        progBox.addView(pDur, ui.lp(80, -2))
        progBox.setTag(R.id.tag_zone, "player")
        progBox.setTag(R.id.tag_radius, 32)
        progBox.background = null // 与网页一致:无胶囊底/无白边,只有时间+轨道+时间
        progBox.elevation = 0f; progBox.outlineProvider = null; progBox.stateListAnimator = null
        progBox.setPadding(ui.px(20), 0, ui.px(20), 0)
        // 播放页/沉浸页进度可控：遥控左右键快退/快进，鼠标点击/拖动跳转
        ui.focusable(progBox, { toast("左右键快退/快进10秒，长按加速") })
        progBox.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val loc = IntArray(2); track.getLocationOnScreen(loc)
                    if (track.width > 0 && player.durationMs > 0) {
                        val ratio = ((ev.rawX - loc[0]) / track.width).coerceIn(0f, 1f)
                        player.seekTo((ratio * player.durationMs).toInt())
                        updateProgress()
                    }
                    focus.setFocus(progBox)
                    true
                }
                else -> true
            }
        }
        playerProgress = progBox; playerProgBox = progBox
        playerPage.addView(progBox, ui.flp(1740, 64, Gravity.BOTTOM or Gravity.LEFT, 90, 0, 0, 184))

        // 控制行居中对称：左 音质/模式/上一首 | 播放（屏幕正中心）| 右 下一首/喜欢/队列；沉浸按钮移右上齿轮旁
        playerExpand = null
        val controls = ui.hbox(); controls.gravity = Gravity.CENTER
        pModeBtn = roundBtn(modeIcon(), 72, 0f, "player") { cycleMode() }
        controls.addView(pModeBtn, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("list", 72, 0f, "player") { showQueue() }, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("prev", 72, 0f, "player") { if (player.prev()) onTrackStarted() }, ui.lp(72, 72, 0, 0, 56, 0))
        pPlayBtn = roundBtn(if (player.isPlaying) "pause" else "play", 110, 0f, "player") { player.toggle() }
        pPlayBtn.background = ui.solid(C.PILL, 55); pPlayBtn.iconColor = C.PILL_TEXT
        pPlayBtn.elevation = ui.px(16).toFloat()
        controls.addView(pPlayBtn, ui.lp(110, 110, 0, 0, 56, 0))
        controls.addView(roundBtn("next", 72, 0f, "player") { if (player.next(store.playMode, true)) onTrackStarted() }, ui.lp(72, 72, 0, 0, 56, 0))
        pLikeBtn = roundBtn("heart", 72, 0f, "player") { toggleLikeCurrent(); refreshPlayer() }
        controls.addView(pLikeBtn, ui.lp(72, 72, 0, 0, 56, 0))
        controls.addView(roundBtn("compress", 72, 0f, "player") { toggleImmersive() }, ui.lp(72, 72))
        playerControls = controls
        playerPage.addView(controls, ui.flp(1300, 140, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 0, 0, 40))

        noClip(playerPage)
        refreshPlayer()
        hideControlsNow() // 沉浸页一建好就是最终状态，不先露控制条
    }

    // 在线歌词缓存：key -> (时间ms, 原文, 译文)
    private val lyricCache = HashMap<String, List<Triple<Long, String, String>>>()
    private val lyricLoading = HashSet<String>()

    fun timedLyrics(song: Song?): List<Triple<Long, String, String>> {
        if (song == null || !song.isOnline) return emptyList()
        lyricCache[song.key()]?.let { return it }
        if (lyricLoading.add(song.key())) {
            Thread {
                val lines = OnlineSearch.lyrics(song)
                runOnUiThread {
                    lyricCache[song.key()] = lines
                    lyricLoading.remove(song.key())
                    lastLyricIdx = -1
                    if (inPlayer) refreshPlayer()
                }
            }.start()
        }
        return emptyList()
    }

    fun lyricsOf(song: Song?): List<Pair<String, String>> {
        if (song == null) return emptyList()
        if (song.isOnline) {
            val timed = timedLyrics(song)
            return when {
                timed.isNotEmpty() -> timed.map { it.second to it.third }
                lyricLoading.contains(song.key()) -> listOf("歌词加载中…" to "")
                else -> listOf("暂无歌词" to "")
            }
        }
        return when (song.asset) {
            "demo3.wav" -> listOf(
                "We were both young when I first saw you" to "初见你时我们都还年少",
                "I close my eyes and the flashback starts" to "我闭上眼，回忆开始闪现",
                "I'm standing there on a balcony in summer air" to "我站在阳台上，夏日的空气里",
                "See the lights, see the party, the ball gowns" to "看见灯光、派对与华服",
                "See you make your way through the crowd" to "看见你穿过人群走来"
            )
            "demo1.wav", "demo2.wav" -> listOf(
                "演示曲目 · 暂无歌词" to "", "导入音源后可显示在线歌词" to "",
                "在「我的」里导入你的音源脚本" to "", "搜索在线歌曲即可同步歌词" to "",
                "八音盒 · 听你想听的" to "", "演示曲目 · 暂无歌词" to "",
                "导入音源后可显示在线歌词" to "", "八音盒 · 听你想听的" to ""
            )
            else -> listOf(
                "暂无歌词" to "", "本地音乐暂无歌词" to "",
                "导入音源后搜索在线歌曲" to "", "即可显示同步歌词与翻译" to "",
                "八音盒 · 听你想听的" to "", "暂无歌词" to "",
                "本地音乐暂无歌词" to "", "八音盒 · 听你想听的" to ""
            )
        }
    }

    fun refreshPlayer() {
        if (!::pTitle.isInitialized) return
        val cur = player.current ?: return
        pTitle.text = cur.title
        pArtist.text = artistCapsule(cur, store.immersive)
        val (c1, c2) = coverColors[Math.abs(cur.key().hashCode()) % coverColors.size]
        if (pCover.getTag(R.id.tag_key) != cur.key()) {
            pCover.setTag(R.id.tag_key, cur.key())
            val vinyl = pVinyl
            if (store.immersive && vinyl != null) {
                buildVinylContent(vinyl, cur)
            } else {
                pCover.removeAllViews()
                pCover.addView(coverView(cur, pCoverSize, 36), FrameLayout.LayoutParams(-1, -1))
            }
        }
        spinAnim?.let { if (player.isPlaying) it.resume() else it.pause() }
        if (store.immersive) pTonearm?.let { arm ->
            val target = if (player.isPlaying) 0f else 14f
            if (target != pArmTarget) {
                pArmTarget = target
                arm.animate().cancel()
                arm.animate().rotation(target).setDuration(750)
                    .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
            }
        }
        if (store.immersive) (playerPage.getChildAt(0) as? BgView)?.let {
            it.coverC1 = c1; it.coverC2 = c2; it.invalidate()
            if (lastBgKey != cur.key()) {
                lastBgKey = cur.key(); lastLyricIdx = -1
                it.alpha = 0.55f
                it.animate().alpha(1f).setDuration(450)
                    .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
                if (::pCover.isInitialized) {
                    pCover.alpha = 0.35f
                    pCover.animate().alpha(1f).setDuration(480)
                        .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
                }
            }
        }
        pPlayBtn.icon = if (player.isPlaying) "pause" else "play"
        val liked = store.likes.contains(cur.key())
        pLikeBtn.icon = if (liked) "heartFill" else "heart"
        pLikeBtn.iconColor = if (liked) C.RED else C.WHITE
        pModeBtn.icon = modeIcon()
        pModeBtn.badge = if (store.infinite) "∞" else ""
        updatePlayerProgress(player.positionMs, player.durationMs)
    }
    fun updatePlayerProgress(pos: Int, dur: Int) {
        if (!::pTime.isInitialized) return
        pTime.text = fmt(pos); pDur?.text = fmt(dur)
        val w = if (dur > 0) (ui.px(pTrackW) * pos / dur) else 0
        pProgressFill.layoutParams = FrameLayout.LayoutParams(w, -1)
        pKnob?.let { it.layoutParams = ui.flp(20, 20, Gravity.CENTER_VERTICAL or Gravity.LEFT, (w / ui.s).toInt() - 10, 0) }
        val lines = lyricsOf(player.current)
        if (lines.isNotEmpty() && dur > 0) {
            val timed = timedLyrics(player.current)
            // 有时间轴(在线完整歌词)按时间定位；无时间轴(演示/本地兜底)按约4.2秒一行推进并循环，
            // 旧逻辑按整首时长比例算，行数少时第一行停留几十秒、上面两槽长期空占位只剩3行
            val absLine: Int
            val idx: Int
            if (timed.isNotEmpty()) {
                var i = timed.indexOfLast { it.first <= pos }
                if (i < 0) i = 0
                idx = i.coerceIn(0, lines.size - 1); absLine = idx
            } else if (lines.size >= 5) {
                absLine = (pos / 4200).coerceAtLeast(0); idx = absLine % lines.size
            } else { absLine = 0; idx = 0 }
            // 5槽恒定、高亮恒在中间行：窗口不钳制 start=idx-2，首尾空槽补位，绝不掉到底部压控制区。
            val slots = listOf(pLyricPrev2, pLyricPrev, pLyricCur, pLyricNext, pLyricNext2)
            val ls = if (store.immersive) when (store.lyricSize) { "大" -> 78f; "小" -> 58f; else -> 68f }
                     else when (store.lyricSize) { "大" -> 48f; "小" -> 34f; else -> 40f }
            val curColor = if (store.immersive) Color.WHITE else C.WHITE
            val dimColor = if (store.immersive) Color.argb(168, 255, 255, 255) else C.WHITE40
            val dim2Color = if (store.immersive) Color.argb(158, 255, 255, 255) else C.WHITE40
            val slotH = pLyricSlotH
            fun styleLyric(tv: TextView, iRaw: Int) {
                // 五行恒满:窗口循环取行(首尾接续),不空槽只剩3行
                val i = ((iRaw % lines.size) + lines.size) % lines.size
                val isCur = i == idx
                val d0 = kotlin.math.abs(i - idx)
                val dist = minOf(d0, lines.size - d0)
                tv.ellipsize = null
                val baseSize = if (isCur) ls else ls * (if (dist >= 2) 0.72f else 0.82f)
                val availW = (if (tv.width > 0) tv.width / ui.s else if (store.immersive) 1120f else 860f) - 8f
                tv.typeface = if (isCur) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                tv.textSize = ui.sp(baseSize)
                val tw = tv.paint.measureText(lines[i].first) / ui.s // 设计px实测宽
                // 长歌词折两行居中(沉浸 gravity 已 CENTER):字号按两行宽自适应并封顶保槽高,不再缩成一行小字
                val wrapped = tw > availW && tw > 0f
                tv.maxLines = if (wrapped) 2 else 1
                tv.setLineSpacing(0f, 1.15f)
                if (wrapped) {
                    val cap = if (store.immersive) 58f else 36f
                    tv.textSize = ui.sp(maxOf(20f, minOf(cap, baseSize * 2f * availW / tw * 0.98f)))
                }
                tv.setTextColor(if (isCur) curColor else if (dist >= 2) dim2Color else dimColor)
                tv.typeface = if (isCur) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                val tr = if (isCur && store.lyricTrans && !wrapped) lines[i].second else "" // 折行时不叠翻译防超槽高
                tv.text = if (tr.isNotEmpty()) {
                    val sp = android.text.SpannableString(lines[i].first + "  " + tr)
                    sp.setSpan(android.text.style.RelativeSizeSpan(0.55f), lines[i].first.length + 1, sp.length, 0)
                    sp
                } else lines[i].first
            }
            val animKey = (player.current?.key() ?: "") + "|" + store.immersive + "|" + store.lyricSize + "|" + store.lyricTrans
            if (true) { // 主流:整列滚动当前行恒居中,窗口不钳制,首尾空槽补满5槽
                val start = idx - 2
                val desired = (start until start + 5).map { ((it % lines.size) + lines.size) % lines.size }
                val jump = animKey != lyricAnimKey || lyricViewLine.any { it == -999 } ||
                    desired.none { it in lyricViewLine }
                lyricAnimKey = animKey
                // 已有行平滑移到新槽位（整列上移滚动），新行从底部/顶部滑入淡入
                val used = BooleanArray(5)
                slots.forEachIndexed { vi, tv ->
                    if (tv == null) return@forEachIndexed
                    val line = lyricViewLine[vi]
                    if (!jump && line in desired) {
                        val slot = desired.indexOf(line); used[slot] = true
                        styleLyric(tv, line)
                        tv.animate().cancel()
                        tv.animate().translationY(ui.px((slot - vi) * slotH).toFloat()).alpha(1f)
                            .setDuration(850)
                            .setInterpolator(android.view.animation.PathInterpolator(0.22f, 0.61f, 0.21f, 1f)).start()
                    }
                }
                slots.forEachIndexed { vi, tv ->
                    if (tv == null) return@forEachIndexed
                    if (!jump && lyricViewLine[vi] in desired) return@forEachIndexed
                    val slot = used.indexOfFirst { !it }
                    if (slot < 0) return@forEachIndexed
                    used[slot] = true
                    val line = desired[slot]
                    lyricViewLine[vi] = line
                    styleLyric(tv, line)
                    tv.animate().cancel()
                    if (jump) {
                        tv.translationY = ui.px((slot - vi) * slotH).toFloat()
                        tv.alpha = 0f
                        tv.animate().alpha(1f).setDuration(650).start()
                    } else {
                        val fromSlot = if (slot == 4) 5 else if (slot == 0) -1 else slot
                        tv.translationY = ui.px((fromSlot - vi) * slotH).toFloat()
                        tv.alpha = 0f
                        tv.animate().translationY(ui.px((slot - vi) * slotH).toFloat()).alpha(1f)
                            .setDuration(850)
                            .setInterpolator(android.view.animation.PathInterpolator(0.22f, 0.61f, 0.21f, 1f)).start()
                    }
                }
                if (idx != lastLyricIdx) {
                    lastLyricIdx = idx
                    val vi = lyricViewLine.indexOf(idx)
                    slots.getOrNull(vi)?.let { curTv ->
                        curTv.scaleX = 0.985f; curTv.scaleY = 0.985f; curTv.pivotX = if (store.immersive) curTv.width / 2f else 0f; curTv.alpha = 0.78f
                        curTv.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(750)
                            .setInterpolator(android.view.animation.PathInterpolator(0.22f, 0.61f, 0.21f, 1f)).start()
                    }
                }
            } else {
                lyricAnimKey = animKey
                lyricViewLine = mutableListOf(-999, -999, -999, -999, -999)
                slots.forEachIndexed { slot, tv ->
                    if (tv == null) return@forEachIndexed
                    tv.animate().cancel()
                    tv.translationY = 0f; tv.alpha = 1f; tv.maxLines = 1
                    val li = idx - 2 + slot
                    tv.textSize = ui.sp(if (li == idx) ls else ls * 0.82f)
                    tv.setTextColor(if (li == idx) curColor else dimColor)
                    tv.typeface = if (li == idx) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    tv.text = lines.getOrNull(li)?.first ?: " "
                }
                lastLyricIdx = idx
            }
            pLyricTrans.text = " "
            pLyricTrans.visibility = View.GONE
        }
    }

    // ---------- 弹窗 ----------
    private var dialogReturn: View? = null
    fun showDialog(title: String, items: List<Pair<String, () -> Unit>>, sub: String = "") {
        if (!inForeground) return // 后台不弹弹窗
        if (!dialogOpen) dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(160, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.setPadding(ui.px(44), ui.px(36), ui.px(44), ui.px(36))
        val titleTv = ui.text(title, 40f, C.WHITE, true)
        titleTv.maxLines = 1; titleTv.ellipsize = android.text.TextUtils.TruncateAt.END
        panel.addView(titleTv, ui.lp(762, -2))
        var subH = 0
        if (sub.isNotEmpty()) {
            val subTv = ui.text(sub, 26f, C.WHITE60)
            // 长文（关于/免责声明）左对齐好读；短提示仍居中，同网页 .modalTip
            subTv.gravity = if (sub.length > 60) Gravity.START else Gravity.CENTER
            subTv.setLineSpacing(0f, 1.35f)
            panel.addView(subTv, ui.lp(762, -2, 0, 14, 0, 0))
            // 按 762 宽/26 字号估算折行数算高度，长文不被固定弹窗高裁切
            val lines = sub.split("\n").sumOf { maxOf(1, (it.length + 28) / 29) }
            subH = 14 + lines * 38
        }
        panel.addView(ui.spacer(1, 24))
        var first: View? = null
        val itemBox = ui.vbox()
        itemBox.setPadding(ui.px(16), ui.px(6), ui.px(16), ui.px(6)) // 左右留边防选中阴影被滚动容器裁
        for ((label, act) in items) {
            val row = ui.text(label, 30f, C.WHITE)
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = ui.glass(18, if (C.light) Color.argb(15, 38, 48, 43) else Color.argb(18, 255, 255, 255), Color.TRANSPARENT) // 同网页 .songMenuItem
            row.setPadding(ui.px(28), 0, ui.px(28), 0)
            row.maxLines = 1; row.ellipsize = android.text.TextUtils.TruncateAt.END
            row.setTag(R.id.tag_zone, "dialog")
            row.setTag(R.id.tag_radius, 18)
            ui.focusable(row, act)
            itemBox.addView(row, ui.lp(728, 84, 0, 5, 0, 5))
            if (first == null) first = row
        }
        val itemScroll = ScrollView(this); itemScroll.isVerticalScrollBarEnabled = false
        itemScroll.addView(itemBox, ViewGroup.LayoutParams(-1, -2))
        val itemsH = minOf(items.size * 94 + 12, 700)
        panel.addView(itemScroll, ui.lp(762, itemsH))
        val h = (170 + itemsH + subH).coerceAtMost(980)
        dialogLayer.addView(panel, ui.flp(850, h, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        first?.let { focus.setFocus(it) }
    }
    fun closeDialog() {
        dialogOpen = false
        currentFocus?.windowToken?.let {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it, 0)
        }
        lanServer?.stop() // 扫码弹窗关闭即停局域网服务
        val panel = if (dialogLayer.childCount > 0) dialogLayer.getChildAt(0) else null
        if (inForeground && panel != null && dialogLayer.visibility == View.VISIBLE) {
            // 弹窗柔和退出：淡化+轻微下移缩放，结束再移除
            panel.animate().cancel()
            panel.animate().alpha(0f).translationY(ui.px(20).toFloat())
                .scaleX(0.97f).scaleY(0.97f).setDuration(190)
                .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0.7f, 0.4f, 1f))
                .withEndAction {
                    if (!dialogOpen) {
                        dialogLayer.visibility = View.GONE
                        dialogLayer.removeAllViews()
                    }
                }.start()
        } else {
            dialogLayer.visibility = View.GONE
            dialogLayer.removeAllViews()
        }
        if (!inForeground) {
            // 后台关闭：焦点不能留在已移除的弹窗项上（回前台方向键无反应=卡住），
            // 先清掉，onResume 按 dialogReturn 恢复
            if (focus.focused != null && focus.zoneOf(focus.focused!!) == "dialog")
                focus.setFocus(null)
            return
        }
        if (qrUploaded) { // 扫码上传成功后刷新音源管理列表
            qrUploaded = false
            showPage(4)
            return
        }
        val rf = dialogReturn
        if (rf != null && rf.isShown) focus.setFocus(rf)
        else if (inPlayer) focus.setFocus(pPlayBtn)
        else firstFocusable(pageBox)?.let { focus.setFocus(it) }
        if (inPlayer && store.immersive) hideControlsNow() // 关弹窗回沉浸隐藏态，不先露控制条；再按返回直退普通播放页
    }

    fun showSongMenu(song: Song, queue: List<Song>, listKind: String = "",
                     listPageKey: String = "", rebuildList: (() -> Unit)? = null) {
        val liked = store.likes.contains(song.key())
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "立即播放" to { closeDialog(); playSong(song, queue) },
            "下一首播放" to {
                closeDialog()
                val q = player.queue.toMutableList()
                if (q.isEmpty()) playSong(song, listOf(song))
                else { q.add(player.index + 1, song); player.queue = q; toast("已加入下一首") }
            },
            (if (liked) "取消喜欢" else "加入喜欢") to {
                closeDialog(); toggleLike(song)
                if (listKind == "likes") rebuildList?.invoke() else if (page == 2) showPage(2)
            },
            "加入歌单" to { showAddToPlaylist(song) },
            "查看歌手「${song.artist}」" to { closeDialog(); openArtistAlbum(song, false) },
            "查看专辑「${song.album.ifEmpty { "未知专辑" }}」" to { closeDialog(); openArtistAlbum(song, true) }
        )
        // 歌单内：移出歌单（只移名单不删歌）
        val pl = if (listPageKey.startsWith("playlist:"))
            store.playlists.firstOrNull { it.id == listPageKey.removePrefix("playlist:") } else null
        if (pl != null && pl.songKeys.contains(song.key())) items.add("从歌单移出" to {
            pl.songKeys.remove(song.key()); store.savePlaylists()
            closeDialog(); rebuildList?.invoke(); toast("已从「${pl.name}」移出")
        })
        if (listKind == "recent") items.add("从最近播放移除" to {
            store.recent.remove(song.key()); store.saveRecent()
            closeDialog(); rebuildList?.invoke(); toast("已移除这条播放记录")
        })
        // 下载闭环：在线歌可下载到本地，已下载可删文件+记录
        val dl = store.downloads.firstOrNull { it.id == song.id && it.title == song.title }
        if (listPageKey == "downloads" && dl != null) items.add("删除下载" to {
            showDialog("删除下载", listOf(
                "确认删除「${song.title}」" to {
                    try { File(dl.uri).delete() } catch (e: Exception) { }
                    store.downloads.remove(dl); store.saveDownloads()
                    closeDialog(); rebuildList?.invoke(); toast("已删除下载「${song.title}」")
                },
                "取消" to { closeDialog() }
            ), "下载文件和记录一并删除，不影响喜欢和歌单")
        }) else if (song.isOnline && dl == null) items.add("下载到本地" to {
            closeDialog(); downloadSong(song)
        }) else if (song.isOnline && dl != null) items.add("已下载（在「我的-已下载」管理）" to { closeDialog() })
        if (listPageKey == "local" && !song.isOnline) {
            items.add("从列表移除（不删文件）" to {
                if (song.key() !in store.hiddenLocal) store.hiddenLocal.add(song.key())
                store.saveHiddenLocal()
                closeDialog(); rebuildList?.invoke()
                toast("已从本地列表移除「${song.title}」，文件还在，可在列表底部恢复")
            })
            items.add("删除文件" to {
                showDialog("删除文件", listOf(
                    "确认删除「${song.title}」" to { deleteLocalFile(song, rebuildList) },
                    "取消" to { closeDialog() }
                ), "真删电视/U盘里的音频文件，删了恢复不了；只想不显示请选「从列表移除」")
            })
        }
        showDialog(song.title, items, "${song.artist} · 长按/菜单键打开")
    }
    /** 长按菜单「查看歌手」进歌手页（专辑+热门）；「查看专辑」拉整张专辑歌曲 */
    fun openArtistAlbum(song: Song, byAlbum: Boolean) {
        if (!byAlbum) { openArtistPage(song.artist); return }
        val kw = song.album
        if (kw.isBlank()) { toast("这首歌没有专辑信息"); return }
        val info = try { org.json.JSONObject(song.musicInfo) } catch (e: Exception) { null }
        val albumId = info?.optString("albumId") ?: ""
        if (lx.ready && albumId.isNotEmpty() && song.source in listOf("wy", "kg")) {
            toast("正在打开专辑「$kw」…")
            val album = ArtistFeed.Album(kw, albumId, song.img, "", 0, false, song.source)
            Thread {
                val songs = try { ArtistFeed.albumSongs(album) } catch (e: Exception) { emptyList() }
                runOnUiThread {
                    if (!inForeground || dialogOpen) return@runOnUiThread
                    if (songs.isEmpty()) toast("专辑「$kw」打开失败，检查电视网络")
                    else { store.rememberOnlineBatch(songs); openList("专辑 · $kw", songs, "album:${song.source}:$albumId") }
                }
            }.start()
            return
        }
        // 无音源/无专辑 id：本地同专辑，或在线按专辑名搜索
        val local = allSongs.filter { it.album == kw }
        if (!lx.ready) {
            if (local.isEmpty()) toast("还没导入音源，本地也没有这个专辑的歌")
            else openList("专辑 · $kw", local, "album:$kw")
            return
        }
        toast("正在搜索专辑「$kw」…")
        val plat = if (song.source in lx.sources) song.source
            else HomeFeed.pickPlatform(lx.sources.keys) ?: lx.sources.keys.first()
        Thread {
            val result = try { OnlineSearch.search(plat, kw, 30) } catch (e: Exception) { emptyList() }
            val filtered = result.filter { it.album.contains(kw) || kw.contains(it.album) }
                .ifEmpty { result }
            runOnUiThread {
                if (!inForeground || dialogOpen) return@runOnUiThread
                if (filtered.isEmpty()) toast("没搜到专辑「$kw」，检查电视网络")
                else { store.rememberOnlineBatch(filtered); openList("专辑 · $kw", filtered, "album:$kw") }
            }
        }.start()
    }

    private var artistSeq = 0
    /** 歌手页：顶部歌手名 + 专辑横排卡 + 热门歌曲；无音源本地聚合 */
    fun openArtistPage(artistName: String) {
        val name = artistName.split("、", "&", ",", "，", "/").first().trim()
        if (name.isBlank()) { toast("这首歌没有歌手信息"); return }
        if (!lx.ready) {
            val local = localArtistData(name)
            if (local == null) toast("还没导入音源，本地也没有「$name」的歌")
            else showArtistPage(local)
            return
        }
        toast("正在打开歌手「$name」…")
        val seq = ++artistSeq
        val fromPage = page
        val available = lx.sources.keys.toSet()
        Thread {
            val data = ArtistFeed.fetch(available, name)
            runOnUiThread {
                if (seq != artistSeq || !inForeground || dialogOpen || page != fromPage)
                    return@runOnUiThread
                if (data == null) {
                    val local = localArtistData(name)
                    if (local != null) { showArtistPage(local); toast("在线歌手页加载失败，已显示本地歌曲") }
                    else toast("歌手「$name」加载失败，检查电视网络")
                } else {
                    store.rememberOnlineBatch(data.hot + data.albums.flatMap { it.songs })
                    showArtistPage(data)
                }
            }
        }.start()
    }

    /** 无音源：本地歌曲按歌手聚合专辑 */
    fun localArtistData(name: String): ArtistFeed.Data? {
        val songs = (allSongs + store.downloads).distinctBy { it.key() }
            .filter { it.artist.contains(name) }
        if (songs.isEmpty()) return null
        val albums = songs.filter { it.album.isNotEmpty() }
            .groupBy { it.album }
            .map { (albumName, list) ->
                ArtistFeed.Album(albumName, "", list.firstOrNull { it.img.isNotEmpty() }?.img ?: "",
                    "", list.size, true, "local", list)
            }.sortedByDescending { it.count }
        val hot = songs.sortedByDescending { store.statSongCount(it.key()) }
        return ArtistFeed.Data(name, songs.firstOrNull { it.img.isNotEmpty() }?.img ?: "",
            "local", albums, hot, albums.size, songs.size)
    }

    fun showArtistPage(data: ArtistFeed.Data) {
        listReturnPage = page; listBack = null; inList = true
        val box = ui.vbox(); box.setPadding(ui.px(64), ui.px(48), ui.px(64), ui.px(180))
        val head = ui.hbox(); head.gravity = Gravity.CENTER_VERTICAL
        head.addView(coverView(Song("artist", data.name, "", img = data.avatar), 140, 24),
            ui.lp(140, 140, 0, 0, 32, 0))
        val meta = ui.vbox()
        val nameTv = ui.text(data.name, 56f, C.WHITE, true)
        nameTv.maxLines = 1; nameTv.ellipsize = android.text.TextUtils.TruncateAt.END
        meta.addView(nameTv, ui.lp(1200, -2))
        val platName = if (data.platform == "local") "本地音乐"
            else OnlineSearch.platformName[data.platform] ?: data.platform
        val sub = listOf(platName,
            if (data.albumTotal > 0) "${data.albumTotal} 张专辑" else "",
            if (data.songTotal > 0) "${data.songTotal} 首歌" else "")
            .filter { it.isNotEmpty() }.joinToString(" · ")
        meta.addView(ui.text(sub, 28f, C.WHITE60), ui.lp(-2, -2, 0, 12, 0, 0))
        head.addView(meta)
        box.addView(head)

        box.addView(sectionTitle("专辑（${data.albums.size}）"))
        if (data.albums.isEmpty()) {
            box.addView(ui.text("没找到专辑，先听下面的热门歌曲", 28f, C.WHITE60))
        } else {
            val row = ui.hbox(); row.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12))
            for (album in data.albums) {
                val card = ui.vbox()
                card.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(8))
                card.addView(coverView(Song("album", album.name, data.name, img = album.cover), 240),
                    ui.lp(240, 240))
                val t = ui.text(album.name, 28f, C.WHITE, true)
                t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
                card.addView(t, ui.lp(240, -2, 0, 14, 0, 4))
                val sub2 = listOf(album.year,
                    when {
                        album.count <= 0 -> ""
                        album.countExact -> "${album.count} 首"
                        else -> "已找到 ${album.count} 首"
                    }).filter { it.isNotEmpty() }.joinToString(" · ")
                card.addView(ui.text(sub2.ifEmpty { "专辑" }, 24f, C.WHITE60))
                card.setTag(R.id.tag_zone, "content")
                ui.focusable(card, { openAlbumFromArtist(data, album) })
                card.layoutParams = ui.lp(256, 356, 0, 0, 20, 0)
                row.addView(card)
            }
            box.addView(hScrollRow(row))
        }

        box.addView(sectionTitle("热门歌曲"))
        if (data.hot.isEmpty()) {
            box.addView(ui.text("暂无热门歌曲", 28f, C.WHITE60))
        } else data.hot.forEachIndexed { i, sg ->
            box.addView(songRow(sg, i, data.hot, "", "artist:${data.name}"))
        }
        pageBox.removeAllViews()
        pageBox.addView(box, FrameLayout.LayoutParams(-1, -2)); noClip(pageBox)
        contentScroll.scrollTo(0, 0)
        firstFocusable(box)?.let { focus.setFocus(it) }
    }

    fun openAlbumFromArtist(data: ArtistFeed.Data, album: ArtistFeed.Album) {
        if (album.songs.isNotEmpty()) {
            openList("专辑 · ${album.name}", album.songs,
                "album:${album.platform}:${album.id.ifEmpty { album.name }}") { showArtistPage(data) }
            return
        }
        toast("正在打开专辑「${album.name}」…")
        Thread {
            val songs = try { ArtistFeed.albumSongs(album) } catch (e: Exception) { emptyList() }
            runOnUiThread {
                if (!inForeground || dialogOpen) return@runOnUiThread
                if (songs.isEmpty()) toast("专辑「${album.name}」打开失败，检查电视网络")
                else {
                    store.rememberOnlineBatch(songs)
                    openList("专辑 · ${album.name}", songs,
                        "album:${album.platform}:${album.id}") { showArtistPage(data) }
                }
            }
        }.start()
    }

    /** 下载在线歌：向音源取链后存 filesDir/downloads，登记到已下载 */
    fun downloadSong(song: Song) {
        toast("正在下载「${song.title}」…")
        lx.requestMusicUrl(song.source, song.musicInfo, qualityFor(song)) { url, err ->
            if (url.isNullOrEmpty()) { toast("下载失败：${err ?: "音源无返回"}"); return@requestMusicUrl }
            Thread {
                try {
                    val ext = url.substringBefore('?').substringAfterLast('.', "mp3")
                        .lowercase().takeIf { it in listOf("mp3", "flac", "m4a", "aac", "ogg", "wav") } ?: "mp3"
                    val dir = File(filesDir, "downloads").apply { mkdirs() }
                    val safe = "${song.title}-${song.artist}"
                        .replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
                    val dest = File(dir, "$safe.$ext")
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15000; conn.readTimeout = 60000
                    conn.setRequestProperty("User-Agent", "BayinheTV/1.0 (Android TV)")
                    if (conn.responseCode != 200) throw Exception("服务器返回 HTTP ${conn.responseCode}")
                    val total = conn.contentLengthLong
                    conn.inputStream.use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(65536)
                            var done = 0L; var lastPct = 0
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                if (total > 0) {
                                    val pct = (done * 100 / total).toInt()
                                    if (pct >= lastPct + 25 && pct < 100) {
                                        lastPct = pct
                                        runOnUiThread { toast("下载「${song.title}」$pct%") }
                                    }
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    if (dest.length() < 10240) { dest.delete(); throw Exception("文件太小，可能不是音频") }
                    runOnUiThread {
                        store.downloads.removeAll { it.id == song.id && it.title == song.title }
                        store.downloads.add(0, Song(song.id, song.title, song.artist, song.album,
                            song.durationMs, uri = dest.absolutePath, img = song.img))
                        store.saveDownloads()
                        toast("已下载「${song.title}」，在「我的-已下载」播放")
                        if (page == 4 && !dialogOpen) showPage(4)
                    }
                } catch (e: Exception) {
                    runOnUiThread { toast("下载失败：${e.message ?: "网络异常"}，请重试") }
                }
            }.start()
        }
    }
    fun showAddToPlaylist(song: Song) {
        if (store.playlists.isEmpty()) {
            showDialog("加入歌单", listOf(
                "新建歌单并加入" to {
                    showPlaylistNameDialog("新建歌单", "我的歌单 1", "创建") { name ->
                        val p = Playlist(System.currentTimeMillis().toString(), name)
                        p.songKeys.add(song.key()); store.setAddedAt(song.key())
                        store.playlists.add(p); store.savePlaylists()
                        closeDialog(); toast("已创建「$name」并加入这首歌")
                    }
                },
                "取消" to { closeDialog() }
            ), "还没有歌单")
            return
        }
        showDialog("加入歌单", store.playlists.map { p ->
            (if (p.songKeys.contains(song.key())) "${p.name}（已在歌单中）" else p.name) to {
                if (p.songKeys.contains(song.key())) { closeDialog(); toast("这首歌已在「${p.name}」里") }
                else {
                    p.songKeys.add(song.key()); store.setAddedAt(song.key())
                    store.savePlaylists(); closeDialog(); toast("已加入「${p.name}」")
                }
            }
        })
    }
    fun showQueue() {
        if (!inForeground) return
        if (player.queue.isEmpty()) { toast("队列是空的"); return }
        if (!dialogOpen) dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(190, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.setPadding(ui.px(48), ui.px(36), ui.px(48), ui.px(36))
        val head = ui.hbox(); head.gravity = Gravity.CENTER_VERTICAL
        head.addView(ui.text("播放队列", 44f, C.WHITE, true))
        head.addView(ui.text("${player.queue.size} 首${if (store.infinite) " · 无限播放开" else ""} · 长按歌曲移除",
            26f, C.WHITE60), ui.lp(-2, -2, 28, 6, 0, 0))
        panel.addView(head)
        // 顶部操作按钮
        val btnRow = ui.hbox(); btnRow.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8))
        var firstBtn: View? = null
        fun qbtn(label: String, act: () -> Unit) {
            val b = ui.text(label, 28f, C.WHITE, true); b.gravity = Gravity.CENTER
            b.background = ui.glass(36); b.setTag(R.id.tag_zone, "dialog")
            b.setTag(R.id.tag_radius, 36)
            ui.focusable(b, act)
            btnRow.addView(b, ui.lp(240, 76, 0, 24, 24, 0))
            if (firstBtn == null) firstBtn = b
        }
        qbtn("随机播放") {
            val cur = player.current
            val rest = player.queue.filter { it.key() != cur?.key() }.shuffled()
            player.queue = (listOfNotNull(cur) + rest)
            player.index = 0
            toast("已随机打乱待播队列"); showQueue()
        }
        qbtn("模式：${modeLabel()}") { cycleMode(); showQueue() }
        qbtn("无限：${if (store.infinite) "开" else "关"}") {
            store.infinite = !store.infinite; refreshMini(); showQueue()
        }
        qbtn("清空队列") {
            val cur = player.current
            player.queue = listOfNotNull(cur); player.index = 0
            toast("队列已清空，只留当前歌曲"); showQueue()
        }
        panel.addView(hScrollRow(btnRow))
        panel.addView(ui.spacer(1, 20))
        // 待播列表（独立滚动）
        val scroll = ScrollView(this); scroll.isVerticalScrollBarEnabled = false
        val list = ui.vbox(); list.setPadding(ui.px(16), ui.px(8), ui.px(16), ui.px(8)) // 左右留边防选中阴影被裁
        player.queue.forEachIndexed { i, sg ->
            val isCur = i == player.index
            val row = ui.hbox(); row.gravity = Gravity.CENTER_VERTICAL
            row.background = if (isCur) ui.glass(18, Color.argb(52, 34, 211, 238), Color.argb(110, 34, 211, 238), 2) // 当前行描边半透明，与选中环不叠成双硬框
                else ui.glass(18, Color.TRANSPARENT, Color.TRANSPARENT) // 同网页队列行透明底
            row.setPadding(ui.px(24), ui.px(8), ui.px(24), ui.px(8))
            row.addView(ui.text(if (isCur) "▶" else "${i + 1}", 28f,
                if (isCur) C.ACCENT else C.WHITE60, true), ui.lp(64, -2))
            row.addView(coverView(sg, 64, 12), ui.lp(64, 64, 0, 0, 22, 0))
            val meta = ui.vbox()
            val t = ui.text(sg.title, 30f, if (isCur) C.CYAN else C.WHITE, true)
            t.maxLines = 1; t.ellipsize = android.text.TextUtils.TruncateAt.END
            meta.addView(t)
            meta.addView(ui.text(sg.artist, 24f, C.WHITE60))
            row.addView(meta, ui.lp(712, -2))
            row.addView(ui.text(if (sg.durationMs > 0) fmt(sg.durationMs.toInt()) else "--:--",
                26f, C.WHITE60), ui.lp(110, -2))
            row.setTag(R.id.tag_zone, "dialog")
            row.setTag(R.id.tag_radius, 18)
            ui.focusable(row, { closeDialog(); player.playAt(i); onTrackStarted() }, {
                if (i == player.index) toast("正在播放的歌不能从队列移除，可先切到下一首")
                else {
                    val q = player.queue.toMutableList(); val removed = q.removeAt(i)
                    player.queue = q
                    if (i < player.index) player.index -= 1
                    toast("已从队列移除「${removed.title}」"); showQueue()
                }
            })
            list.addView(row, ui.lp(1016, 92, 8, 4, 8, 4))
        }
        scroll.addView(list, ViewGroup.LayoutParams(-1, -2))
        panel.addView(scroll, ui.lp(1080, 620))
        dialogLayer.addView(panel, ui.flp(1180, 920, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        firstBtn?.let { focus.setFocus(it) }
    }
    fun showPlayerSettings() {
        showDialog("播放设置", listOf(
            "音质：${store.quality}" to {
                store.quality = when (store.quality) { "标准" -> "高品质"; "高品质" -> "无损"; else -> "标准" }
                toast("音质已切到${store.quality}，下一首生效")
                showPlayerSettings()
            },
            "歌词字号：${store.lyricSize}" to {
                store.lyricSize = when (store.lyricSize) { "小" -> "中"; "中" -> "大"; else -> "小" }
                buildPlayerPage(); showPlayerSettings()
            },
            "歌词翻译：${if (store.lyricTrans) "开" else "关"}" to {
                store.lyricTrans = !store.lyricTrans; refreshPlayer(); showPlayerSettings()
            },
            "播放模式：${modeLabel()}" to { cycleMode(); showPlayerSettings() },
            "无限播放：${if (store.infinite) "开" else "关"}" to {
                store.infinite = !store.infinite; refreshMini(); refreshPlayer(); showPlayerSettings()
            },
            "沉浸式播放：${if (store.immersive) "开" else "关"}" to {
                closeDialog(); toggleImmersive()
            },
            "定时关闭：${if (store.sleepMinutes == 0) "关" else "${store.sleepMinutes} 分钟"}" to {
                store.sleepMinutes = when (store.sleepMinutes) { 0 -> 15; 15 -> 30; 30 -> 60; else -> 0 }
                sleepDeadline = if (store.sleepMinutes == 0) 0
                    else System.currentTimeMillis() + store.sleepMinutes * 60000L
                showPlayerSettings()
            }
        ))
    }
    fun showSettingsDialog() {
        showDialog("设置", listOf(
            "主题：${themeName()}" to { showThemeDialog() },
            "检查更新：版本 1.0" to { showUpdateInfo() },
            "导航自动隐藏：${if (store.navAutoHide) "开（默认）· 左键/返回键唤出" else "关"}" to {
                store.navAutoHide = !store.navAutoHide; navOpen = false
                applyNavAuto(); showSettingsDialog()
                toast("导航自动隐藏" + if (store.navAutoHide) "已开启，左键/返回键唤出" else "已关闭")
            },
            "关于：八音盒 1.0" to { showAbout() }
        ))
    }
    fun showThemeDialog() {
        showDialog("主题", listOf(
            "📷 扫码上传背景图（手机扫码推送）" to { closeDialog(); showQrDialog("theme") },
            "青蓝紫" to { store.themePreset = 0; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "纯深色" to { store.themePreset = 1; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "紫夜" to { store.themePreset = 2; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "青绿" to { store.themePreset = 3; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "晨光白（明亮）" to { store.themePreset = 4; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "卡其色（明亮·默认）" to { store.themePreset = 5; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "薄荷绿（明亮）" to { store.themePreset = 6; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "奶油黄（明亮）" to { store.themePreset = 7; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "浅灰（明亮）" to { store.themePreset = 8; store.themeImage = ""; applyTheme(); closeDialog(); showPage(4) },
            "自定义背景图片（相册/U盘选图）" to { closeDialog(); pickFile(REQ_IMAGE, "image/*") },
            "遮罩浓度：${when (store.shadeLevel) { 0 -> "亮"; 2 -> "暗"; else -> "中" }}" to {
                store.shadeLevel = (store.shadeLevel + 1) % 3; applyTheme(); showThemeDialog()
            },
            "恢复默认" to { store.themePreset = 5; store.themeImage = ""; store.shadeLevel = 1; applyTheme(); closeDialog(); showPage(4) }
        ), "当前：${themeName()} · 自定义背景选第一项扫码，手机传图")
    }
    fun showImportSource() {
        showDialog("导入音源", listOf(
            "扫码上传（手机扫码推送 .js 或粘贴链接）" to { closeDialog(); showQrDialog("upload") },
            "链接导入（输入 .js 直链，电视下载）" to { showLinkImportDialog() },
            "本地文件（电视/U盘里的 .js 脚本）" to { closeDialog(); pickSourceLocal() }
        ), "洛雪协议脚本由你自己获取导入，软件不内置脚本")
    }

    /** 链接导入弹窗：输入音源 .js 直链，电视下载存私有目录并注册启用 */
    fun showLinkImportDialog() {
        if (!inForeground) return
        if (!dialogOpen) dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(175, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.setPadding(ui.px(48), ui.px(36), ui.px(48), ui.px(36))
        panel.addView(ui.text("链接导入音源", 42f, C.WHITE, true))
        panel.addView(ui.text("粘贴音源 .js 直链（http:// 或 https:// 开头），电视下载后自动导入并启用。链接太长不好输，可用扫码上传在手机上粘贴。",
            26f, C.WHITE60), ui.lp(1004, -2, 0, 12, 0, 24))
        val edit = EditText(this); ui.noFocusHalo(edit)
        edit.hint = "https://…/xxx.js"; edit.setHintTextColor(C.WHITE40)
        edit.setTextColor(C.WHITE); edit.textSize = ui.sp(30f)
        edit.background = ui.glass(20); edit.isSingleLine = true
        edit.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_URI
        edit.setPadding(ui.px(28), ui.px(18), ui.px(28), ui.px(18))
        edit.setTag(R.id.tag_zone, "dialog")
        val status = ui.text("", 26f, C.CYAN)
        status.maxLines = 2
        var busy = false
        fun confirm() {
            if (busy) return
            val url = edit.text.toString().trim()
            if (url.isEmpty()) { status.text = "请先粘贴音源链接"; return }
            busy = true
            status.text = "正在下载…"
            Thread {
                val (ok, msg) = downloadSourceFromLink(url)
                runOnUiThread {
                    busy = false
                    if (ok) {
                        toast(msg)
                        closeDialog(); showPage(4)
                    } else {
                        status.text = msg
                        toast(msg)
                    }
                }
            }.start()
        }
        edit.isFocusable = true
        edit.setTag(R.id.tag_ok, { confirm() })
        panel.addView(edit, ui.lp(1004, 92))
        panel.addView(status, ui.lp(1004, -2, 0, 16, 0, 0))
        val btnRow = ui.hbox()
        val okBtn = ui.text("下载导入", 30f, C.PILL_TEXT, true); okBtn.gravity = Gravity.CENTER
        okBtn.background = ui.solid(C.PILL, 40); okBtn.setTag(R.id.tag_zone, "dialog")
        okBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(okBtn, { confirm() })
        btnRow.addView(okBtn, ui.lp(480, 84, 0, 28, 24, 0))
        val cancelBtn = ui.text("取消", 30f, C.WHITE, true); cancelBtn.gravity = Gravity.CENTER
        cancelBtn.background = ui.glass(40); cancelBtn.setTag(R.id.tag_zone, "dialog")
        cancelBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(cancelBtn, { closeDialog() })
        btnRow.addView(cancelBtn, ui.lp(480, 84, 0, 28, 0, 0))
        panel.addView(btnRow)
        dialogLayer.addView(panel, ui.flp(1100, 560, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        focus.setFocus(edit)
        edit.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * 按链接下载音源 .js（后台线程调用）：校验 http/https、跟随重定向、限 5MB、
     * 拒绝网页内容，存 filesDir/sources 并注册启用。返回 (成功, 提示文案)。
     */
    private fun downloadSourceFromLink(raw: String): Pair<Boolean, String> {
        val urlStr = raw.trim()
        var url = try { URL(urlStr) } catch (e: Exception) {
            return false to "链接格式不对，请粘贴完整的 http:// 或 https:// 链接"
        }
        if (url.protocol != "http" && url.protocol != "https")
            return false to "只支持 http:// 或 https:// 开头的链接"
        if (url.host.isNullOrEmpty()) return false to "链接格式不对，缺少域名"
        return try {
            var conn: HttpURLConnection? = null
            var hops = 0
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000; readTimeout = 20000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "BayinheTV/1.0 (Android TV)")
                    setRequestProperty("Accept", "*/*")
                }
                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrEmpty() || ++hops > 5)
                        return false to "下载失败：链接跳转异常（HTTP $code）"
                    url = URL(url, loc)
                    if (url.protocol != "http" && url.protocol != "https")
                        return false to "下载失败：链接跳转到了不支持的地址"
                    continue
                }
                if (code != 200) {
                    conn.disconnect()
                    return false to "下载失败：服务器返回 HTTP $code，请检查链接是否有效"
                }
                break
            }
            val c = conn!!
            if (c.contentLengthLong > 5L * 1024 * 1024) {
                c.disconnect(); return false to "下载失败：脚本超过 5MB"
            }
            val data = c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 5 * 1024 * 1024) break
                }
                out.toByteArray()
            }
            c.disconnect()
            when {
                data.isEmpty() -> return false to "下载失败：链接内容为空"
                data.size > 5 * 1024 * 1024 -> return false to "下载失败：脚本超过 5MB"
            }
            val head = String(data, 0, minOf(data.size, 512), Charsets.UTF_8)
                .trimStart().lowercase()
            if (head.startsWith("<!doctype") || head.startsWith("<html"))
                return false to "下载失败：这个链接打开是网页，不是 .js 脚本直链"
            // 文件名取链接最后一段，没有 .js 后缀时补上
            var name = try {
                URLDecoder.decode(url.path.substringAfterLast('/'), "UTF-8")
            } catch (e: Exception) { url.path.substringAfterLast('/') }
            if (name.isBlank()) name = "source"
            if (!name.endsWith(".js", true)) name += ".js"
            val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val dir = File(filesDir, "sources").apply { mkdirs() }
            val dest = File(dir, safe)
            dest.writeBytes(data)
            registerSource(safe, dest.absolutePath)
            true to "已下载并启用 $safe"
        } catch (e: Exception) {
            false to "下载失败：${e.message ?: "网络异常"}，请检查电视网络和链接"
        }
    }
    fun showImportPlaylist() {
        showDialog("导入歌单", listOf(
            "扫码推送链接（手机粘贴分享链接）" to { closeDialog(); showQrDialog("playlist") },
            "电视粘贴链接（QQ音乐/网易云）" to { showPlaylistLinkDialog() },
            "新建空歌单" to { closeDialog(); createPlaylist() }
        ), "歌单需设为公开；导入的是歌曲名单，不与平台账号同步，播放走音源")
    }

    /** 通用文本输入弹窗（链接/歌单内搜索共用） */
    fun showTextInputDialog(title: String, sub: String, hint: String,
                            confirmLabel: String, onConfirm: (String) -> Unit) {
        if (!inForeground) return
        if (!dialogOpen) dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(175, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.setPadding(ui.px(48), ui.px(36), ui.px(48), ui.px(36))
        panel.addView(ui.text(title, 42f, C.WHITE, true))
        panel.addView(ui.text(sub, 26f, C.WHITE60), ui.lp(1004, -2, 0, 12, 0, 24))
        val edit = EditText(this); ui.noFocusHalo(edit)
        edit.hint = hint; edit.setHintTextColor(C.WHITE40)
        edit.setTextColor(C.WHITE); edit.textSize = ui.sp(30f)
        edit.background = ui.glass(20); edit.isSingleLine = true
        edit.setPadding(ui.px(28), ui.px(18), ui.px(28), ui.px(18))
        edit.setTag(R.id.tag_zone, "dialog")
        fun confirm() {
            val v = edit.text.toString().trim()
            if (v.isEmpty()) { toast("请先输入内容"); return }
            onConfirm(v)
        }
        edit.isFocusable = true
        edit.setTag(R.id.tag_ok, { confirm() })
        panel.addView(edit, ui.lp(1004, 92))
        val btnRow = ui.hbox()
        val okBtn = ui.text(confirmLabel, 30f, C.PILL_TEXT, true); okBtn.gravity = Gravity.CENTER
        okBtn.background = ui.solid(C.PILL, 40); okBtn.setTag(R.id.tag_zone, "dialog")
        okBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(okBtn, { confirm() })
        btnRow.addView(okBtn, ui.lp(480, 84, 0, 28, 24, 0))
        val cancelBtn = ui.text("取消", 30f, C.WHITE, true); cancelBtn.gravity = Gravity.CENTER
        cancelBtn.background = ui.glass(40); cancelBtn.setTag(R.id.tag_zone, "dialog")
        cancelBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(cancelBtn, { closeDialog() })
        btnRow.addView(cancelBtn, ui.lp(480, 84, 0, 28, 0, 0))
        panel.addView(btnRow)
        dialogLayer.addView(panel, ui.flp(1100, 520, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        focus.setFocus(edit)
        edit.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun showPlaylistLinkDialog() {
        showTextInputDialog("导入歌单链接",
            "粘贴 QQ音乐 / 网易云歌单分享链接（歌单需公开）。链接太长不好输，可用扫码推送在手机上粘贴。",
            "https://music.163.com/playlist?id=…", "解析导入") { link ->
            toast("正在解析歌单…")
            Thread {
                val result = try { HomeFeed.parsePlaylistLink(link) to null }
                    catch (e: Exception) { null to (e.message ?: "解析失败") }
                runOnUiThread {
                    val (imp, err) = result
                    if (imp == null) toast("导入失败：$err")
                    else showImportedTarget(imp)
                }
            }.start()
        }
    }

    /** 解析成功后选目标：普通歌单 / 合并到喜欢 */
    fun showImportedTarget(imp: HomeFeed.Imported) {
        store.rememberOnlineBatch(imp.songs)
        val plat = OnlineSearch.platformName[imp.platform] ?: imp.platform
        showDialog("导入「${imp.name}」", listOf(
            "导入为普通歌单（${imp.songs.size} 首）" to {
                var name = imp.name
                var n = 2
                while (store.playlists.any { it.name == name }) name = "${imp.name} ${n++}"
                val p = Playlist(System.currentTimeMillis().toString(), name,
                    imp.songs.map { it.key() }.toMutableList())
                imp.songs.forEach { store.setAddedAt(it.key()) }
                store.playlists.add(p); store.savePlaylists()
                closeDialog(); showPage(0); focusPlaylistCard(p.id)
                toast("已导入歌单「$name」，${imp.songs.size} 首")
            },
            "合并到「喜欢」" to {
                var added = 0
                for (sg in imp.songs) if (sg.key() !in store.likes) {
                    store.likes.add(sg.key()); store.setAddedAt(sg.key()); added++
                }
                store.saveLikes()
                closeDialog(); showPage(2)
                toast("已合并到喜欢，新增 $added 首")
            },
            "取消" to { closeDialog() }
        ), "$plat · ${imp.songs.size} 首 · 播放走当前音源（不支持该平台时自动匹配同名歌曲）")
    }
    // ---------- 扫码推送（局域网服务 + 二维码） ----------
    private var lanServer: LanServer? = null
    private var qrStatus: TextView? = null
    private var qrUploaded = false

    fun showQrDialog(mode: String) {
        if (!inForeground) return // 后台不弹弹窗
        val title = when (mode) {
            "upload" -> "扫码上传音源"; "playlist" -> "扫码导入歌单"
            "theme" -> "扫码上传背景图"; else -> "扫码输入"
        }
        val ip = lanIp()
        if (ip == null) {
            showDialog(title, listOf("知道了" to { closeDialog() }),
                "没拿到电视的局域网地址。请确认电视已连上 WiFi（或网线），" +
                    "并且手机和电视连的是同一个 WiFi，再重新打开扫码。")
            return
        }
        if (lanServer == null) {
            lanServer = LanServer(
                onUpload = { name, data -> onLanUpload(name, data) },
                onSearch = { q -> runOnUiThread { onLanSearch(q) } },
                onLink = { url -> onLanLink(url) },
                onPlaylist = { url -> onLanPlaylist(url) },
                onTheme = { name, data -> onLanTheme(name, data) }
            )
        }
        val port = lanServer!!.start()
        if (port == 0) {
            showDialog(title, listOf("知道了" to { closeDialog() }),
                "局域网服务启动失败（端口被占用），请稍后重试。")
            return
        }
        val url = "http://$ip:$port/"
        dialogReturn = focus.focused
        dialogOpen = true
        dialogLayer.removeAllViews()
        val dim = View(this); dim.setBackgroundColor(Color.argb(175, 0, 0, 0))
        dialogLayer.addView(dim, FrameLayout.LayoutParams(-1, -1))
        val panel = ui.vbox()
        panel.background = ui.glass(32, C.PANEL)
        panel.gravity = Gravity.CENTER_HORIZONTAL
        panel.setPadding(ui.px(48), ui.px(36), ui.px(48), ui.px(36))
        val qrTitle = ui.text(title, 42f, C.WHITE, true); qrTitle.gravity = Gravity.CENTER
        panel.addView(qrTitle, ui.lp(724, -2))
        val qrSub = ui.text(
            when (mode) {
                "upload" -> "手机扫码后选择 .js 脚本上传，或粘贴音源链接提交给电视下载，自动导入并启用"
                "playlist" -> "手机扫码后粘贴 QQ音乐 / 网易云歌单分享链接，推送到电视解析导入"
                "theme" -> "手机扫码后选择一张图片上传，立刻设为电视背景"
                else -> "手机扫码后输入歌名/歌手/首字母，推送到电视搜索"
            },
            27f, C.WHITE60)
        qrSub.gravity = Gravity.CENTER
        panel.addView(qrSub, ui.lp(724, -2, 0, 12, 0, 24))
        val qrImg = ImageView(this)
        qrImg.setImageBitmap(qrBitmap(url, ui.px(440)))
        qrImg.background = ui.solid(Color.WHITE, 20)
        panel.addView(qrImg, ui.lp(440, 440))
        val urlTv = ui.text(url, 30f, C.CYAN, true); urlTv.gravity = Gravity.CENTER
        panel.addView(urlTv, ui.lp(724, -2, 0, 22, 0, 0))
        val wifiTv = ui.text("手机和电视需连同一个 WiFi；扫不了码可在手机浏览器输入上面的地址",
            25f, C.WHITE60)
        wifiTv.gravity = Gravity.CENTER
        panel.addView(wifiTv, ui.lp(724, -2, 0, 10, 0, 0))
        qrStatus = ui.text("等待手机连接…", 27f, C.WHITE)
        qrStatus!!.gravity = Gravity.CENTER
        panel.addView(qrStatus, ui.lp(724, -2, 0, 16, 0, 20))
        val closeBtn = ui.text("关闭", 30f, C.PILL_TEXT, true)
        closeBtn.gravity = Gravity.CENTER
        closeBtn.background = ui.solid(C.PILL, 40)
        closeBtn.setTag(R.id.tag_zone, "dialog")
        closeBtn.setTag(R.id.tag_radius, 40)
        ui.focusable(closeBtn, { closeDialog() })
        panel.addView(closeBtn, ui.lp(360, 80))
        dialogLayer.addView(panel, ui.flp(820, 960, Gravity.CENTER))
        dialogLayer.visibility = View.VISIBLE
        noClip(dialogLayer)
        panel.alpha = 0f; panel.translationY = ui.px(32).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.25f, 0.8f, 0.3f, 1f)).start()
        focus.setFocus(closeBtn)
    }

    /** 手机上传音源（服务线程回调）：存私有目录 + 注册启用，UI 切主线程 */
    private fun onLanUpload(name: String, data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        val head = String(data, 0, minOf(data.size, 512), Charsets.UTF_8).trimStart().lowercase()
        if (head.startsWith("<!doctype") || head.startsWith("<html")) return false
        return try {
            val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .ifBlank { "source.js" }
            val dir = File(filesDir, "sources").apply { mkdirs() }
            val dest = File(dir, safe)
            dest.writeBytes(data)
            registerSource(safe, dest.absolutePath)
            qrUploaded = true
            runOnUiThread {
                qrStatus?.text = "已收到「$safe」，导入并启用成功，关闭后在音源管理查看"
                toast("已导入并启用 $safe")
            }
            true
        } catch (e: Exception) { false }
    }

    /** 手机粘贴音源链接（服务线程回调）：电视下载 .js 并注册启用，结果回手机页面 */
    private fun onLanLink(url: String): Pair<Boolean, String> {
        runOnUiThread { qrStatus?.text = "收到链接，正在下载…" }
        val (ok, msg) = downloadSourceFromLink(url)
        if (ok) qrUploaded = true
        runOnUiThread {
            qrStatus?.text = if (ok) "$msg，关闭后在音源管理查看" else msg
            toast(msg)
        }
        return ok to msg
    }

    /** 手机推送歌单链接（服务线程）：电视解析，成功后在电视上选导入目标 */
    private fun onLanPlaylist(url: String): Pair<Boolean, String> {
        runOnUiThread { qrStatus?.text = "收到歌单链接，正在解析…" }
        return try {
            val imp = HomeFeed.parsePlaylistLink(url)
            runOnUiThread {
                toast("已解析歌单「${imp.name}」${imp.songs.size} 首")
                closeDialog()
                showImportedTarget(imp)
            }
            true to "已解析「${imp.name}」${imp.songs.size} 首，请在电视上选择导入目标"
        } catch (e: Exception) {
            val msg = e.message ?: "解析失败"
            runOnUiThread { qrStatus?.text = "导入失败：$msg"; toast("导入失败：$msg") }
            false to msg
        }
    }

    /** 手机上传背景图（服务线程）：校验可解码后存 theme_bg 并生效 */
    private fun onLanTheme(name: String, data: ByteArray): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            val dest = File(filesDir, "theme_bg.jpg")
            dest.writeBytes(data)
            runOnUiThread {
                store.themeImage = dest.absolutePath
                applyTheme()
                qrStatus?.text = "背景图已生效，关闭后查看"
                toast("自定义背景已生效")
            }
            true
        } catch (e: Exception) { false }
    }

    /** 手机推送搜索文字（主线程）：填入搜索框并触发建议，关弹窗跳搜索页 */
    private fun onLanSearch(q: String) {
        searchQuery = q
        store.searchHistory.remove(q)
        store.searchHistory.add(0, q)
        store.saveHistory()
        toast("手机推送搜索：$q")
        closeDialog()
        showPage(1)
    }

    private fun registerSource(name: String, path: String) {
        // 重导入同名：旧记录的脚本文件若与新文件不同路径，一并删掉不留孤儿
        store.sources.filter { it.name == name && it.path.isNotEmpty() && it.path != path }
            .forEach { try { File(it.path).delete() } catch (e: Exception) { } }
        store.sources.removeAll { it.name == name }
        store.sources.forEach { it.enabled = false }
        store.sources.add(0, SourceScript(name, true, path))
        store.saveSources()
        // 导入即加载执行（扫码/链接在服务线程回调，切主线程操作 WebView）
        runOnUiThread { loadEnabledSource() }
    }
    fun showUpdateInfo() {
        showDialog("检查更新", listOf("知道了" to { closeDialog() }),
            "当前版本 1.0。八音盒没有更新服务器，无法在线检查更新；" +
                "有新版时用新 APK 覆盖安装即可，音源、歌单、喜欢等数据不会丢。")
    }
    fun showAbout() {
        showDialog("关于八音盒", listOf("知道了" to { closeDialog() }),
            "八音盒 1.0 · 原生 Android TV 音乐软件\n" +
                "为大屏和遥控器设计的音乐播放器。数据只存电视本地，覆盖安装不丢数据。\n\n" +
                "免责声明\n" +
                "1. 本软件仅为音乐播放器，不内置、不提供、不分发任何音源脚本及音乐内容。\n" +
                "2. 在线播放需使用者自行导入洛雪协议音源脚本（扫码/链接/本地文件），" +
                "脚本的来源、合法性及使用后果由使用者自行承担。\n" +
                "3. 歌曲、歌词、封面等内容的版权归原作者及相应音乐平台所有。" +
                "请遵守各平台服务条款与版权法规，仅供个人学习使用，不得用于商业或侵权用途。\n" +
                "4. 因使用第三方脚本或内容产生的纠纷与损失，本软件及作者不承担责任。\n\n" +
                "项目地址\nhttps://github.com/loadingI234/bayinhe")
    }

    // ---------- 文件选择 ----------
    private fun pickFile(req: Int, type: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); this.type = type
        }
        // 部分电视没有系统文件选择器（DocumentsUI），startActivity 会静默无反应，先查可解析性
        if (packageManager.resolveActivity(intent, 0) == null) {
            toast("电视上没有系统文件选择器，请用扫码上传或链接导入")
            return
        }
        try { startActivityForResult(intent, req) }
        catch (e: Exception) { toast("打开文件选择器失败，请用扫码上传或链接导入") }
    }

    /** 内置文件浏览选音源：不依赖系统文件选择器，直接扫电视存储/U盘里的 .js */
    private fun pickSourceLocal() {
        toast("正在查找电视/U盘里的 .js 脚本…")
        Thread {
            val found = mutableListOf<Pair<String, String>>() // 显示名 to 路径或 content uri
            val seen = mutableSetOf<String>()
            // 1) 直接扫存储目录（电视内置存储 + /storage 下的 U盘/移动硬盘）
            val roots = mutableListOf<File>()
            try { Environment.getExternalStorageDirectory()?.let { roots.add(it) } } catch (e: Exception) { }
            try {
                File("/storage").listFiles()?.forEach {
                    if (it.isDirectory && it.name != "emulated" && it.name != "self") roots.add(it)
                }
            } catch (e: Exception) { }
            fun walk(dir: File, depth: Int) {
                if (depth > 5 || found.size >= 100) return
                val kids = try { dir.listFiles() } catch (e: Exception) { null } ?: return
                for (f in kids) {
                    if (found.size >= 100) return
                    try {
                        if (f.isDirectory) {
                            if (f.name.startsWith(".") || f.name == "Android") continue
                            walk(f, depth + 1)
                        } else if (f.name.endsWith(".js", true) && f.length() in 1..5_000_000) {
                            if (seen.add(f.absolutePath))
                                found.add("${f.name}（${f.parentFile?.name ?: ""}）" to f.absolutePath)
                        }
                    } catch (e: Exception) { }
                }
            }
            roots.distinctBy { it.absolutePath }.forEach { walk(it, 0) }
            // 2) MediaStore 文件索引补扫（目录直读被系统拦截时仍可能命中）
            try {
                val uri = MediaStore.Files.getContentUri("external")
                contentResolver.query(uri,
                    arrayOf(MediaStore.Files.FileColumns._ID,
                        MediaStore.Files.FileColumns.DISPLAY_NAME),
                    "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.js'",
                    null, null)?.use { c ->
                    while (c.moveToNext() && found.size < 100) {
                        val name = c.getString(1) ?: continue
                        val u = "$uri/${c.getLong(0)}"
                        if (seen.add(name.lowercase())) found.add("$name（媒体库索引）" to u)
                    }
                }
            } catch (e: Exception) { }
            runOnUiThread {
                if (!inForeground) return@runOnUiThread
                val items = mutableListOf<Pair<String, () -> Unit>>()
                for ((label, path) in found) items.add(label to {
                    closeDialog(); importSourceFromPath(path)
                })
                items.add("没找到？用系统文件选择器" to { closeDialog(); pickFile(REQ_SOURCE, "*/*") })
                items.add("改用扫码上传（手机推送）" to { closeDialog(); showQrDialog("upload") })
                showDialog("选择音源脚本 .js", items,
                    if (found.isEmpty())
                        "电视/U盘里没扫到 .js 文件：把脚本放进电视存储或 U 盘根目录再试，或用扫码上传"
                    else "找到 ${found.size} 个 .js 文件，点选即导入并启用")
            }
        }.start()
    }

    /** 从本地路径或 content uri 复制音源脚本到私有目录并注册启用 */
    private fun importSourceFromPath(path: String) {
        Thread {
            var name = path.substringAfterLast('/').substringBefore('?')
            if (path.startsWith("content://")) name = queryName(Uri.parse(path))
            if (!name.endsWith(".js", true)) name = "$name.js"
            var destPath = ""
            try {
                val dir = File(filesDir, "sources").apply { mkdirs() }
                val dest = File(dir, name.replace(Regex("[\\\\/:*?\"<>|]"), "_"))
                if (path.startsWith("content://")) {
                    contentResolver.openInputStream(Uri.parse(path))?.use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                } else {
                    File(path).inputStream().use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                }
                destPath = dest.absolutePath
            } catch (e: Exception) { }
            runOnUiThread {
                if (destPath.isEmpty() || !File(destPath).exists() || File(destPath).length() == 0L) {
                    toast("读取脚本文件失败，请换个文件或用扫码上传"); return@runOnUiThread
                }
                registerSource(name, destPath)
                toast("已导入并启用 $name，正在加载音源…")
                if (inForeground) showPage(4)
            }
        }.start()
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == REQ_DELETE) {
            val song = pendingDeleteSong; val rebuild = pendingDeleteRebuild
            pendingDeleteSong = null; pendingDeleteRebuild = null
            if (song != null) {
                if (res == RESULT_OK) {
                    // 系统授权弹窗批准后文件已被系统删除（createDeleteRequest）
                    // 或已授予删除权限（API 29 RecoverableSecurityException），再补删一次兜底
                    try { contentResolver.delete(Uri.parse(song.uri), null, null) } catch (e: Exception) { }
                    cleanupDeletedLocal(song, rebuild)
                } else toast("已取消删除，文件还在")
            }
            return
        }
        if (res != RESULT_OK) return
        val uri = data?.data ?: return
        val name = queryName(uri)
        when (req) {
            REQ_SOURCE -> {
                if (!name.endsWith(".js", true)) { toast("请选择 .js 音源脚本文件"); return }
                // 复制到 app 私有目录并登记启用，LX 引擎随即加载执行
                var path = ""
                try {
                    val dir = File(filesDir, "sources").apply { mkdirs() }
                    val dest = File(dir, name.replace(Regex("[\\\\/:*?\"<>|]"), "_"))
                    contentResolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                    path = dest.absolutePath
                } catch (e: Exception) { }
                if (path.isEmpty() || !File(path).exists() || File(path).length() == 0L) {
                    toast("读取脚本文件失败，请换个文件或用扫码上传"); return
                }
                registerSource(name, path)
                toast("已导入并启用 $name，正在加载音源…")
                showPage(4)
            }
            REQ_FOLDER -> {
                try {
                    contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (e: Exception) { }
                store.localFolderUri = uri.toString()
                toast("正在扫描所选文件夹…")
                scanLocalAsync {
                    toast("本地音乐共 ${visibleLocalSongs.size} 首")
                    if (inForeground) showPage(4)
                }
            }
            REQ_IMAGE -> {
                try {
                    val dest = File(filesDir, "theme_bg.jpg")
                    contentResolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                    store.themeImage = dest.absolutePath
                    applyTheme(); toast("自定义背景已生效"); showPage(4)
                } catch (e: Exception) { toast("读取图片失败") }
            }
        }
    }
    private fun queryName(uri: Uri): String {
        var name = "未命名文件"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        } catch (e: Exception) { }
        return name
    }

    // ---------- 本地音乐删除文件 ----------
    private var pendingDeleteSong: Song? = null
    private var pendingDeleteRebuild: (() -> Unit)? = null

    /** 真删本地文件：MediaStore 直删，权限不够走系统授权弹窗；文件夹文件走 SAF 删除 */
    fun deleteLocalFile(song: Song, rebuildList: (() -> Unit)?) {
        if (player.current?.key() == song.key()) player.pause()
        var deleted = false
        var needConsent = false
        try {
            deleted = when {
                song.uri.startsWith("content://media/") ->
                    contentResolver.delete(Uri.parse(song.uri), null, null) > 0
                song.uri.startsWith("content://") ->
                    DocumentsContract.deleteDocument(contentResolver, Uri.parse(song.uri))
                song.uri.isNotEmpty() -> File(song.uri).delete()
                else -> false
            }
        } catch (e: SecurityException) {
            needConsent = song.uri.startsWith("content://media/")
            if (!needConsent) deleted = false
        } catch (e: Exception) { deleted = false }
        when {
            deleted -> cleanupDeletedLocal(song, rebuildList)
            needConsent || (song.uri.startsWith("content://media/") && Build.VERSION.SDK_INT >= 30) -> {
                // Android 11+ 删非本应用媒体文件要用户在系统弹窗里批准
                try {
                    pendingDeleteSong = song; pendingDeleteRebuild = rebuildList
                    val pi = MediaStore.createDeleteRequest(
                        contentResolver, listOf(Uri.parse(song.uri)))
                    startIntentSenderForResult(pi.intentSender, REQ_DELETE, null, 0, 0, 0)
                    closeDialog()
                } catch (e: Exception) {
                    pendingDeleteSong = null; pendingDeleteRebuild = null
                    closeDialog()
                    toast("没删掉：系统没给删除权限，可先「从列表移除」隐藏它")
                }
            }
            else -> {
                closeDialog()
                toast("没删掉：没有删除权限（文件夹里的歌重新选一次文件夹授权写入再试），可先「从列表移除」")
            }
        }
    }

    /** 文件已删：清本地列表/隐藏/喜欢/最近/歌单/队列记录并刷新 */
    fun cleanupDeletedLocal(song: Song, rebuildList: (() -> Unit)?) {
        val k = song.key()
        localSongs = localSongs.filter { it.key() != k }
        store.hiddenLocal.remove(k); store.saveHiddenLocal()
        if (store.likes.remove(k)) store.saveLikes()
        if (store.recent.remove(k)) store.saveRecent()
        var plChanged = false
        for (p in store.playlists) if (p.songKeys.remove(k)) plChanged = true
        if (plChanged) store.savePlaylists()
        player.queue = player.queue.filter { it.key() != k }
        closeDialog(); rebuildList?.invoke()
        toast("已删除文件「${song.title}」")
        scanLocalAsync() // 与 MediaStore 同步，避免幽灵记录
    }

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        try { startActivityForResult(intent, REQ_FOLDER) }
        catch (e: Exception) { toast("电视上没有文件夹选择器，可把音乐放进电视存储自动扫描") }
    }

    /** 递归扫描用户选的本地文件夹（U盘/电视存储），音频文件并入本地音乐 */
    fun scanFolderSongs(): List<Song> {
        val uriStr = store.localFolderUri
        if (uriStr.isEmpty()) return emptyList()
        val out = mutableListOf<Song>()
        try {
            val treeUri = Uri.parse(uriStr)
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            fun walk(docId: String, depth: Int) {
                if (depth > 6 || out.size >= 2000) return
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                contentResolver.query(childrenUri, arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2) ?: ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) walk(id, depth + 1)
                        else if (mime.startsWith("audio/") ||
                            name.lowercase().substringAfterLast('.', "") in
                            listOf("mp3", "flac", "m4a", "aac", "ogg", "wav", "ape")) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            val title = name.substringBeforeLast('.')
                            out.add(Song(docUri.toString(), title, "本地文件夹", "",
                                uri = docUri.toString(), pinyin = Pinyin.initials(title)))
                        }
                    }
                }
            }
            walk(rootId, 0)
        } catch (e: Exception) { }
        return out
    }

    companion object { const val REQ_SOURCE = 11; const val REQ_IMAGE = 12; const val REQ_FOLDER = 13; const val REQ_DELETE = 14 }
}
