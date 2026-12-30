package com.bayinhe.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** 主题背景：底色 + 三色光晕（青左上/蓝中上/紫右下）+ 牛皮纸颗粒纹理，预设切换配色 */
class BgView(ctx: Context) : View(ctx) {
    var preset = 5 // 默认卡其色
    var dim = 0.62f // 压暗
    var coverC1 = 0 // 沉浸式封面色氛围（非0时覆盖预设）
    var coverC2 = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grainPaint = Paint()

    // preset: 0青蓝紫 1纯深色 2紫夜 3青绿 4晨光白 5卡其色 6薄荷绿 7奶油黄 8浅灰
    private fun colors(): Triple<Int, Int, Int>? = if (coverC1 != 0) Triple(coverC1, coverC2, coverC1) else when (preset) {
        1 -> null
        2 -> Triple(Color.parseColor("#7C3AED"), Color.parseColor("#DB2777"), Color.parseColor("#4C1D95"))
        3 -> Triple(Color.parseColor("#14B8A6"), Color.parseColor("#22D3EE"), Color.parseColor("#065F46"))
        4 -> Triple(Color.parseColor("#EFE7D3"), Color.parseColor("#E9EDE1"), Color.parseColor("#F3EBD8"))
        5 -> Triple(Color.parseColor("#B9975C"), Color.parseColor("#CBAE73"), Color.parseColor("#A4834B"))
        6 -> Triple(Color.parseColor("#79C98D"), Color.parseColor("#97D8A6"), Color.parseColor("#57B873"))
        7 -> Triple(Color.parseColor("#EFC33F"), Color.parseColor("#F7D66B"), Color.parseColor("#E0AE2A"))
        8 -> Triple(Color.parseColor("#AFB5B7"), Color.parseColor("#C4C8C9"), Color.parseColor("#969E9F"))
        else -> Triple(Color.parseColor("#0E7490"), Color.parseColor("#1E40AF"), Color.parseColor("#5B21B6"))
    }
    private fun baseColor(): Int = if (coverC1 != 0) Color.parseColor("#0B1020") else C.BG

    // 牛皮纸颗粒强度（0-255，叠在底色/光晕上、内容之下）：卡其最明显，其他明亮轻颗粒，
    // 深色极轻；沉浸封面氛围按主题强度 55% 叠加，自定义图片时本 View 被图片盖住也不加
    private fun grainAlpha(): Int = (if (coverC1 != 0) 55 else 100) * when (preset) {
        5 -> 150 // 卡其色
        7 -> 96  // 奶油黄
        6 -> 88  // 薄荷绿
        4, 8 -> 80 // 晨光白/浅灰
        1 -> 16  // 纯深色极轻
        else -> 22 // 青蓝紫/紫夜/青绿极轻
    } / 100

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(baseColor())
        val w = width.toFloat(); val h = height.toFloat()
        colors()?.let { cols ->
            glow(canvas, w * 0.08f, h * 0.05f, w * 0.42f, cols.first)
            glow(canvas, w * 0.55f, h * 0.0f, w * 0.45f, cols.second)
            glow(canvas, w * 0.95f, h * 0.95f, w * 0.45f, cols.third)
            paint.shader = null
        }
        // 明亮主题不压黑（底色已压暗一档防过曝）；沉浸封面氛围仍压暗保白字可读
        val d = if (coverC1 != 0) dim else if (preset in 4..8) 0f else dim
        if (d > 0f) {
            paint.color = Color.argb((d * 255).toInt(), 0, 0, 0)
            canvas.drawRect(0f, 0f, w, h, paint)
        }
        val ga = grainAlpha()
        if (ga > 0 && width > 0 && height > 0) {
            // 颗粒位图尺寸封顶并容错：4K 电视整屏生成会在主线程 OOM/卡死闪退
            try {
                grainBitmap(width, height)?.let { bmp ->
                    grainPaint.alpha = ga
                    grainPaint.isFilterBitmap = true
                    // 外扩 4px 绘制，颗粒图边缘不露接缝竖线
                    canvas.drawBitmap(bmp, null,
                        android.graphics.RectF(-4f, -4f, w + 4f, h + 4f), grainPaint)
                }
            } catch (e: Throwable) { /* 颗粒失败降级为纯底色，绝不闪退 */ }
        }
    }

    private fun glow(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val c = Color.argb(105, Color.red(color), Color.green(color), Color.blue(color))
        paint.shader = RadialGradient(cx, cy, r, c, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
    }

    companion object {
        private var tile: Bitmap? = null
        private var tileW = 0; private var tileH = 0

        /**
         * 预生成一张可无缝平铺的牛皮纸噪点 tile（全应用共享，只生成一次）：
         * 细颗粒（逐像素随机）+ 低频纸浆斑驳（粗网格环绕双线性插值）+ 短纤维划痕。
         * 深棕点与浅色点并存，alpha 自带上限，强度再由 grainAlpha() 按主题缩放。
         */
        private var grainFailed = false
        private fun grainBitmap(vw: Int, vh: Int): Bitmap? {
            if (grainFailed) return null
            val gw = min(960, max(320, vw / 2)); val gh = min(540, max(180, vh / 2)) // 封顶 960x540，拉伸铺满
            tile?.let { if (tileW == gw && tileH == gh) return it }
            try {
            val size = gw
            val rnd = Random(20261229)
            // 低频斑驳粗网格（环绕取样保证平铺无缝）
            val cells = 8
            val cellsY = max(2, gh * cells / gw)
            val grid = FloatArray(cells * cellsY) { rnd.nextFloat() }
            fun coarse(x: Int, y: Int): Float {
                val fx = x.toFloat() / size * cells
                val fy = y.toFloat() / gh * cellsY
                val x0 = fx.toInt(); val y0 = fy.toInt()
                var tx = fx - x0; var ty = fy - y0
                tx = tx * tx * (3 - 2 * tx); ty = ty * ty * (3 - 2 * ty) // smoothstep
                fun g(cx: Int, cy: Int) = grid[((cy % cellsY + cellsY) % cellsY) * cells + ((cx % cells + cells) % cells)]
                val top = g(x0, y0) * (1 - tx) + g(x0 + 1, y0) * tx
                val bot = g(x0, y0 + 1) * (1 - tx) + g(x0 + 1, y0 + 1) * tx
                return top * (1 - ty) + bot * ty
            }
            val px = IntArray(gw * gh)
            for (y in 0 until gh) for (x in 0 until gw) {
                val v = (rnd.nextFloat() - 0.5f) * 0.78f + (coarse(x, y) - 0.5f) * 0.58f
                px[y * gw + x] = when {
                    v > 0.07f -> Color.argb(
                        min(88, ((v - 0.07f) * 165).toInt()), 92, 69, 38) // 深棕颗粒
                    v < -0.09f -> Color.argb(
                        min(66, ((-v - 0.09f) * 130).toInt()), 255, 248, 230) // 浅色纤维点
                    else -> Color.TRANSPARENT
                }
            }
            val bmp = Bitmap.createBitmap(px, gw, gh, Bitmap.Config.ARGB_8888)
            // 短纤维划痕：随机方向小线段，环绕绘制保证平铺无缝
            val c = Canvas(bmp)
            val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f }
            repeat(300) {
                val x = rnd.nextFloat() * gw
                val y = rnd.nextFloat() * gh
                val ang = rnd.nextFloat() * Math.PI.toFloat()
                val len = 4f + rnd.nextFloat() * 11f
                val dx = kotlin.math.cos(ang) * len
                val dy = kotlin.math.sin(ang) * len
                fp.color = if (rnd.nextBoolean())
                    Color.argb(10 + rnd.nextInt(18), 92, 69, 38)
                else
                    Color.argb(8 + rnd.nextInt(15), 255, 248, 230)
                c.drawLine(x, y, x + dx, y + dy, fp)
            }
            tile = bmp; tileW = gw; tileH = gh
            return bmp
            } catch (e: Throwable) { grainFailed = true; return null }
        }
    }
}
