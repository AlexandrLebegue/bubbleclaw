package dev.bubbleclaw

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.max
import kotlin.math.min

/**
 * Reaction-style action bar shown on a long press on the bubble: a pill whose emoji pop
 * in one after the other with an overshoot, the item under the finger grows and lifts
 * with its label above it, and releasing picks it. Drawn entirely on a Canvas inside a
 * non-touchable overlay window; the bubble keeps the touch stream and forwards the
 * pointer through [pointerAt] / [highlight].
 */
class ReactionBarView(context: Context, val items: List<Item>) : View(context) {

    data class Item(val id: Int, val emoji: String, val label: String)

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    // Geometry (px).
    private val slot = dp(52f)
    private val itemSize = dp(44f)
    private val pad = dp(8f)
    private val marginH = dp(14f)
    private val pillHeight = dp(60f)
    private val labelSpace = dp(58f)
    private val shadowSpace = dp(10f)

    val desiredWidth: Int = (marginH * 2 + pad * 2 + slot * items.size).toInt()
    val desiredHeight: Int = (labelSpace + pillHeight + shadowSpace).toInt()

    /** Pill bounds inside the view, used to place the window next to the bubble. */
    val pillTop: Float get() = labelSpace
    val pillBottom: Float get() = labelSpace + pillHeight

    /** Index of the item picked when the finger is released, -1 for none. */
    var highlighted: Int = -1
        private set

    private val hover = FloatArray(items.size)
    private val overshoot = OvershootInterpolator(2.4f)
    private var startTime = 0L
    private var dismissStart = 0L
    private var dismissPicked = -1
    private var onDismissed: (() -> Unit)? = null
    private var running = false

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.chat_panel)
        setShadowLayer(dp(8f), 0f, dp(3f), 0x66000000)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = ContextCompat.getColor(context, R.color.chat_panel_border)
    }
    private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.panel_high)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = ContextCompat.getColor(context, R.color.coral)
    }
    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = dp(12f)
        color = ContextCompat.getColor(context, R.color.text_primary)
    }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6141013.toInt() }
    private val pillRect = RectF()
    private val chipRect = RectF()
    private val location = IntArray(2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(desiredWidth, desiredHeight)
    }

    // Frame loop driven by postInvalidateOnAnimation and wall-clock time, so the bar still
    // animates when the system animator duration scale is 0.
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startTime = System.currentTimeMillis()
        running = true
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    fun highlight(index: Int) {
        highlighted = if (index in items.indices) index else -1
    }

    /**
     * Maps a raw screen position to an item index. Positions over the bubble map to
     * [defaultIndex] so a release without moving picks the default action; positions
     * far from the bar return -1 (release cancels).
     */
    fun pointerAt(rawX: Float, rawY: Float, bubble: Rect, defaultIndex: Int): Int {
        val slop = dp(14f).toInt()
        if (rawX >= bubble.left - slop && rawX <= bubble.right + slop &&
            rawY >= bubble.top - slop && rawY <= bubble.bottom + slop
        ) {
            return defaultIndex
        }
        getLocationOnScreen(location)
        val x = rawX - location[0]
        val y = rawY - location[1]
        val top = labelSpace - dp(36f)
        val bottom = labelSpace + pillHeight + dp(44f)
        val left = marginH - dp(20f)
        val right = width - marginH + dp(20f)
        if (y < top || y > bottom || x < left || x > right) return -1
        return ((x - marginH - pad) / slot).toInt().coerceIn(0, items.size - 1)
    }

    /** Plays the exit animation (picked item pops, others shrink) then calls [done]. */
    fun dismiss(done: () -> Unit) {
        if (dismissStart != 0L) return
        dismissPicked = highlighted
        dismissStart = System.currentTimeMillis()
        onDismissed = done
    }

    /** Advances hover easing and schedules the next frame or the end of the dismissal. */
    private fun tick() {
        for (i in hover.indices) {
            val target = if (i == highlighted) 1f else 0f
            hover[i] += (target - hover[i]) * 0.32f
        }
        if (!running) return
        if (dismissStart != 0L && System.currentTimeMillis() - dismissStart >= DISMISS_MS) {
            running = false
            val done = onDismissed
            onDismissed = null
            // Never remove the window from inside a draw pass.
            post { done?.invoke() }
            return
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        tick()
        val now = System.currentTimeMillis()
        val elapsed = (now - startTime).toFloat()
        val dismiss = if (dismissStart == 0L) 0f else ((now - dismissStart) / DISMISS_MS.toFloat()).coerceIn(0f, 1f)

        // Pill: fades and widens in, fades out on dismiss.
        val pillIn = (elapsed / PILL_IN_MS).coerceIn(0f, 1f)
        val pillAlpha = pillIn * (1f - dismiss)
        if (pillAlpha <= 0f) return
        val fullWidth = width - marginH * 2
        val pillWidth = fullWidth * (0.55f + 0.45f * decelerate(pillIn))
        val cx = width / 2f
        pillRect.set(cx - pillWidth / 2f, labelSpace, cx + pillWidth / 2f, labelSpace + pillHeight)
        pillPaint.alpha = (255 * pillAlpha).toInt()
        borderPaint.alpha = (80 * pillAlpha).toInt()
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, pillPaint)
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, borderPaint)

        val anyHover = hover.maxOrNull() ?: 0f
        val restY = labelSpace + pillHeight / 2f
        // Draw non-highlighted items first so the grown one sits on top.
        val order = items.indices.sortedBy { hover[it] }
        for (i in order) {
            val local = ((elapsed - ITEM_DELAY_MS - i * STAGGER_MS) / ITEM_IN_MS).coerceIn(0f, 1f)
            if (local <= 0f) continue
            var scale = overshoot.getInterpolation(local)
            scale *= 1f + 0.5f * hover[i] - 0.12f * anyHover * (1f - hover[i])
            var alpha = min(1f, local * 2f)
            if (dismiss > 0f) {
                if (i == dismissPicked) {
                    scale *= 1f + 0.35f * dismiss
                    alpha *= 1f - dismiss * dismiss
                } else {
                    scale *= 1f - dismiss
                    alpha *= 1f - dismiss
                }
            }
            if (scale <= 0.01f || alpha <= 0f) continue
            val x = marginH + pad + slot * i + slot / 2f
            val y = restY + (1f - local) * dp(18f) - hover[i] * dp(20f)
            val radius = itemSize / 2f * scale
            itemPaint.alpha = (255 * alpha).toInt()
            canvas.drawCircle(x, y, radius, itemPaint)
            if (hover[i] > 0.05f) {
                ringPaint.alpha = (255 * alpha * hover[i]).toInt()
                canvas.drawCircle(x, y, radius, ringPaint)
            }
            emojiPaint.textSize = itemSize * 0.56f * scale
            emojiPaint.alpha = (255 * alpha).toInt()
            val metrics = emojiPaint.fontMetrics
            canvas.drawText(items[i].emoji, x, y - (metrics.ascent + metrics.descent) / 2f, emojiPaint)

            if (hover[i] > 0.4f && dismiss == 0f) {
                drawLabel(canvas, items[i].label, x, y - radius - dp(8f), (hover[i] - 0.4f) / 0.6f)
            }
        }
    }

    private fun drawLabel(canvas: Canvas, text: String, centerX: Float, bottom: Float, alpha: Float) {
        val textWidth = labelPaint.measureText(text)
        val halfW = textWidth / 2f + dp(9f)
        val left = max(dp(2f), min(centerX - halfW, width - dp(2f) - halfW * 2))
        val chipHeight = dp(24f)
        chipRect.set(left, bottom - chipHeight, left + halfW * 2, bottom)
        chipPaint.alpha = (230 * alpha).toInt()
        labelPaint.alpha = (255 * alpha).toInt()
        canvas.drawRoundRect(chipRect, chipHeight / 2f, chipHeight / 2f, chipPaint)
        val metrics = labelPaint.fontMetrics
        canvas.drawText(text, chipRect.centerX(), chipRect.centerY() - (metrics.ascent + metrics.descent) / 2f, labelPaint)
    }

    private fun decelerate(t: Float) = 1f - (1f - t) * (1f - t)

    private companion object {
        const val PILL_IN_MS = 160f
        const val ITEM_DELAY_MS = 40f
        const val STAGGER_MS = 45f
        const val ITEM_IN_MS = 300f
        const val DISMISS_MS = 170L
    }
}
