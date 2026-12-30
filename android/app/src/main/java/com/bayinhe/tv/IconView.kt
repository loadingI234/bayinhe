package com.bayinhe.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 矢量绘制图标（Canvas 路径），不依赖 emoji/字体字形，电视字体下不糊不黄。
 * icon: play/pause/prev/next/heart/heartFill/shuffle/repeat/repeatOne/list/
 *       expand/compress/gear/quality/folder/download/playlist/theme/refresh/info/plus/note
 */
class IconView(ctx: Context, icon: String = "play") : View(ctx) {
    var icon: String = icon
        set(v) { field = v; invalidate() }
    var iconColor: Int = Color.WHITE
        set(v) { field = v; invalidate() }
    /** 右上角小角标（如无限播放 ∞、单曲 1 已内置 repeatOne） */
    var badge: String = ""
        set(v) { field = v; invalidate() }
    /** SVG 绘制盒占按钮比例，与网页版逐项一致：
     *  迷你侧钮 34/58、迷你播放 40/84、播放页侧钮 42/72、播放页播放 52/110、
     *  齿轮 40/76、排行榜徽章 34/52、瓷砖 36/68。盒内是 24 网格，描边 2 网格单位。 */
    var iconScale: Float = 0.58f
        set(v) { field = v; invalidate() }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.clipRect(0, 0, width, height) // 图标绝不溢出按钮边界(火焰白竖线事故)
        val s = min(width, height).toFloat() * iconScale // SVG 盒边长（设计px）
        if (s <= 0) return
        val cx = width / 2f; val cy = height / 2f
        // 24 网格映射到盒：(v-12)*3u，整盒 72u=s。旧公式 u=按钮/100 使图标占按钮72%，
        // 比网页大一圈（真机截图迷你条图标明显大于网页），已改与网页同盒同描边。
        val u = s / 72f
        fill.color = iconColor
        stroke.color = iconColor
        stroke.strokeWidth = 7f * u

        fun tri(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            val p = Path()
            p.moveTo(cx + x1 * u, cy + y1 * u)
            p.lineTo(cx + x2 * u, cy + y2 * u)
            p.lineTo(cx + x3 * u, cy + y3 * u)
            p.close()
            canvas.drawPath(p, fill)
        }
        fun bar(x: Float, y: Float, w: Float, h: Float, r: Float = 3f) {
            canvas.drawRoundRect(RectF(cx + x * u, cy + y * u, cx + (x + w) * u, cy + (y + h) * u),
                r * u, r * u, fill)
        }
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, w: Float = 7f) {
            stroke.strokeWidth = w * u
            canvas.drawLine(cx + x1 * u, cy + y1 * u, cx + x2 * u, cy + y2 * u, stroke)
        }
        fun heart(filled: Boolean) {
            val p = Path()
            p.moveTo(cx, cy + 26 * u)
            p.cubicTo(cx - 34 * u, cy + 2 * u, cx - 26 * u, cy - 26 * u, cx - 12 * u, cy - 26 * u)
            p.cubicTo(cx - 4 * u, cy - 26 * u, cx, cy - 20 * u, cx, cy - 14 * u)
            p.cubicTo(cx, cy - 20 * u, cx + 4 * u, cy - 26 * u, cx + 12 * u, cy - 26 * u)
            p.cubicTo(cx + 26 * u, cy - 26 * u, cx + 34 * u, cy + 2 * u, cx, cy + 26 * u)
            p.close()
            if (filled) canvas.drawPath(p, fill)
            else { stroke.strokeWidth = 6.5f * u; canvas.drawPath(p, stroke) }
        }
        fun arrowHead(x: Float, y: Float, dir: Int) { // dir: 0右 1左 2上 3下
            val p = Path()
            when (dir) {
                0 -> { p.moveTo(cx + (x + 10) * u, cy + y * u); p.lineTo(cx + (x - 4) * u, cy + (y - 10) * u); p.lineTo(cx + (x - 4) * u, cy + (y + 10) * u) }
                1 -> { p.moveTo(cx + (x - 10) * u, cy + y * u); p.lineTo(cx + (x + 4) * u, cy + (y - 10) * u); p.lineTo(cx + (x + 4) * u, cy + (y + 10) * u) }
                2 -> { p.moveTo(cx + x * u, cy + (y - 10) * u); p.lineTo(cx + (x - 10) * u, cy + (y + 4) * u); p.lineTo(cx + (x + 10) * u, cy + (y + 4) * u) }
                else -> { p.moveTo(cx + x * u, cy + (y + 10) * u); p.lineTo(cx + (x - 10) * u, cy + (y - 4) * u); p.lineTo(cx + (x + 10) * u, cy + (y - 4) * u) }
            }
            p.close(); canvas.drawPath(p, fill)
        }

        // Lucide (ISC) 24 网格路径渲染：M/L/H/V/C/A/Z，坐标映射到 -36..36 设计单位
        var svgFill = false
        fun svgIcon(vararg ds: String) {
            stroke.strokeWidth = 6f * u
            for (d in ds) {
              try {
                // 注意：正则字符类里不能带空格——空格会被当成 token 且永不被消费，
                // while 死循环占满主线程，系统杀进程表现为闪退（2026-12-30 真机事故）
                val toks = tokenCache.getOrPut(d) {
                    Regex("[MLHVCAZmlhvcaz]|-?\\d*\\.?\\d+").findAll(d).map { it.value }.toList()
                }
                val path = Path(); var i = 0; var cmd = 'M'
                var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
                fun num(): Float = if (i < toks.size) toks[i++].toFloatOrNull() ?: 0f else 0f
                fun px(v: Float) = cx + (v - 12f) * 3f * u
                fun py(v: Float) = cy + (v - 12f) * 3f * u
                var guard = 0
                while (i < toks.size && guard++ < 10000) { // 硬上限：任何畸形路径都不许死循环
                    val before = i
                    val tk = toks[i]
                    if (tk.length == 1 && tk[0].isLetter()) { cmd = tk[0]; i++
                        if (cmd == 'Z' || cmd == 'z') { path.close(); x = sx; y = sy; continue } }
                    val rel = cmd.isLowerCase()
                    when (cmd.uppercaseChar()) {
                        'M' -> { val nx = num() + if (rel) x else 0f; val ny = num() + if (rel) y else 0f
                            path.moveTo(px(nx), py(ny)); x = nx; y = ny; sx = x; sy = y; cmd = if (rel) 'l' else 'L' }
                        'L' -> { val nx = num() + if (rel) x else 0f; val ny = num() + if (rel) y else 0f
                            path.lineTo(px(nx), py(ny)); x = nx; y = ny }
                        'H' -> { val nx = num() + if (rel) x else 0f; path.lineTo(px(nx), py(y)); x = nx }
                        'V' -> { val ny = num() + if (rel) y else 0f; path.lineTo(px(x), py(ny)); y = ny }
                        'C' -> { val x1 = num() + if (rel) x else 0f; val y1 = num() + if (rel) y else 0f
                            val x2 = num() + if (rel) x else 0f; val y2 = num() + if (rel) y else 0f
                            val nx = num() + if (rel) x else 0f; val ny = num() + if (rel) y else 0f
                            path.cubicTo(px(x1), py(y1), px(x2), py(y2), px(nx), py(ny)); x = nx; y = ny }
                        'A' -> { var rx = num().coerceAtLeast(0.01f); var ry = num().coerceAtLeast(0.01f); num(); val large = num() != 0f; val sweep = num() != 0f
                            val nx = num() + if (rel) x else 0f; val ny = num() + if (rel) y else 0f
                            val dx = (x - nx) / 2; val dy = (y - ny) / 2
                            val lam = dx * dx / (rx * rx) + dy * dy / (ry * ry)
                            if (lam > 1f) { val s = kotlin.math.sqrt(lam); rx *= s; ry *= s }
                            val numr = rx * rx * ry * ry - rx * rx * dy * dy - ry * ry * dx * dx
                            val den = rx * rx * dy * dy + ry * ry * dx * dx
                            val co = (if (large != sweep) 1f else -1f) * kotlin.math.sqrt(maxOf(0f, numr / den))
                            val ccx = co * rx * dy / ry + (x + nx) / 2
                            val ccy = -co * ry * dx / rx + (y + ny) / 2
                            val oval = RectF(px(ccx - rx), py(ccy - ry), px(ccx + rx), py(ccy + ry))
                            fun ang(vx: Float, vy: Float) = Math.toDegrees(Math.atan2(vy.toDouble(), vx.toDouble())).toFloat()
                            val startA = ang((x - ccx) / rx, (y - ccy) / ry)
                            var sweepDeg = ang((nx - ccx) / rx, (ny - ccy) / ry) - startA
                            if (sweep && sweepDeg < 0) sweepDeg += 360f
                            if (!sweep && sweepDeg > 0) sweepDeg -= 360f
                            if (rx > 0f && ry > 0f && den > 0f && oval.width() > 0f && oval.height() > 0f)
                                path.arcTo(oval, startA, sweepDeg, false)
                            else path.lineTo(px(nx), py(ny))
                            x = nx; y = ny }
                        else -> i++ // 未知 token 直接消费，绝不原地打转
                    }
                    if (i == before) i++ // 兜底推进
                }
                canvas.drawPath(path, if (svgFill) fill else stroke)
              } catch (e: Exception) { /* 单条图标路径坏了只丢这个图标，不闪退 */ }
            }
        }

        fun svgIconF(vararg ds: String) { svgFill = true; svgIcon(*ds); svgFill = false }
        when (icon) {
            "play" -> svgIcon("M6 3l14 9-14 9V3z") // Lucide play
            "pause" -> svgIcon("M6 4h4v16H6z", "M14 4h4v16h-4z") // Lucide pause
            "prev" -> svgIcon("M19 20 9 12l10-8v16z", "M5 19V5") // Lucide skip-back
            "next" -> svgIcon("m5 4 10 8-10 8V4z", "M19 5v14") // Lucide skip-forward
            "heart" -> svgIcon("M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z")
            "heartFill" -> svgIconF("M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z")
            "list" -> { svgIcon("M21 15V6", "M3 6h10", "M3 12h10", "M3 18h4"); stroke.strokeWidth = 6f * u; canvas.drawCircle(cx + 18f * u, cy + 18f * u, 9f * u, stroke) }
            "shuffle" -> svgIcon("m18 14 4-4-4-4", "m18 22 4-4-4-4", "M2 18h4l9.5-9.5a2.1 2.1 0 0 1 1.5-.6H22", "M2 6h4l2.5 2.5", "M13.5 15.5 15 17a2.1 2.1 0 0 0 1.5.6H22")
            "repeat", "repeatOne" -> {
                svgIcon("m17 2 4 4-4 4", "M3 11v-1a4 4 0 0 1 4-4h14", "m7 22-4-4 4-4", "M21 13v1a4 4 0 0 1-4 4H3")
                if (icon == "repeatOne") {
                    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = iconColor; textSize = 39f * u; textAlign = Paint.Align.CENTER
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    }
                    canvas.drawText("1", cx, cy + 14 * u, tp)
                }
            }
            "expand" -> svgIcon("M8 3H5a2 2 0 0 0-2 2v3", "M21 8V5a2 2 0 0 0-2-2h-3", "M3 16v3a2 2 0 0 0 2 2h3", "M16 21h3a2 2 0 0 0 2-2v-3")
            "compress" -> svgIcon("M8 3v3a2 2 0 0 1-2 2H3", "M21 8h-3a2 2 0 0 1-2-2V3", "M3 16h3a2 2 0 0 1 2 2v3", "M16 21v-3a2 2 0 0 1 2-2h3")
            "gear" -> { svgIcon("M19.26 9.75L19.50 10.79L22.54 10.84L22.54 13.16L19.50 13.21L19.26 14.25L18.72 15.55L18.16 16.45L20.27 18.63L18.63 20.27L16.45 18.16L15.55 18.72L14.25 19.26L13.21 19.50L13.16 22.54L10.84 22.54L10.79 19.50L9.75 19.26L8.45 18.72L7.55 18.16L5.37 20.27L3.73 18.63L5.84 16.45L5.28 15.55L4.74 14.25L4.50 13.21L1.46 13.16L1.46 10.84L4.50 10.79L4.74 9.75L5.28 8.45L5.84 7.55L3.73 5.37L5.37 3.73L7.55 5.84L8.45 5.28L9.75 4.74L10.79 4.50L10.84 1.46L13.16 1.46L13.21 4.50L14.25 4.74L15.55 5.28L16.45 5.84L18.63 3.73L20.27 5.37L18.16 7.55L18.72 8.45Z"); stroke.strokeWidth = 6f * u; canvas.drawCircle(cx, cy, 10.2f * u, stroke) }
            "quality" -> { val u = u * 1.3f // 音质：均衡器滑杆
                line(-20f, -24f, -20f, 24f, 6f); line(0f, -24f, 0f, 24f, 6f); line(20f, -24f, 20f, 24f, 6f)
                canvas.drawCircle(cx - 20 * u, cy - 8 * u, 8f * u, fill)
                canvas.drawCircle(cx, cy + 10 * u, 8f * u, fill)
                canvas.drawCircle(cx + 20 * u, cy - 14 * u, 8f * u, fill)
            }
            "folder" -> svgIcon("m6 14 1.5-2.9A2 2 0 0 1 9.24 10H20a2 2 0 0 1 1.94 2.5l-1.54 6a2 2 0 0 1-1.95 1.5H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H18a2 2 0 0 1 2 2v2")
            "download" -> svgIcon("M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4", "m7 10 5 5 5-5", "M12 15V3")
            "playlist" -> { svgIcon("M21 15V6", "M3 6h10", "M3 12h10", "M3 18h4"); stroke.strokeWidth = 6f * u; canvas.drawCircle(cx + 18f * u, cy + 18f * u, 9f * u, stroke) }
            "note" -> { val u = u * 1.3f
                canvas.drawCircle(cx - 10 * u, cy + 18 * u, 11f * u, fill)
                bar(0f, -26f, 7f, 44f, 2f)
                tri(0f, -26f, 26f, -16f, 0f, -6f)
            }
            "theme" -> { val u = u * 1.3f
                stroke.strokeWidth = 6.5f * u
                canvas.drawCircle(cx, cy, 26f * u, stroke)
                val p = Path()
                p.arcTo(RectF(cx - 26 * u, cy - 26 * u, cx + 26 * u, cy + 26 * u), -90f, 180f)
                p.close()
                canvas.drawPath(p, fill)
            }
            "refresh" -> { val u = u * 1.3f
                stroke.strokeWidth = 6.5f * u
                canvas.drawArc(RectF(cx - 24 * u, cy - 24 * u, cx + 24 * u, cy + 24 * u),
                    -60f, 300f, false, stroke)
                arrowHead(20f, -18f, 0)
            }
            "info" -> { val u = u * 1.3f
                stroke.strokeWidth = 6.5f * u
                canvas.drawCircle(cx, cy, 27f * u, stroke)
                canvas.drawCircle(cx, cy - 13 * u, 5f * u, fill)
                bar(-4f, -2f, 8f, 20f, 3f)
            }
            "flame" -> svgIcon("M12 3.5c.9 2.9-3.4 4.7-3.4 7.9a3.4 3.4 0 0 0 6.8 0c0-1.5-.8-2.7-1.6-3.9-.2.9-.8 1.6-1.5 2C12.7 7 12.5 5.2 12 3.5z", "M6.8 10.2C5.6 11.6 5 13.1 5 14.7a7 7 0 0 0 14 0c0-2.4-1.2-4.3-2.6-6")
            "star" -> svgIcon("M12 3.6l2.6 5.5 6 .7-4.4 4.1 1.2 5.9L12 16.9l-5.4 2.9 1.2-5.9L3.4 9.8l6-.7z")
            "trend" -> svgIcon("M4 18.5 9.5 12l3.5 3.5L19.5 8", "M14.8 7.8h4.7v4.7")
            "plus" -> { line(-29f, 0f, 29f, 0f, 10f); line(0f, -29f, 0f, 29f, 10f) }
            else -> tri(-14f, -22f, -14f, 22f, 24f, 0f)
        }

        if (badge.isNotEmpty()) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = iconColor; textSize = 44f * u; textAlign = Paint.Align.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            canvas.drawText(badge, cx + 39 * u, cy - 29 * u, tp)
        }
    }

    companion object {
        // 路径 token 缓存：onDraw 每帧不再重新正则解析
        private val tokenCache = HashMap<String, List<String>>()
    }
}
