package com.bayinhe.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object C {
    // 主题调色板：WHITE/WHITE60/WHITE40 是主/次/弱文字色（明亮主题下为深色），
    // GLASS/GLASS_LINE 玻璃卡填充/描边，PANEL 弹窗/迷你条底，PILL 导航选中胶囊
    var light = false
    var BG = Color.parseColor("#0B1020")
    var WHITE = Color.WHITE
    var WHITE60 = Color.argb(184, 255, 255, 255)
    var WHITE40 = Color.argb(148, 255, 255, 255)
    var GLASS = Color.argb(31, 255, 255, 255)
    var GLASS_LINE = Color.argb(42, 255, 255, 255) // 低透明边框，边缘柔和不生硬
    var PANEL = Color.argb(245, 24, 28, 44)
    var NAV_BG = Color.argb(165, 16, 20, 36)
    var PILL = Color.WHITE
    var PILL_TEXT = Color.BLACK
    val CYAN = Color.parseColor("#22D3EE")
    val BLUE = Color.parseColor("#3B82F6")
    val PURPLE = Color.parseColor("#8B5CF6")
    val RED = Color.parseColor("#F43F5E")
    var ACCENT = CYAN
    var BTN = Color.argb(31, 255, 255, 255) // 圆形/图标按钮底：跟随主题，不用白底

    // preset: 0青蓝紫 1纯深色 2紫夜 3青绿 4晨光白 5卡其色 6薄荷绿 7奶油黄 8浅灰
    // 明亮主题底色压暗一档（非纯白），防电视过曝
    fun applyPalette(preset: Int) {
        light = preset in 4..8
        if (light) {
            val ink = Color.parseColor("#26302B")
            // 明亮主题拉开差异：晨光白近白/卡其暖棕黄/薄荷明显绿/奶油明显黄/浅灰冷灰
            BG = Color.parseColor(when (preset) {
                4 -> "#F8F6F0"; 5 -> "#DCC69C"; 6 -> "#C7E7CF"; 7 -> "#F6DE8E"; else -> "#D8DBDC"
            })
            WHITE = ink
            WHITE60 = Color.argb(192, 38, 48, 43)
            WHITE40 = Color.argb(158, 38, 48, 43)
            GLASS = Color.argb(140, 255, 255, 255)
            GLASS_LINE = Color.argb(24, 38, 48, 43)
            PANEL = Color.parseColor(when (preset) {
                4 -> "#FCFAF5"; 5 -> "#F3E8CF"; 6 -> "#EAF6ED"; 7 -> "#FCF0C4"; else -> "#EFF1F1"
            }).let { Color.argb(248, Color.red(it), Color.green(it), Color.blue(it)) }
            NAV_BG = Color.argb(150, 255, 255, 255)
            PILL = Color.parseColor(when (preset) {
                4 -> "#3A3A34"; 5 -> "#5C4520"; 6 -> "#1E6B3C"; 7 -> "#7A5A00"; else -> "#3E4749"
            }); PILL_TEXT = Color.WHITE
            ACCENT = Color.parseColor(when (preset) {
                4 -> "#8A7A52"; 5 -> "#7A5C2E"; 6 -> "#237A43"; 7 -> "#8F6A00"; else -> "#4E5A5C"
            })
            // 按钮底 = 主题底色混入胶囊深色（卡其→暖棕米），与背景同族不发白
            BTN = Color.rgb(
                (Color.red(BG) * 0.72 + Color.red(PILL) * 0.28).toInt(),
                (Color.green(BG) * 0.72 + Color.green(PILL) * 0.28).toInt(),
                (Color.blue(BG) * 0.72 + Color.blue(PILL) * 0.28).toInt())
        } else {
            BG = Color.parseColor("#0B1020")
            WHITE = Color.WHITE
            WHITE60 = Color.argb(184, 255, 255, 255)
            WHITE40 = Color.argb(148, 255, 255, 255)
            GLASS = Color.argb(31, 255, 255, 255)
            GLASS_LINE = Color.argb(42, 255, 255, 255)
            PANEL = Color.argb(245, 24, 28, 44)
            NAV_BG = Color.argb(165, 16, 20, 36)
            PILL = Color.WHITE; PILL_TEXT = Color.BLACK
            ACCENT = CYAN
            BTN = Color.argb(31, 255, 255, 255)
        }
    }
}

class Ui(val ctx: Context, val s: Float) { // s = 设计px→实际px 缩放
    fun px(v: Int) = (v * s).toInt()
    fun sp(v: Float) = v * s / ctx.resources.displayMetrics.scaledDensity

    fun glass(radius: Int = 24, fill: Int = C.GLASS, line: Int = Color.TRANSPARENT, lineW: Int = 1): GradientDrawable { // 默认无描边防竖痕
        val d = GradientDrawable()
        d.cornerRadius = px(radius).toFloat() // 圆角与网页版同值，不再+6（选中框圆角随背景，两端一致）
        d.setColor(fill)
        if (line != Color.TRANSPARENT && lineW > 0) d.setStroke(px(lineW).coerceAtLeast(1), line) // 透明描边不画，防边缘白晕/双轮廓
        return d
    }
    fun solid(color: Int, radius: Int = 24): GradientDrawable {
        val d = GradientDrawable(); d.cornerRadius = px(radius).toFloat(); d.setColor(color); return d
    }
    fun gradient(c1: Int, c2: Int, radius: Int = 24): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2))
        d.cornerRadius = px(radius).toFloat(); return d
    }

    fun text(t: String, size: Float, color: Int = C.WHITE, bold: Boolean = false): TextView {
        val tv = TextView(ctx)
        tv.text = t; tv.textSize = sp(size); tv.setTextColor(color)
        if (bold) tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
        tv.includeFontPadding = false
        return tv
    }
    fun vbox(): LinearLayout { val l = LinearLayout(ctx); l.orientation = LinearLayout.VERTICAL; return l }
    fun hbox(): LinearLayout { val l = LinearLayout(ctx); l.orientation = LinearLayout.HORIZONTAL; return l }
    fun lp(w: Int, h: Int, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(if (w < 0) w else px(w), if (h < 0) h else px(h))
        p.setMargins(px(ml), px(mt), px(mr), px(mb)); return p
    }
    fun flp(w: Int, h: Int, gravity: Int, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0): FrameLayout.LayoutParams {
        val p = FrameLayout.LayoutParams(if (w < 0) w else px(w), if (h < 0) h else px(h), gravity)
        p.setMargins(px(ml), px(mt), px(mr), px(mb)); return p
    }
    fun spacer(w: Int, h: Int): View { val v = View(ctx); v.layoutParams = lp(w, h); return v }

    /** 可聚焦容器：记录回调，焦点样式由 FocusEngine 统一画描边 */
    /** 关系统默认焦点高亮（白晕），选中态只用自绘柔和描边，与网页版一致 */
    fun noFocusHalo(v: View) {
        v.elevation = 0f; v.outlineProvider = null; v.stateListAnimator = null
        if (android.os.Build.VERSION.SDK_INT >= 26) v.defaultFocusHighlightEnabled = false
    }
    fun focusable(v: View, onOk: () -> Unit, onLong: (() -> Unit)? = null): View {
        v.isFocusable = true; v.isClickable = true
        noFocusHalo(v)
        v.setTag(R.id.tag_ok, onOk)
        if (onLong != null) v.setTag(R.id.tag_long, onLong)
        v.setOnClickListener { onOk() }
        if (onLong != null) v.setOnLongClickListener { onLong(); true }
        return v
    }
}

/** 空间焦点引擎：边缘间隙+投影重叠优先，最近一行优先（网页版修复结论） */
class FocusEngine(private val ui: Ui, private val onFocus: (View?) -> Unit) {
    var focused: View? = null
        private set
    var zoneOf: (View) -> String = { "content" }
    var allowZones: (String, String, Int) -> Boolean = { _, _, _ -> true }

    fun setFocus(v: View?) {
        if (focused === v) { onFocus(v); return }
        focused = v
        v?.requestFocus()
        onFocus(v)
    }

    private fun rect(v: View): Rect {
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    fun move(dir: Int, candidates: List<View>): Boolean {
        val cur = focused ?: return false
        if (!cur.isShown) return false
        val cr = rect(cur)
        val curZone = zoneOf(cur)
        var best: View? = null; var bestScore = Double.MAX_VALUE
        for (v in candidates) {
            if (v === cur || !v.isShown || v.width == 0) continue
            if (!allowZones(curZone, zoneOf(v), dir)) continue
            val r = rect(v)
            val (gap, overlapGap) = when (dir) {
                0 -> (cr.top - r.bottom) to axisGap(cr.left, cr.right, r.left, r.right)      // 上
                1 -> (r.top - cr.bottom) to axisGap(cr.left, cr.right, r.left, r.right)      // 下
                2 -> (cr.left - r.right) to axisGap(cr.top, cr.bottom, r.top, r.bottom)      // 左
                else -> (r.left - cr.right) to axisGap(cr.top, cr.bottom, r.top, r.bottom)   // 右
            }
            if (gap < -ui.px(10)) continue // 主轴重叠太多不算该方向
            val centerOff = when (dir) {
                0, 1 -> Math.abs((cr.left + cr.right) / 2 - (r.left + r.right) / 2)
                else -> Math.abs((cr.top + cr.bottom) / 2 - (r.top + r.bottom) / 2)
            }
            val score = gap.coerceAtLeast(0) * 1.0 + overlapGap * 3.0 + centerOff * 0.01 +
                if (gap < 0) 100000.0 else 0.0
            if (score < bestScore) { bestScore = score; best = v }
        }
        if (best != null) { setFocus(best); return true }
        return false
    }

    private fun axisGap(a1: Int, a2: Int, b1: Int, b2: Int): Int =
        if (b2 < a1) a1 - b2 else if (b1 > a2) b1 - a2 else 0
}

/**
 * 选中描边（与网页版 .focused 同规格）：只有 3 设计px 半透明内描边，无阴影/内发光，
 * 微放大由 paintFocus 做。描边完全画在 bounds 内侧、圆角与背景一致。
 */
class FocusRingDrawable(
    private val radiusPx: Float,
    private val color: Int,
    private val strokePx: Float,
    @Suppress("unused") private val glowPx: Float = 0f
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= strokePx * 2 || b.height() <= strokePx * 2) return
        // 主描边：中心内缩半个线宽，整条落在 bounds 内
        val inset = strokePx / 2f
        paint.strokeWidth = strokePx
        paint.color = color
        val r = (radiusPx - inset).coerceAtLeast(2f)
        canvas.drawRoundRect(RectF(b.left + inset, b.top + inset,
            b.right - inset, b.bottom - inset), r, r, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 焦点滚动完全由 ensureVisible/ensureHVisible 手动控制，禁止系统原生
 * requestChildRectangleOnScreen 在 requestFocus 时抢滚——两者打架会让
 * 首页下滑后上滑时页面停在半路回不去（2026-12-30 真机问题）。
 */
class NoFocusScrollView(ctx: Context) : ScrollView(ctx) {
    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean = false
}
class NoFocusHScrollView(ctx: Context) : HorizontalScrollView(ctx) {
    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean = false
}
