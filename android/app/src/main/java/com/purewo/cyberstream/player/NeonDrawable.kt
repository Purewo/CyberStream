package com.purewo.cyberstream.player

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import com.purewo.cyberstream.R
import org.xmlpull.v1.XmlPullParser

/**
 * 播放器统一的切角外框，与详情页的选集样式一致：黑色半透明底，叠加青紫渐变的填充和描边。
 * 布局通过 drawable 资源使用，样式见 player_attrs.xml；代码里可以直接创建普通样式。
 */
class NeonDrawable() : Drawable() {
    private var style = LINE
    private var start = CYAN
    private var end = VIOLET
    private var highlighted = false
    private var density = 1f
    private var cut = 0f
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val shape = Path()
    private val edge = Path()

    /** @param accent 以紫色为主，用于有集名的一集 */
    constructor(selected: Boolean, accent: Boolean, density: Float) : this() {
        highlighted = selected
        this.density = density
        cut = 8 * density
        if (accent) {
            start = VIOLET
            end = CYAN
        }
    }

    override fun inflate(r: Resources, parser: XmlPullParser, attrs: AttributeSet, theme: Resources.Theme?) {
        super.inflate(r, parser, attrs, theme)
        density = r.displayMetrics.density
        val values = theme?.obtainStyledAttributes(attrs, R.styleable.NeonDrawable, 0, 0) ?: r.obtainAttributes(attrs, R.styleable.NeonDrawable)
        style = values.getInt(R.styleable.NeonDrawable_neonStyle, LINE)
        cut = values.getDimension(R.styleable.NeonDrawable_neonCut, density * if (style >= DIALOG) 18 else 8)
        values.recycle()
    }

    override fun onBoundsChange(bounds: Rect) = rebuild()

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        if (style >= DIALOG) return false
        rebuild()
        return true
    }

    private fun rebuild() {
        val selected = highlighted || android.R.attr.state_selected in state
        val focused = android.R.attr.state_focused in state
        val pressed = android.R.attr.state_pressed in state
        val bright = selected || focused || style == STRONG
        stroke.strokeWidth = density * if (selected || focused || style >= DIALOG) 1.5f else 1f

        val inset = stroke.strokeWidth / 2
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        shape.rewind()
        edge.rewind()
        when (style) {
            SIDE -> {
                edge.moveTo(left + cut, top)
                edge.lineTo(left, top + cut)
                edge.lineTo(left, bottom - cut)
                edge.lineTo(left + cut, bottom)
                shape.addPath(edge)
                shape.lineTo(bounds.right.toFloat(), bottom)
                shape.lineTo(bounds.right.toFloat(), top)
            }
            SHEET -> {
                edge.moveTo(left, top + cut)
                edge.lineTo(left + cut, top)
                edge.lineTo(right - cut, top)
                edge.lineTo(right, top + cut)
                shape.addPath(edge)
                shape.lineTo(right, bounds.bottom.toFloat())
                shape.lineTo(left, bounds.bottom.toFloat())
            }
            else -> {
                shape.moveTo(left, top)
                shape.lineTo(right - cut, top)
                shape.lineTo(right, top + cut)
                shape.lineTo(right, bottom)
                shape.lineTo(left + cut, bottom)
                shape.lineTo(left, bottom - cut)
                shape.close()
                edge.addPath(shape)
            }
        }
        shape.close()

        fun gradient(from: Int, to: Int) =
            LinearGradient(left, top, right, bottom, start.withAlpha(from), end.withAlpha(to), Shader.TileMode.CLAMP)
        base.color = when (style) {
            SOLID -> 0
            DIALOG -> 0xEB000000.toInt()
            SIDE -> 0xE0000000.toInt()
            // 竖屏面板下面是选集等文字，需要更实的底色。
            SHEET -> 0xF5000000.toInt()
            else -> 0x99000000.toInt()
        }
        fill.shader = when {
            style == SOLID -> LinearGradient(
                left, top, right, bottom, if (pressed) SOLID_END else CYAN, SOLID_END, Shader.TileMode.CLAMP,
            )
            style >= DIALOG -> gradient(0x0F, 0x0A)
            selected || pressed -> gradient(0x59, 0x40)
            bright -> gradient(0x33, 0x24)
            else -> gradient(0x1A, 0x0F)
        }
        stroke.shader = if (bright || style >= DIALOG) gradient(0xFF, 0xFF) else gradient(0x66, 0x40)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (style != SOLID) canvas.drawPath(shape, base)
        canvas.drawPath(shape, fill)
        if (style != SOLID) canvas.drawPath(edge, stroke)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private fun Int.withAlpha(alpha: Int) = (this and 0xFFFFFF) or (alpha shl 24)

    internal companion object {
        const val CYAN = 0xFF5BE7FF.toInt()
        const val VIOLET = 0xFFBF5AF2.toInt()
        private const val SOLID_END = 0xFFA3B4FF.toInt()

        // 与 player_attrs.xml 的 neonStyle 对应，DIALOG 起是面板底板，不响应按下和选中。
        private const val LINE = 0
        private const val STRONG = 1
        private const val SOLID = 2
        private const val DIALOG = 3
        private const val SIDE = 4
        private const val SHEET = 5
    }
}
