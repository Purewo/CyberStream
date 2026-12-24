package com.purewo.cyberstream.player

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** 选集区的切角边框，填充和描边都是从 [start] 到 [end] 的斜向渐变，与详情页的选集样式一致。 */
internal class NeonDrawable(
    private val start: Int, private val end: Int, private val selected: Boolean, private val density: Float, private val cut: Float = 8f,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * if (selected) 1.5f else 1f
    }
    private val path = Path()
    private var pressed = false

    override fun onBoundsChange(bounds: Rect) = rebuild()

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val now = android.R.attr.state_pressed in state
        if (now == pressed) return false
        pressed = now
        rebuild()
        return true
    }

    private fun rebuild() {
        val inset = stroke.strokeWidth / 2
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        val corner = cut * density
        path.rewind()
        path.moveTo(left, top)
        path.lineTo(right - corner, top)
        path.lineTo(right, top + corner)
        path.lineTo(right, bottom)
        path.lineTo(left + corner, bottom)
        path.lineTo(left, bottom - corner)
        path.close()
        fun gradient(from: Int, to: Int) =
            LinearGradient(left, top, right, bottom, start.withAlpha(from), end.withAlpha(to), Shader.TileMode.CLAMP)
        fill.shader = if (selected || pressed) gradient(0x59, 0x40) else gradient(0x1A, 0x0F)
        stroke.shader = if (selected) gradient(0xFF, 0xFF) else gradient(0x66, 0x40)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private fun Int.withAlpha(alpha: Int) = (this and 0xFFFFFF) or (alpha shl 24)
}
