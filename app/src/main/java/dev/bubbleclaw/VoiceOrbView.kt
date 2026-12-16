package dev.bubbleclaw

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.min
import kotlin.math.sin

/**
 * Big round microphone button of the voice screen, drawn on a Canvas: coral disc, a mic
 * (or stop square while listening), halo rings that follow the input level, a breathing
 * halo while speaking and a rotating arc while thinking. Animates only when visible.
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { Idle, Listening, Busy, Speaking }

    var mode: Mode = Mode.Idle
        set(value) {
            if (field == value) return
            field = value
            if (value != Mode.Listening) targetLevel = 0f
            updateAnimator()
            invalidate()
        }

    private var targetLevel = 0f
    private var level = 0f
    private var phase = 0f

    private val coral = ContextCompat.getColor(context, R.color.coral)
    private val coralLight = ContextCompat.getColor(context, R.color.coral_light)
    private val ink = ContextCompat.getColor(context, R.color.ink)
    private val panelHigh = ContextCompat.getColor(context, R.color.panel_high)

    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = coralLight
    }
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
    private val arcRect = RectF()
    private val stopRect = RectF()
    private val mic: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_mic)?.mutate()

    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
    }

    /** Input level 0..1 while listening, smoothed on screen. */
    fun setLevel(value: Float) {
        targetLevel = value.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) updateAnimator() else {
            animator?.cancel()
            animator = null
        }
    }

    private fun updateAnimator() {
        val needs = mode != Mode.Idle && isAttachedToWindow
        if (!needs) {
            animator?.cancel()
            animator = null
            level = 0f
            invalidate()
            return
        }
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1800
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                level += (targetLevel - level) * 0.25f
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = min(width, height) / 2f
        val disc = maxRadius * 0.62f

        // Halo rings.
        val wave = (sin(phase * Math.PI * 2).toFloat() + 1f) / 2f
        val halo = when (mode) {
            Mode.Listening -> 0.08f + level * 0.92f
            Mode.Speaking -> 0.35f + wave * 0.45f
            Mode.Busy -> 0.15f + wave * 0.15f
            Mode.Idle -> 0f
        }
        if (halo > 0f) {
            haloPaint.color = coral
            haloPaint.alpha = (60 * (1f - halo * 0.4f)).toInt()
            canvas.drawCircle(cx, cy, disc + (maxRadius - disc) * halo, haloPaint)
            haloPaint.alpha = 70
            canvas.drawCircle(cx, cy, disc + (maxRadius - disc) * halo * 0.55f, haloPaint)
        }

        discPaint.color = if (mode == Mode.Busy) panelHigh else coral
        canvas.drawCircle(cx, cy, disc, discPaint)

        if (mode == Mode.Busy) {
            arcPaint.strokeWidth = disc * 0.08f
            val inset = arcPaint.strokeWidth
            arcRect.set(cx - disc + inset, cy - disc + inset, cx + disc - inset, cy + disc - inset)
            canvas.drawArc(arcRect, phase * 720f, 80f, false, arcPaint)
        }

        if (mode == Mode.Listening) {
            val half = disc * 0.26f
            stopRect.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawRoundRect(stopRect, half * 0.25f, half * 0.25f, stopPaint)
        } else {
            mic?.let {
                val size = (disc * 0.9f).toInt()
                val left = (cx - size / 2f).toInt()
                val top = (cy - size / 2f).toInt()
                it.setBounds(left, top, left + size, top + size)
                it.setTint(if (mode == Mode.Busy) coralLight else ink)
                it.draw(canvas)
            }
        }
    }
}
