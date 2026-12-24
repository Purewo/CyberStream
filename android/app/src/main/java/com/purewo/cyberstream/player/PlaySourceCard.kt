package com.purewo.cyberstream.player

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.purewo.cyberstream.R
import com.purewo.cyberstream.playback.PlaySource
import com.purewo.cyberstream.playback.SourceSpec
import com.purewo.cyberstream.playback.SpecType

private const val ONLINE = 0xFF00F3FF.toInt()
private const val LOCAL = 0xFF34D399.toInt()

/** 色相与网页端播放器的片源卡一致，紫色提亮以保证小字号可读。 */
internal val SpecType.color: Int
    get() = when (this) {
        SpecType.Resolution, SpecType.Source -> 0xFF00F3FF.toInt()
        SpecType.DynamicRange -> 0xFFF5F00B.toInt()
        SpecType.DolbyAudio -> 0xFFD966FF.toInt()
        SpecType.Audio, SpecType.Other -> 0xFFC4CAD4.toInt()
    }

internal fun specBackground(type: SpecType, radius: Float, strokeWidth: Int) = GradientDrawable().apply {
    val rgb = type.color and 0xFFFFFF
    val soft = type == SpecType.Audio || type == SpecType.Other
    setColor(rgb or 0x1A000000)
    setStroke(strokeWidth, rgb or if (soft) 0x33000000 else 0x73000000)
    cornerRadius = radius
}

/** 播放源面板的一张卡片。选中状态由 isSelected 传给各子视图，颜色在资源文件中定义。 */
internal fun playSourceCard(inflater: LayoutInflater, parent: ViewGroup, source: PlaySource): View {
    val card = inflater.inflate(R.layout.player_source_card, parent, false)
    val density = card.resources.displayMetrics.density
    card.findViewById<TextView>(R.id.source_label).apply {
        text = source.label
        background = GradientDrawable().apply {
            setColor(if (source.local) LOCAL else ONLINE)
            cornerRadius = 4 * density
        }
    }
    card.findViewById<View>(R.id.source_playing).visibility = if (source.selected) View.VISIBLE else View.GONE
    card.findViewById<TextView>(R.id.source_title).text = source.title
    val specs = card.findViewById<ViewGroup>(R.id.source_specs)
    source.specs.forEachIndexed { index, spec -> specs.addView(specChip(card.context, spec, density), index) }
    card.findViewById<TextView>(R.id.source_size).apply {
        text = source.size
        visibility = if (source.size == null) View.GONE else View.VISIBLE
    }
    if (source.specs.isEmpty() && source.size == null) specs.visibility = View.GONE
    card.isSelected = source.selected
    card.contentDescription = (listOf(source.label, source.title) + source.specs.map { it.text } +
        listOfNotNull(source.size, "播放中".takeIf { source.selected })).joinToString("，")
    return card
}

private fun specChip(context: Context, spec: SourceSpec, density: Float) = TextView(context).apply {
    text = spec.text
    textSize = 10.5f
    maxLines = 1
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setTextColor(spec.type.color)
    setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
    background = specBackground(spec.type, 4 * density, density.toInt().coerceAtLeast(1))
}

/** 自动换行的规格胶囊。文件大小固定在末尾并靠右对齐。 */
class SpecFlowLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private val gap = (6 * resources.displayMetrics.density).toInt()

    private fun rows(width: Int): List<List<View>> {
        val rows = mutableListOf<MutableList<View>>()
        var used = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index).takeIf { it.visibility != View.GONE } ?: continue
            if (rows.isEmpty() || used + gap + child.measuredWidth > width) {
                rows += mutableListOf(child)
                used = child.measuredWidth
            } else {
                rows.last() += child
                used += gap + child.measuredWidth
            }
        }
        return rows
    }

    private fun List<View>.height() = maxOf { it.measuredHeight }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val childWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST)
        val childHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (index in 0 until childCount) getChildAt(index).measure(childWidth, childHeight)
        val rows = rows(width)
        val height = rows.sumOf { it.height() } + gap * (rows.size - 1).coerceAtLeast(0)
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        var y = 0
        rows(width).forEach { row ->
            val height = row.height()
            var x = 0
            row.forEach { child ->
                val start = if (child.id == R.id.source_size) width - child.measuredWidth else x
                val offset = y + (height - child.measuredHeight) / 2
                child.layout(start, offset, start + child.measuredWidth, offset + child.measuredHeight)
                x += child.measuredWidth + gap
            }
            y += height + gap
        }
    }
}
