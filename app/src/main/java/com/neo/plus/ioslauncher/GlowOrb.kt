package com.neo.plus.ioslauncher

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The floating assistant orb as drifting neon smoke with the NEO PLUS logo inside.
 * Blue/violet when idle; takes the colour of what the assistant is doing and swirls faster while busy.
 */
class GlowOrbView(ctx: Context, logoRes: Int) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val logoBmp: Bitmap? = try { BitmapFactory.decodeResource(ctx.resources, logoRes) } catch (e: Exception) { null }
    private var logoShader: BitmapShader? = null
    private val smoke = Array(2) { Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) } }

    private var tint = 0
    private var fast = false
    private var phase = 0f
    private var last = 0L
    private var anim: ValueAnimator? = null

    init { colour() }

    /** A soft puff of radius 1, scaled when drawn. */
    private fun puff(c: Int) = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(Color.argb(175, Color.red(c), Color.green(c), Color.blue(c)), Color.argb(80, Color.red(c), Color.green(c), Color.blue(c)), Color.argb(0, Color.red(c), Color.green(c), Color.blue(c))),
        floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
    )

    private fun colour() {
        smoke[0].shader = puff(if (tint == 0) Color.rgb(40, 140, 255) else tint)
        smoke[1].shader = puff(Color.rgb(170, 70, 255))
    }

    /** [color] 0 = blue/violet; [active] = swirl faster while listening / thinking / speaking. */
    fun setLook(color: Int, active: Boolean) {
        fast = active
        if (color != tint) { tint = color; colour() }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        last = SystemClock.uptimeMillis()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                phase += (now - last).coerceAtMost(100L) / 1000f * (if (fast) 2.2f else 0.8f)
                last = now
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        val b = logoBmp ?: return
        val lr = LOGO_R * d
        val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        sh.setLocalMatrix(Matrix().apply { setScale(2f * lr / b.width, 2f * lr / b.height); postTranslate(w / 2f - lr, h / 2f - lr) })
        logoShader = sh
    }

    private fun drawPuff(c: Canvas, x: Float, y: Float, r: Float, i: Int, alpha: Int) {
        val p = smoke[i % 2]
        p.alpha = alpha.coerceIn(0, 255)
        c.save(); c.translate(x, y); c.scale(r, r); c.drawCircle(0f, 0f, 1f, p); c.restore()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val half = minOf(cx, cy)
        // swirling body
        for (i in 0 until 7) {
            val a = phase * (if (i % 2 == 0) 0.9f else -0.7f) + i * 0.9f
            val dist = half * (0.22f + 0.10f * sin(phase * 1.3f + i))
            drawPuff(c, cx + cos(a) * dist, cy + sin(a) * dist, half * (0.54f + 0.08f * sin(phase + i * 2f)), i, 225)
        }
        // wisps rising and fading
        for (i in 0 until 5) {
            val life = (phase * 0.35f + i / 5f) % 1f
            val x = cx + sin(life * 5f + i * 1.7f) * half * 0.28f
            drawPuff(c, x, cy + half * (0.25f - 0.80f * life), half * (0.22f + 0.20f * life) * (1f - 0.3f * life), i + 1, (230 * sin(life * PI.toFloat())).toInt())
        }
        val sh = logoShader
        if (sh != null) {
            logoPaint.shader = sh
            logoPaint.alpha = 225
            c.drawCircle(cx, cy, LOGO_R * d, logoPaint)
        }
    }

    private companion object {
        const val LOGO_R = 17f   // dp
    }
}
