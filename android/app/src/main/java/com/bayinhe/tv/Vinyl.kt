package com.bayinhe.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * 沉浸唱片定稿三层同心圆：外圈封面模糊（柔边）/ 中圈黑色黑胶环 / 中心清晰封面（直径55%，上层叠加）。
 * 本 View 画模糊外圈 + 黑胶环，随 vinyl 容器整体转动。设计坐标 560。
 */
class VinylDiscView(ctx: Context, private val s: Float,
                    private val c1: Int, private val c2: Int) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var blurred: Bitmap? = null
    private fun px(v: Float) = v * s

    fun setCover(bmp: Bitmap) {
        // 外圈直接用封面图放大模糊填满：先整图（中心裁切会取到白衬衫发灰），
        // 白封面也保留其黑/白/绿内容色，不染色、不加灰罩；缩到36px平滑放大即模糊
        blurred = try {
            val side = (minOf(bmp.width, bmp.height) * 0.88f).toInt().coerceAtLeast(8) // 内裁12%去封面自带白边
            val cx = (bmp.width - side) / 2; val cy = (bmp.height - side) / 2
            val crop = Bitmap.createBitmap(bmp, cx, cy, side, side)
            Bitmap.createScaledBitmap(crop, 96, 96, true)
        } catch (e: Throwable) { null }
        invalidate()
    }


    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val cx = width / 2f; val cy = height / 2f
        val r = minOf(width, height) / 2f

        // 外圈：封面模糊，径向柔边（内侧 70% 透明 -> 82~96% 实 -> 外缘透明）
        // 必须圆形裁切：模糊图是方形，整盘旋转时不裁会露出菱形尖角
        paint.style = Paint.Style.FILL
        val clip = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        canvas.save(); canvas.clipPath(clip)
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        val b = blurred
        if (b != null) {
            paint.shader = null; paint.alpha = 255
            paint.isFilterBitmap = true
            // 封面本身颜色：轻饱和+轻对比，不染色不罩灰
            val cm = ColorMatrix().apply { setSaturation(1.9f) }
            cm.postConcat(ColorMatrix(floatArrayOf(
                1.25f, 0f, 0f, 0f, -24f,
                0f, 1.25f, 0f, 0f, -24f,
                0f, 0f, 1.25f, 0f, -24f,
                0f, 0f, 0f, 1f, 0f)))
            paint.colorFilter = ColorMatrixColorFilter(cm)
            val d = (r * 1.04f).toInt()
            canvas.drawBitmap(b, null,
                Rect((cx - d).toInt(), (cy - d).toInt(), (cx + d).toInt(), (cy + d).toInt()), paint)
            paint.colorFilter = null
        } else {
            paint.shader = RadialGradient(cx, cy, r, c1, c2, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r, paint)
            paint.shader = null
        }
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        paint.shader = RadialGradient(cx, cy, r,
            intArrayOf(Color.BLACK, Color.BLACK, Color.TRANSPARENT),
            floatArrayOf(0f, 0.97f, 0.998f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null; paint.xfermode = null; paint.style = Paint.Style.FILL
        canvas.restoreToCount(layer)
        canvas.restore() // 解除圆形裁切

        // 中圈：黑色黑胶环（直径 78%）
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(13, 13, 16)
        canvas.drawCircle(cx, cy, r * 0.78f, paint)
        // 沟槽细环（黑环范围内）
        paint.style = Paint.Style.STROKE
        var gr = r * 0.765f; var i = 0
        while (gr > r * 0.575f) {
            paint.strokeWidth = px(1.6f)
            paint.color = if (i % 2 == 0) Color.argb(46, 255, 255, 255)
                          else Color.argb(90, 0, 0, 0)
            canvas.drawCircle(cx, cy, gr, paint)
            gr -= px(5.2f); i++
        }
        // 黑环外沿细线
        paint.color = Color.argb(70, 0, 0, 0); paint.strokeWidth = px(2f) // 黑环外沿不用白线,防白边残留
        canvas.drawCircle(cx, cy, r * 0.78f - px(1.5f), paint)
        // 光泽弧
        paint.strokeCap = Paint.Cap.ROUND
        for ((start, sweep, alpha, frac) in listOf(
            floatArrayOf(118f, 52f, 36f, 0.68f),
            floatArrayOf(298f, 40f, 26f, 0.64f)
        )) {
            paint.color = Color.argb(alpha.toInt(), 255, 255, 255)
            paint.strokeWidth = r * 0.13f
            val rr = r * frac
            canvas.drawArc(RectF(cx - rr, cy - rr, cx + rr, cy + rr), start, sweep, false, paint)
        }
        paint.strokeCap = Paint.Cap.BUTT
    }
}

/**
 * 唱臂：用户最初参考图那种白色弯臂，右上枢轴，针落黑胶环。
 * 设计坐标 560，枢轴 (545,15) 靠近唱片，针尖 (395,145) 落黑环沟槽。
 * 抬起/落下由外部 rotation 动画，pivot 设在枢轴点。
 */
class TonearmView(ctx: Context, private val s: Float) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun px(v: Float) = v * s
    val pivotDesignX = 545f
    val pivotDesignY = 15f

    override fun onDraw(canvas: Canvas) {
        if (width > 0) { val k = width / px(560f); canvas.scale(k, k) } // 设计坐标560，按唱片实际尺寸缩放
        val pivotX = px(pivotDesignX); val pivotY = px(pivotDesignY)
        // 白色弯臂（二次贝塞尔）+ 阴影
        val path = Path().apply {
            moveTo(pivotX, pivotY)
            quadTo(px(515f), px(78f), px(405f), px(128f))
        }
        paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.argb(90, 0, 0, 0); paint.strokeWidth = px(11f)
        canvas.save(); canvas.translate(px(3f), px(7f)); canvas.drawPath(path, paint); canvas.restore()
        paint.color = Color.rgb(242, 242, 245); paint.strokeWidth = px(9f)
        canvas.drawPath(path, paint)
        // 唱针
        paint.strokeWidth = px(5f)
        canvas.drawLine(px(405f), px(128f), px(395f), px(145f), paint) // 针尖落黑环沟槽
        // 枢轴：深色小圆 + 白轴心
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(20, 20, 23)
        canvas.drawCircle(pivotX, pivotY, px(21f), paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = px(3f)
        paint.color = Color.argb(140, 255, 255, 255)
        canvas.drawCircle(pivotX, pivotY, px(21f), paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(242, 242, 245)
        canvas.drawCircle(pivotX, pivotY, px(7f), paint)
    }
}
