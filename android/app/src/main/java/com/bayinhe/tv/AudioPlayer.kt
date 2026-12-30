package com.bayinhe.tv

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import java.io.File

class AudioPlayer(private val ctx: Context) {
    private var mp: MediaPlayer? = null
    var current: Song? = null
    var queue: List<Song> = emptyList()
    var index: Int = -1
    var onStateChanged: (() -> Unit)? = null
    var onCompleted: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    /** 在线歌曲取播放地址（LX 引擎），回调 (url, error)，主线程 */
    var urlResolver: ((Song, (String?, String?) -> Unit) -> Unit)? = null
    private var startToken = 0

    val isPlaying: Boolean get() = try { mp?.isPlaying == true } catch (e: Exception) { false }
    val positionMs: Int get() = try { mp?.currentPosition ?: 0 } catch (e: Exception) { 0 }
    val durationMs: Int get() = try { val d = mp?.duration ?: 0; if (d > 0) d else (current?.durationMs ?: 0).toInt() } catch (e: Exception) { 0 }

    fun play(song: Song, queue: List<Song>) {
        this.queue = queue
        index = queue.indexOfFirst { it.key() == song.key() }
        start(song)
    }
    fun playAt(i: Int) {
        if (i !in queue.indices) return
        index = i; start(queue[i])
    }

    private fun start(song: Song) {
        current = song
        val token = ++startToken
        if (song.isOnline) {
            // 在线歌：先停旧的，异步向音源脚本取 URL 再播
            try { mp?.release() } catch (e: Exception) {}
            mp = null
            onStateChanged?.invoke()
            val resolver = urlResolver
            if (resolver == null) { onError?.invoke("音源引擎未就绪"); return }
            resolver(song) { url, err ->
                if (token != startToken) return@resolver // 已切歌，丢弃
                if (url.isNullOrEmpty()) {
                    onError?.invoke("取播放地址失败：${err ?: "音源无返回"}")
                    onStateChanged?.invoke()
                } else startWithUrl(song, url)
            }
            return
        }
        startLocal(song)
    }

    private fun startWithUrl(song: Song, url: String) {
        try {
            mp?.release()
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            p.setDataSource(url)
            p.setOnPreparedListener { it.start(); onStateChanged?.invoke() }
            p.setOnCompletionListener { onCompleted?.invoke() }
            p.setOnErrorListener { _, _, _ -> onError?.invoke("播放失败：${song.title}"); true }
            p.prepareAsync()
            mp = p
        } catch (e: Exception) {
            onError?.invoke("播放失败：${e.message}")
        }
        onStateChanged?.invoke()
    }

    private fun startLocal(song: Song) {
        try {
            mp?.release()
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            when {
                song.asset.isNotEmpty() -> {
                    val afd = ctx.assets.openFd(song.asset)
                    p.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    afd.close()
                }
                song.uri.startsWith("content://") -> p.setDataSource(ctx, Uri.parse(song.uri))
                song.uri.isNotEmpty() -> p.setDataSource(song.uri)
                else -> { onError?.invoke("这首歌没有可播放地址"); return }
            }
            p.setOnPreparedListener { it.start(); onStateChanged?.invoke() }
            p.setOnCompletionListener { onCompleted?.invoke() }
            p.setOnErrorListener { _, _, _ -> onError?.invoke("播放失败：${song.title}"); true }
            p.prepareAsync()
            mp = p
        } catch (e: Exception) {
            onError?.invoke("播放失败：${e.message}")
        }
        onStateChanged?.invoke()
    }

    fun toggle() {
        val p = mp ?: run { current?.let { start(it) }; return }
        try { if (p.isPlaying) p.pause() else p.start() } catch (e: Exception) { current?.let { start(it) } }
        onStateChanged?.invoke()
    }
    fun pause() { try { if (mp?.isPlaying == true) mp?.pause() } catch (e: Exception) {}; onStateChanged?.invoke() }
    fun seekTo(ms: Int) { try { mp?.seekTo(ms.coerceIn(0, durationMs.coerceAtLeast(0))) } catch (e: Exception) {} }
    fun seekBy(deltaMs: Int) = seekTo(positionMs + deltaMs)

    /** mode: 0顺序 1随机 2单曲。返回是否成功切歌 */
    fun next(mode: Int, manual: Boolean): Boolean {
        if (queue.isEmpty()) return false
        if (mode == 2 && !manual) { seekTo(0); try { mp?.start() } catch (e: Exception) {}; return true }
        val ni = when {
            mode == 1 && queue.size > 1 -> { var r = index; while (r == index) r = (Math.random() * queue.size).toInt(); r }
            index + 1 < queue.size -> index + 1
            manual -> 0
            else -> return false
        }
        index = ni; start(queue[ni]); return true
    }
    fun prev(): Boolean {
        if (queue.isEmpty()) return false
        if (positionMs > 3000) { seekTo(0); return true }
        index = if (index - 1 >= 0) index - 1 else queue.size - 1
        start(queue[index]); return true
    }
    fun release() { try { mp?.release() } catch (e: Exception) {}; mp = null }
}
