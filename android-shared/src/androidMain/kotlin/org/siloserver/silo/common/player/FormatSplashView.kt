package org.siloserver.silo.common.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import kotlin.math.ceil

/**
 * OmniPlay Media: the format names shown in the top-right corner for a few seconds when
 * a title starts, such as "Dolby VISION | Dolby ATMOS", as an Android TV box
 * does. Plain lettering, not Dolby's or DTS's logo, which need a licence.
 *
 * A plain view, so the Compose players and the OmniPlay Media player share it.
 */
class FormatSplashView(context: Context, private val large: Boolean) : View(context) {

    /** Called when a title's formats appear. */
    var onShown: (String) -> Unit = {}

    private var key: String? = null
    private var items: List<Item> = emptyList()
    private var pending = false
    private var showing = false
    private var done = false

    private val density = resources.displayMetrics.density
    private val namePaint = textPaint(if (large) 30f else 22f, "sans-serif-medium", 0f)
    private val kindPaint = textPaint(if (large) 15f else 11.5f, "sans-serif-medium", 0.22f)
    private val dividerPaint = Paint().apply { color = Color.argb(110, 255, 255, 255) }
    private val gap = (if (large) 26f else 18f) * density
    private val lineGap = (if (large) 5f else 3f) * density

    /** Room for the shadow, which would otherwise be cut at the view's edge. */
    private val edge = 8f * density

    private val start = Runnable {
        pending = false
        if (items.isEmpty()) return@Runnable
        showing = true
        key?.let(onShown)
        animate().alpha(1f).setDuration(FADE_IN_MS).setListener(null).start()
        postDelayed(hide, FADE_IN_MS + HOLD_MS)
    }

    private val hide = Runnable {
        animate().alpha(0f).setDuration(FADE_OUT_MS).setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = finish()
        }).start()
    }

    init {
        alpha = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * What is playing now, as [PlaybackFormatBadges] labels. Each [key] shows
     * once. The labels arrive one by one as the decoders start, so the first
     * notable one waits briefly for the rest, and a later one joins it.
     */
    fun offer(key: String, labels: List<String>) {
        if (key != this.key) {
            stop()
            this.key = key
            done = false
        }
        if (done) return
        val next = labels.mapNotNull(::item)
        if (next.isEmpty() || next == items) return
        items = next
        requestLayout()
        invalidate()
        if (!showing && !pending) {
            pending = true
            postDelayed(start, SETTLE_MS)
        }
    }

    /** Takes the formats off the screen; the same title won't show them again. */
    fun dismiss() {
        stop()
        done = true
    }

    private fun finish() {
        showing = false
        done = true
    }

    private fun stop() {
        removeCallbacks(start)
        removeCallbacks(hide)
        animate().setListener(null).cancel()
        alpha = 0f
        pending = false
        showing = false
        items = emptyList()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dismiss()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = items.sumOf { widthOf(it).toDouble() }.toFloat() + gap * 2 * (items.size - 1).coerceAtLeast(0)
        val height = namePaint.fontSpacing + lineGap + kindPaint.fontSpacing
        setMeasuredDimension(
            resolveSize(ceil(width + edge * 2).toInt(), widthMeasureSpec),
            resolveSize(ceil(height + edge * 2).toInt(), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        var x = edge
        val nameBase = edge - namePaint.ascent()
        val kindBase = edge + namePaint.fontSpacing + lineGap - kindPaint.ascent()
        items.forEachIndexed { i, item ->
            if (i > 0) {
                canvas.drawRect(x + gap - density / 2, edge + lineGap, x + gap + density / 2, height - edge - lineGap, dividerPaint)
                x += gap * 2
            }
            val centre = x + widthOf(item) / 2
            canvas.drawText(item.name, centre, nameBase, namePaint)
            canvas.drawText(item.kind, centre, kindBase, kindPaint)
            x += widthOf(item)
        }
    }

    private fun widthOf(item: Item) = maxOf(namePaint.measureText(item.name), kindPaint.measureText(item.kind))

    private fun textPaint(sizeDp: Float, family: String, spacing: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sizeDp * density
        textAlign = Paint.Align.CENTER
        letterSpacing = spacing
        typeface = Typeface.create(family, Typeface.NORMAL)
        // Readable over a bright picture.
        setShadowLayer(6f * density, 0f, density, Color.argb(200, 0, 0, 0))
    }

    private data class Item(val name: String, val kind: String)

    /** Only the formats worth announcing; AAC or 1080p stay on the controls. */
    private fun item(label: String): Item? = when (label) {
        "Dolby Vision" -> Item("Dolby", "VISION")
        "Dolby Atmos" -> Item("Dolby", "ATMOS")
        "HDR10+", "HDR10" -> Item(label, "VIDEO")
        "DTS:X" -> Item(label, "AUDIO")
        else -> null
    }

    private companion object {
        const val SETTLE_MS = 900L
        const val FADE_IN_MS = 400L
        const val HOLD_MS = 4_500L
        const val FADE_OUT_MS = 700L
    }
}
