package com.neo.plus.ioslauncher

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/** What the assistant is doing right now, in plain words. Feeds the live HUD and the dashboard's intelligence feed. */
object HudState {
    val history = mutableStateListOf<String>()
    @Volatile var lastAt = 0L
    @Volatile var current = ""
    private val main = Handler(Looper.getMainLooper())

    fun event(ctx: Context, text: String) {
        val t = text.trim().replace('\n', ' ').take(90)
        if (t.isEmpty()) return
        current = t
        lastAt = System.currentTimeMillis()
        main.post { history.add(t); while (history.size > 30) history.removeAt(0) }
        HudOverlay.start(ctx)
    }

    /** "ui_tap {label: Search}" -> "Tapping Search" style sentence for any action. */
    fun describe(name: String, a: JSONObject): String {
        val detail = listOf("app", "to", "label", "describe", "text", "query", "url", "site", "goal", "title")
            .map { a.optString(it).trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(50)
        val verb = when (name) {
            "open_app" -> "Opening"; "call" -> "Calling"; "message", "whatsapp", "messenger" -> "Messaging"
            "open_url" -> "Opening address"; "ui_tap", "ui_tap_visual" -> "Tapping"; "ui_type" -> "Typing"
            "ui_search" -> "Searching"; "ui_scroll" -> "Scrolling"; "ui_back" -> "Going back"
            "web_task" -> "Website task"; "web_batch" -> "Website batch"; "app_task" -> "App task"
            "web_search" -> "Searching the web"; "settings" -> "Opening settings"
            else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
        return if (detail.isEmpty()) verb else "$verb: $detail"
    }
}

/**
 * Iron Man Jarvis-style heads-up display drawn over the screen while the assistant works or opens things:
 * clock, system diagnostics, enlarged centered gold/cyan telemetry rings with live internal operations,
 * and a live terminal read-out of real steps.
 */
object HudOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var view: NeoHudView? = null
    private var wm: WindowManager? = null
    private var ticking = false
    private var idleSince = 0L

    fun enabled(c: Context): Boolean =
        c.applicationContext.getSharedPreferences("neo_assistant", Context.MODE_PRIVATE).getBoolean("hud", true)

    /** Keep the HUD on screen while another app is in front (default on; set "hud_over_apps" to false in "neo_assistant" to hide it there). */
    fun overApps(c: Context): Boolean =
        c.applicationContext.getSharedPreferences("neo_assistant", Context.MODE_PRIVATE).getBoolean("hud_over_apps", true)

    /** True for a moment while a screenshot is taken for the AI: the HUD draws nothing then so the AI sees the real screen. */
    @Volatile var shotHold = false

    fun start(c: Context) {
        if (!enabled(c)) return
        val app = c.applicationContext
        main.post { ctx = app; if (!ticking) { ticking = true; main.post(tick) } }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!ticking) return
            try { sync() } catch (_: Throwable) { }
            main.postDelayed(this, 50)
        }
    }

    private fun busy(): Boolean =
        TaskLog.activeCount() > 0 || TaskService.running() || System.currentTimeMillis() - HudState.lastAt < 5000

    private fun sync() {
        val c = ctx ?: return
        if (!enabled(c)) { remove(); ticking = false; return }
        if (busy()) {
            idleSince = 0L
            val elsewhere = userElsewhere()
            if (elsewhere && !overApps(c) && TaskLog.visible().none { it.active && it.waiting }) { remove(); return }
            if (view == null) add(c)
            val v = view ?: return
            val active = TaskLog.visible().filter { it.active }
            val focused = active.firstOrNull { it.id == TaskLog.focusId } ?: active.lastOrNull()
            val rows = ArrayList<Pair<Int, String>>()
            var title = "NEO PLUS"
            var progress = -1f
            var alert = false
            if (focused != null) {
                title = focused.title.ifBlank { "Working" }.take(48)
                if (focused.total > 0) progress = ((focused.done + focused.failed).toFloat() / focused.total).coerceIn(0f, 1f)
                alert = focused.waiting
                focused.lines.takeLast(6).forEach { l ->
                    rows += (when (l.kind) {
                        TaskLine.Kind.ERROR, TaskLine.Kind.WARN -> 2
                        TaskLine.Kind.OK, TaskLine.Kind.FIX -> 1
                        else -> 0
                    }) to l.text
                }
                if (focused.status.isNotBlank()) rows += 3 to focused.status
            } else {
                HudState.history.takeLast(6).forEach { rows += 0 to it }
                if (TaskService.running()) {
                    title = TaskService.currentLabel().take(48)
                    rows += 3 to "ACTIVE PROCESS"
                }
            }
            val otherTasks = active.filter { it.id != focused?.id }.map { task ->
                HudTaskSnapshot(
                    title = task.title.ifBlank { "Task " + task.id }.take(42),
                    status = task.status.ifBlank { if (task.waiting) "Waiting for you" else "Working" }.take(34),
                    progress = if (task.total > 0) ((task.done + task.failed).toFloat() / task.total).coerceIn(0f, 1f) else -1f,
                    waiting = task.waiting
                )
            }
            v.update(title, rows, progress, alert, elsewhere, if (elsewhere) appLabel(c) else "", otherTasks)
        } else {
            if (idleSince == 0L) idleSince = SystemClock.uptimeMillis()
            if (SystemClock.uptimeMillis() - idleSince > 1200) {
                remove(); ticking = false; main.removeCallbacks(tick)
            }
        }
    }

    private var fgPkg: String? = null
    private val labels = HashMap<String, String>()

    /** Name of the app that is in front, as the user knows it ("WhatsApp"). */
    private fun appLabel(c: Context): String {
        val pkg = fgPkg ?: return ""
        return labels.getOrPut(pkg) {
            try { val pm = c.packageManager; pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }
            catch (_: Throwable) { pkg.substringAfterLast('.') }
        }
    }

    private var fgCheckedAt = 0L
    private var awaySince = 0L
    private var away = false

    private fun userElsewhere(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - fgCheckedAt < 400) return away
        fgCheckedAt = now
        val pkg = try { Verify.fg() } catch (_: Throwable) { null }
        fgPkg = pkg
        val other = pkg != null && pkg != ctx?.packageName && pkg != "com.android.systemui" &&
            !pkg.contains("launcher", ignoreCase = true)
        if (other) {
            if (awaySince == 0L) awaySince = now
            away = now - awaySince > 700
        } else {
            awaySince = 0L; away = false
        }
        return away
    }

    private fun add(c: Context) {
        val host = WebTask.overlayHost(c) ?: return
        val v = NeoHudView(c)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, host.second,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        try { host.first.addView(v, lp); view = v; wm = host.first } catch (_: Throwable) { view = null }
    }

    private fun remove() {
        val v = view ?: return
        try { wm?.removeView(v) } catch (_: Throwable) { }
        view = null
    }
}

/**
 * Jarvis HUD canvas, laid out like the reference screenshot:
 * - big thin clock with seconds + date, SYSTEM DIAGNOSTICS box, LOCATION / NETWORK lines
 * - large gold/cyan telemetry ring with a visor (helmet icon, live step text, battery + temperature dials, globe)
 * - terminal read-out: "> REAL STEP... COMPLETE", the newest line "... ACTIVE" or "[62%]", blinking cursor block
 * Everything shown is real: steps come from the task log / HudState, the front app from the accessibility service.
 * While another app is in front ([elsewhere]) the dark veil is much lighter so that app stays visible underneath.
 */
private data class HudTaskSnapshot(val title: String, val status: String, val progress: Float, val waiting: Boolean)

/** Responsive three-part HUD: live activity, animated NEO PLUS core, and real parallel-task progress. */
private class NeoHudView(c: Context) : View(c) {
    private val d = c.resources.displayMetrics.density
    private var u = d
    private val neon = Color.rgb(0, 255, 151)
    private val soft = Color.rgb(77, 255, 180)
    private val line = Color.rgb(20, 112, 79)
    private val white = Color.rgb(238, 248, 244)
    private val muted = Color.rgb(150, 178, 166)
    private val red = Color.rgb(255, 86, 105)
    private val amber = Color.rgb(255, 194, 72)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
    private val clock = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
    private val rect = RectF()
    private val logo = Path()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private val born = SystemClock.uptimeMillis()

    private var title = "NEO PLUS"
    private var rows: List<Pair<Int, String>> = emptyList()
    private var progress = -1f
    private var alert = false
    private var elsewhere = false
    private var appLabel = ""
    private var others: List<HudTaskSnapshot> = emptyList()
    private var battery = 0.85f
    private var online = true
    private var lastTelemetry = 0L
    private var fadeNow = 255

    fun update(t: String, r: List<Pair<Int, String>>, prog: Float, al: Boolean, away: Boolean, app: String, tasks: List<HudTaskSnapshot>) {
        title = t
        rows = r
        progress = prog
        alert = al
        elsewhere = away
        appLabel = app
        others = tasks
        invalidate()
    }

    @Suppress("DEPRECATION")
    private fun telemetry() {
        val now = SystemClock.uptimeMillis()
        if (now - lastTelemetry < 2000L) return
        lastTelemetry = now
        try {
            val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i != null) battery = (i.getIntExtra(BatteryManager.EXTRA_LEVEL, 85).toFloat() /
                i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)).coerceIn(0f, 1f)
        } catch (_: Throwable) { }
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            online = cm.activeNetworkInfo?.isConnected ?: true
        } catch (_: Throwable) { }
    }

    private fun color(c: Int, a: Int = fadeNow): Int =
        Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    @Suppress("DEPRECATION")
    private fun inset() = if (Build.VERSION.SDK_INT >= 23) (rootWindowInsets?.systemWindowInsetTop ?: 0).toFloat() else 0f

    override fun onDraw(c: Canvas) {
        if (HudOverlay.shotHold) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        u = (minOf(w, h) / 412f).coerceIn(0.68f, 1.45f)
        telemetry()
        val age = SystemClock.uptimeMillis() - born
        val t = age / 1000f
        fadeNow = ((age / 300f).coerceIn(0f, 1f) * 255).toInt()

        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, 0f, 0f, h,
            intArrayOf(Color.argb(18, 0, 15, 9), Color.argb(if (elsewhere) 20 else 42, 0, 22, 13), Color.argb(48, 0, 12, 7)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        header(c, w)
        if (w / h > 1.05f) landscape(c, w, h, t) else portrait(c, w, h, t)
    }

    private fun header(c: Canvas, w: Float) {
        val y = inset() + 27f * u
        clock.textSize = 25f * u
        clock.color = color(neon)
        c.drawText(timeFmt.format(Date()), 18f * u, y, clock)
        tp.textSize = 10f * u
        tp.color = color(muted)
        c.drawText(dateFmt.format(Date()), 19f * u, y + 16f * u, tp)
        tp.textAlign = Paint.Align.RIGHT
        tp.textSize = 11f * u
        tp.color = color(if (online) soft else red)
        c.drawText(if (online) "NEO ONLINE" else "OFFLINE", w - 18f * u, y - 2f * u, tp)
        tp.textSize = 10f * u
        tp.color = color(white)
        c.drawText("${(battery * 100).toInt()}% BATTERY", w - 18f * u, y + 16f * u, tp)
        tp.textAlign = Paint.Align.LEFT
    }

    private fun portrait(c: Canvas, w: Float, h: Float, t: Float) {
        val cx = w / 2f
        val cy = h * 0.245f
        val r = minOf(w * 0.225f, h * 0.105f).coerceAtLeast(58f * u)
        core(c, cx, cy, r, t)
        tp.textAlign = Paint.Align.CENTER
        tp.textSize = 12f * u
        tp.color = color(white)
        c.drawText("NEO PLUS", cx, cy + r + 27f * u, tp)
        tp.textSize = 8.5f * u
        tp.color = color(muted)
        c.drawText(if (alert) "ACTION NEEDED" else if (TaskLog.activeCount() > 1) "MULTI-TASKING" else "ASSISTANT ACTIVE", cx, cy + r + 42f * u, tp)
        tp.textAlign = Paint.Align.LEFT

        val x = 15f * u
        val gap = 8f * u
        val panelW = (w - 2f * x - gap) / 2f
        val panelY = h * 0.455f
        val panelH = (h * 0.355f).coerceAtMost(340f * u)
        activity(c, x, panelY, panelW, panelH, 4)
        taskPanel(c, x + panelW + gap, panelY, panelW, panelH, 3)

        tp.textAlign = Paint.Align.CENTER
        tp.textSize = 9.5f * u
        tp.color = color(soft)
        c.drawText("VOICE CONTROL  •  SAY  “HEY NEO”", cx, h - 43f * u, tp)
        tp.textAlign = Paint.Align.LEFT
        tp.textSize = 8f * u
        tp.color = color(muted)
        val footer = if (appLabel.isNotBlank()) "IN APP: " + appLabel.uppercase(Locale.getDefault()).take(22) else "MIND. CONNECT. CONTROL."
        c.drawText(footer, 16f * u, h - 17f * u, tp)
    }

    private fun landscape(c: Canvas, w: Float, h: Float, t: Float) {
        val side = 18f * u
        val y = h * 0.22f
        val ph = h * 0.61f
        val lw = w * 0.285f
        val rw = w * 0.265f
        val cx = w * 0.515f
        val cy = h * 0.49f
        val r = minOf(h * 0.265f, w * 0.12f)
        activity(c, side, y, lw, ph, 6)
        taskPanel(c, w - side - rw, y, rw, ph, 5)
        core(c, cx, cy, r, t)
        tp.textAlign = Paint.Align.CENTER
        tp.textSize = 15f * u
        tp.color = color(white)
        c.drawText("NEO PLUS", cx, cy + r + 32f * u, tp)
        tp.textSize = 9f * u
        tp.color = color(soft)
        c.drawText("VOICE CONTROL  •  SAY  “HEY NEO”", cx, h - 24f * u, tp)
        tp.textAlign = Paint.Align.LEFT
    }

    private fun core(c: Canvas, cx: Float, cy: Float, r: Float, t: Float) {
        p.style = Paint.Style.FILL
        p.shader = android.graphics.RadialGradient(cx, cy, r * 1.65f,
            intArrayOf(color(neon, 100), color(neon, 28), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 1.65f, p)
        p.shader = null

        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.4f * u
        p.color = color(line)
        c.drawCircle(cx, cy, r * 1.42f, p)
        p.strokeWidth = 2.5f * u
        p.color = color(neon, 220)
        rect.set(cx - r * 1.2f, cy - r * 1.2f, cx + r * 1.2f, cy + r * 1.2f)
        c.drawArc(rect, t * 32f, 112f, false, p)
        c.drawArc(rect, -t * 23f + 180f, 76f, false, p)
        p.strokeWidth = 1.2f * u
        p.color = color(soft, 145)
        rect.set(cx - r * 0.98f, cy - r * 0.98f, cx + r * 0.98f, cy + r * 0.98f)
        c.drawArc(rect, -t * 54f, 88f, false, p)
        c.drawArc(rect, t * 41f + 145f, 60f, false, p)

        p.style = Paint.Style.FILL
        p.color = color(Color.rgb(0, 22, 15), 225)
        c.drawCircle(cx, cy, r * 0.82f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f * u
        p.color = color(neon, 185)
        c.drawCircle(cx, cy, r * 0.82f, p)

        // A slowly spinning N sits inside counter-rotating green energy rings.
        c.save()
        c.rotate(t * 18f, cx, cy)
        logo.reset()
        logo.moveTo(cx - r * 0.31f, cy - r * 0.36f)
        logo.lineTo(cx - r * 0.31f, cy + r * 0.36f)
        logo.lineTo(cx + r * 0.31f, cy - r * 0.36f)
        logo.lineTo(cx + r * 0.31f, cy + r * 0.36f)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 9f * u
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = color(neon, 235)
        p.setShadowLayer(17f * u, 0f, 0f, color(neon, 220))
        c.drawPath(logo, p)
        p.clearShadowLayer()
        c.restore()
        p.strokeCap = Paint.Cap.BUTT

        p.style = Paint.Style.FILL
        p.color = color(soft)
        c.drawCircle(cx + cos(t * 1.4f) * r * 1.25f, cy + sin(t * 1.4f) * r * 1.25f, 2.3f * u, p)
    }

    private fun frame(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        rect.set(x, y, x + w, y + h)
        p.style = Paint.Style.FILL
        p.color = color(Color.rgb(0, 24, 15), 90)
        c.drawRoundRect(rect, 16f * u, 16f * u, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.1f * u
        p.color = color(line)
        c.drawRoundRect(rect, 16f * u, 16f * u, p)
        p.style = Paint.Style.FILL
    }

    private fun activity(c: Canvas, x: Float, y: Float, w: Float, h: Float, maxRows: Int) {
        frame(c, x, y, w, h)
        tp.textSize = 10f * u
        tp.color = color(soft)
        c.drawText("WHAT'S HAPPENING", x + 10f * u, y + 22f * u, tp)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 0.8f * u
        p.color = color(line)
        c.drawLine(x + 10f * u, y + 31f * u, x + w - 10f * u, y + 31f * u, p)

        val inner = w - 22f * u
        var base = y + 51f * u
        fit(c, title, x + 11f * u, base, 10f * u, inner, white, true)
        base += 17f * u
        if (appLabel.isNotBlank()) {
            fit(c, "IN " + appLabel.uppercase(Locale.getDefault()), x + 11f * u, base, 8f * u, inner, muted)
            base += 14f * u
        }
        val shown = rows.takeLast(maxRows)
        if (shown.isEmpty()) {
            fit(c, HudState.current.ifBlank { "Waiting for activity" }, x + 11f * u, base, 9f * u, inner, muted)
        } else {
            val room = (h - (base - y) - 20f * u).coerceAtLeast(34f * u)
            val step = minOf(34f * u, room / shown.size)
            shown.forEachIndexed { i, pair ->
                val kind = pair.first
                val txt = pair.second
                val yy = base + i * step
                p.style = Paint.Style.FILL
                p.color = color(when (kind) { 2 -> red; 1 -> soft; 3 -> amber; else -> neon })
                c.drawCircle(x + 13f * u, yy - 3f * u, 2.4f * u, p)
                fit(c, txt, x + 21f * u, yy, if (w < 220f * u) 8.2f * u else 10f * u, inner - 10f * u, if (kind == 2) red else white)
            }
        }
        if (alert) {
            tp.textSize = 8f * u
            tp.color = color(amber)
            c.drawText("WAITING FOR YOU", x + 11f * u, y + h - 10f * u, tp)
        } else if (progress in 0f..1f) {
            bar(c, x + 11f * u, y + h - 14f * u, inner, 3f * u, progress)
        }
    }

    private fun taskPanel(c: Canvas, x: Float, y: Float, w: Float, h: Float, maxItems: Int) {
        frame(c, x, y, w, h)
        tp.textSize = 10f * u
        tp.color = color(soft)
        c.drawText("OTHER TASKS", x + 10f * u, y + 22f * u, tp)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 0.8f * u
        p.color = color(line)
        c.drawLine(x + 10f * u, y + 31f * u, x + w - 10f * u, y + 31f * u, p)

        val items = others.take(maxItems)
        if (items.isEmpty()) {
            fit(c, "NO OTHER ACTIVE TASKS", x + 11f * u, y + 57f * u, 8.2f * u, w - 22f * u, muted)
            fit(c, "Ready for another request", x + 11f * u, y + 77f * u, 8f * u, w - 22f * u, muted)
            return
        }
        val itemH = minOf(74f * u, (h - 66f * u) / items.size)
        items.forEachIndexed { i, task ->
            val yy = y + 54f * u + i * itemH
            val inner = w - 22f * u
            fit(c, task.title, x + 11f * u, yy, if (w < 220f * u) 8.4f * u else 10f * u, inner, white, true)
            fit(c, if (task.waiting) "NEEDS YOU" else task.status.uppercase(Locale.getDefault()),
                x + 11f * u, yy + 14f * u, 7.5f * u, inner, if (task.waiting) amber else muted)
            bar(c, x + 11f * u, yy + 24f * u, inner, 4f * u, task.progress)
            if (task.progress in 0f..1f) {
                tp.textAlign = Paint.Align.RIGHT
                tp.textSize = 8f * u
                tp.color = color(white)
                c.drawText("${(task.progress * 100).toInt()}%", x + w - 10f * u, yy + 33f * u, tp)
                tp.textAlign = Paint.Align.LEFT
            }
        }
        if (others.size > items.size) {
            tp.textSize = 7.5f * u
            tp.color = color(muted)
            c.drawText("+ ${others.size - items.size} MORE", x + 11f * u, y + h - 10f * u, tp)
        }
    }

    private fun bar(c: Canvas, x: Float, y: Float, w: Float, h: Float, value: Float) {
        if (w <= 0f || h <= 0f) return
        rect.set(x, y, x + w, y + h)
        p.style = Paint.Style.FILL
        p.color = color(Color.rgb(34, 58, 49), 210)
        c.drawRoundRect(rect, h, h, p)
        val amount = if (value in 0f..1f) w * value else
            w * (0.22f + 0.18f * ((SystemClock.uptimeMillis() / 500L) % 4L).toFloat())
        rect.set(x, y, x + amount.coerceAtMost(w), y + h)
        p.color = color(neon)
        c.drawRoundRect(rect, h, h, p)
    }

    private fun fit(c: Canvas, value: String, x: Float, y: Float, size: Float, max: Float, base: Int, bold: Boolean = false) {
        if (max <= 0f) return
        tp.textAlign = Paint.Align.LEFT
        tp.textSize = size
        tp.typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        tp.color = color(base)
        val s = TextUtils.ellipsize(value, android.text.TextPaint(tp), max, TextUtils.TruncateAt.END).toString()
        c.drawText(s, x, y, tp)
    }
}
