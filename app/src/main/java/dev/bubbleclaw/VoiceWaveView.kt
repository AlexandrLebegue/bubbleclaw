package dev.bubbleclaw

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Glowing aurora of layered waves at the bottom of the voice screen.
 *
 * - Listening: warm coral/orange/pink waves whose height follows the microphone level.
 * - Thinking: a low violet/coral glow with a bump travelling left and right.
 * - Speaking: cool violet/blue/pink waves following the loudness of the answer being
 *   played ([outputLevel]).
 * - Idle: a calm, slowly breathing coral glow.
 *
 * Palettes cross-fade between states; everything is driven by wall-clock time and
 * postInvalidateOnAnimation (works with system animations disabled) and only runs while
 * the view is attached and visible. A blur RenderEffect softens the waves on Android 12+.
 */
class VoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { Idle, Listening, Thinking, Speaking }

    var mode: Mode = Mode.Idle
        set(value) {
            if (field == value) return
            field = value
            startPaletteFade(paletteFor(value))
        }

    /** Microphone level 0..1, pushed by the recorder about 20 times per second. */
    var inputLevel: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    /** Pulled every frame while speaking: loudness of the audio being heard. */
    var outputLevel: (() -> Float)? = null

    private val density = resources.displayMetrics.density
    private val startTime = System.currentTimeMillis()
    private var appearStart = 0L
    private var exitStart = 0L
    private var running = false

    private var level = 0f
    private var energy = 0f

    private val colors = paletteFor(Mode.Idle).copyOf()
    private var fadeFrom = colors.copyOf()
    private var fadeTo = colors.copyOf()
    private var fadeStart = 0L

    private val path = Path()
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        if (Build.VERSION.SDK_INT >= 29) blendMode = BlendMode.SCREEN
    }

    /** Per layer: frequency 1, speed 1, frequency 2, speed 2, phase, height share, alpha. */
    private val layers = arrayOf(
        floatArrayOf(0.9f, 0.11f, 1.7f, 0.07f, 0.0f, 1.00f, 0.42f),
        floatArrayOf(1.3f, -0.15f, 2.3f, 0.10f, 0.3f, 0.82f, 0.50f),
        floatArrayOf(1.7f, 0.19f, 0.8f, -0.12f, 0.6f, 0.64f, 0.58f),
        floatArrayOf(2.2f, -0.23f, 1.2f, 0.16f, 0.9f, 0.46f, 0.66f)
    )

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (Build.VERSION.SDK_INT >= 31) {
            val radius = 18f * density
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
        }
    }

    /** Lowers the glow and calls [done] once it has sunk (close animation). */
    fun exit(done: () -> Unit) {
        if (exitStart != 0L) return
        exitStart = System.currentTimeMillis()
        postDelayed(done, EXIT_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        appearStart = System.currentTimeMillis()
        running = true
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        val wasRunning = running
        running = isVisible && isAttachedToWindow
        if (running && !wasRunning) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = System.currentTimeMillis()
        val t = (now - startTime) / 1000f
        updateColors(now)

        // Level: fast attack, slower release, like a VU meter.
        val targetLevel = when (mode) {
            Mode.Listening -> inputLevel
            Mode.Speaking -> (outputLevel?.invoke() ?: 0f).coerceIn(0f, 1f)
            else -> 0f
        }
        level += (targetLevel - level) * if (targetLevel > level) 0.45f else 0.12f
        val targetEnergy = when (mode) {
            Mode.Idle -> 0.20f + 0.04f * sin(t * 1.3f)
            Mode.Listening -> 0.30f + 0.70f * level
            Mode.Thinking -> 0.32f + 0.05f * sin(t * 3.1f)
            Mode.Speaking -> 0.32f + 0.68f * level
        }
        energy += (targetEnergy - energy) * 0.14f

        val appear = easeOut(((now - appearStart) / APPEAR_MS.toFloat()).coerceIn(0f, 1f))
        val exit = if (exitStart == 0L) 0f else ((now - exitStart) / EXIT_MS.toFloat()).coerceIn(0f, 1f)
        val presence = appear * (1f - easeOut(exit))
        val maxHeight = h * 0.78f * presence
        val speed = when (mode) {
            Mode.Listening, Mode.Speaking -> 1f + level * 1.4f
            Mode.Thinking -> 1.6f
            Mode.Idle -> 0.6f
        }
        val travel = 0.5f + 0.42f * sin(t * 1.7f)

        for ((index, layer) in layers.withIndex()) {
            val base = maxHeight * layer[5] * energy
            val amp = maxHeight * (0.06f + 0.20f * level) * layer[5]
            path.reset()
            path.moveTo(0f, h)
            var minY = h
            var x = 0f
            val step = 6f * density
            while (true) {
                val n = x / w
                var shape = 0.72f + 0.28f * sin(PI.toFloat() * n)
                if (mode == Mode.Thinking) {
                    val d = (n - travel) / 0.24f
                    shape *= 0.45f + 0.9f * exp(-d * d)
                }
                val wave = 0.62f * sin(2f * PI.toFloat() * (n * layer[0] + t * layer[1] * speed + layer[4])) +
                    0.38f * sin(2f * PI.toFloat() * (n * layer[2] + t * layer[3] * speed + layer[4] * 1.7f))
                val y = h - base * shape - amp * wave
                if (y < minY) minY = y
                path.lineTo(x, y)
                if (x >= w) break
                x = minOf(w, x + step)
            }
            path.lineTo(w, h)
            path.close()
            paint.shader = layerShader(index, w, h, minY, t)
            paint.alpha = (255 * layer[6] * if (mode == Mode.Idle) 0.75f else 1f).toInt()
            canvas.drawPath(path, paint)
        }

        if (running) postInvalidateOnAnimation()
    }

    /** Horizontal flowing gradient, faded from the crest (soft) to the bottom (bright). */
    private fun layerShader(index: Int, w: Float, h: Float, top: Float, t: Float): Shader {
        val shifted = IntArray(colors.size) { colors[(it + index) % colors.size] }
        val horizontal = LinearGradient(0f, 0f, w, 0f, shifted, null, Shader.TileMode.MIRROR)
        matrix.setTranslate(w * ((t * 0.08f * (index + 1)) % 2f), 0f)
        horizontal.setLocalMatrix(matrix)
        val vertical = LinearGradient(
            0f, top, 0f, h,
            intArrayOf(0x33000000, 0xE6000000.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        return ComposeShader(horizontal, vertical, PorterDuff.Mode.DST_IN)
    }

    private fun startPaletteFade(target: IntArray) {
        fadeFrom = colors.copyOf()
        fadeTo = target
        fadeStart = System.currentTimeMillis()
    }

    private fun updateColors(now: Long) {
        if (fadeStart == 0L) return
        val f = ((now - fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f)
        for (i in colors.indices) colors[i] = blend(fadeFrom[i], fadeTo[i], f)
        if (f >= 1f) fadeStart = 0L
    }

    private fun blend(a: Int, b: Int, f: Float): Int {
        fun ch(shift: Int) = ((a shr shift and 0xFF) + ((b shr shift and 0xFF) - (a shr shift and 0xFF)) * f).toInt()
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun easeOut(f: Float) = 1f - (1f - f) * (1f - f) * (1f - f)

    private companion object {
        const val APPEAR_MS = 650L
        const val EXIT_MS = 260L
        const val FADE_MS = 450L

        fun paletteFor(mode: Mode): IntArray = when (mode) {
            // Warm: the user is talking.
            Mode.Listening -> intArrayOf(0xFFFF5A4E.toInt(), 0xFFFF9A3C.toInt(), 0xFFFF4F9A.toInt(), 0xFFFFC15E.toInt())
            // Mixed: the agent is thinking.
            Mode.Thinking -> intArrayOf(0xFF8B5CF6.toInt(), 0xFFFF5A4E.toInt(), 0xFF4F8BFF.toInt(), 0xFFFF4F9A.toInt())
            // Cool: the agent is talking.
            Mode.Speaking -> intArrayOf(0xFF7C5CFF.toInt(), 0xFF4F8BFF.toInt(), 0xFFFF4F9A.toInt(), 0xFFB26BFF.toInt())
            Mode.Idle -> intArrayOf(0xFFFF5A4E.toInt(), 0xFFFF8A7A.toInt(), 0xFFC73F36.toInt(), 0xFFFF7A59.toInt())
        }
    }
}
