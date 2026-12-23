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

    @Volatile var caption = ""
    @Volatile var captionAt = 0L
    fun caption(text: String) { caption = text.trim(); captionAt = System.currentTimeMillis() }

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
            val rows = ArrayList<Pair<Int, String>>()
            var title = "NEO PLUS"
            var progress = -1f
            var alert = false
            if (active.isNotEmpty()) {
                val f = active.last()
                title = f.title.ifBlank { "Working" }.take(48)
                if (f.total > 0) progress = (f.done.toFloat() / f.total).coerceIn(0f, 1f)
                alert = f.waiting
                f.lines.takeLast(6).forEach { l ->
                    rows += (when (l.kind) {
                        TaskLine.Kind.ERROR, TaskLine.Kind.WARN -> 2
                        TaskLine.Kind.OK, TaskLine.Kind.FIX -> 1
                        else -> 0
                    }) to l.text
                }
                if (f.status.isNotBlank()) rows += 3 to f.status
            } else {
                HudState.history.takeLast(6).forEach { rows += 0 to it }
                if (TaskService.running()) {
                    title = TaskService.currentLabel().take(48)
                    rows += 3 to "ACTIVE PROCESS... STANDBY"
                }
            }
            v.update(title, rows, progress, alert, elsewhere, if (elsewhere) appLabel(c) else "")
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
private class NeoHudView(c: Context) : View(c) {
    private val d = c.resources.displayMetrics.density
    private var u = d
    private val teal = Color.rgb(84, 214, 200)
    private val cyan = Color.rgb(34, 229, 255)
    private val cyanDeep = Color.rgb(10, 110, 145)
    private val gold = Color.rgb(226, 178, 60)
    private val red = Color.rgb(255, 69, 58)
    private val green = Color.rgb(48, 209, 88)
    private val amber = Color.rgb(255, 200, 40)

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val clockP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        letterSpacing = 0.06f
    }
    private val oval = RectF()
    private val clipPath = Path()
    private val panelPath = Path()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val secFmt = SimpleDateFormat("ss", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEEE d MMM yyyy", Locale.getDefault())

    private var title = "NEO PLUS"
    private var rows: List<Pair<Int, String>> = emptyList()
    private var progress = -1f
    private var alert = false
    private var elsewhere = false
    private var appLabel = ""
    private var newest = ""
    private var newestAt = SystemClock.uptimeMillis()
    private val born = SystemClock.uptimeMillis()

    // Device telemetry, polled every ~2s so onDraw stays fast
    private var lastTelAt = 0L
    private var batteryPct = 0.85f
    private var coreTempNorm = 0.48f
    private var online = true
    private var place = ""

    fun update(t: String, r: List<Pair<Int, String>>, prog: Float, al: Boolean, away: Boolean, app: String) {
        title = t; rows = r; progress = prog; alert = al; elsewhere = away; appLabel = app
        val last = r.lastOrNull()?.second.orEmpty()
        if (last != newest) { newest = last; newestAt = SystemClock.uptimeMillis() }
        invalidate()
    }

    @Suppress("DEPRECATION")
    private fun refreshTelemetry() {
        val now = SystemClock.uptimeMillis()
        if (now - lastTelAt < 2000L) return
        lastTelAt = now
        try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 85)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                batteryPct = (lvl.toFloat() / scale).coerceIn(0.05f, 1f)
                val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 340)
                coreTempNorm = (((tempTenths / 10f) - 20f) / 30f).coerceIn(0.15f, 0.95f)
            }
        } catch (_: Throwable) { }
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            online = cm.activeNetworkInfo?.isConnected ?: true
        } catch (_: Throwable) { }
        try { place = WeatherRepo.cached(context)?.place.orEmpty() } catch (_: Throwable) { }
    }

    private fun col(base: Int, a: Int): Int =
        Color.argb(a.coerceIn(0, 255), Color.red(base), Color.green(base), Color.blue(base))

    @Suppress("DEPRECATION")
    private fun topInset(): Float =
        if (Build.VERSION.SDK_INT >= 23) (rootWindowInsets?.systemWindowInsetTop ?: 0).toFloat() else 0f

    private val blue = Color.rgb(40, 150, 255)
    private val violet = Color.rgb(176, 80, 255)

    private fun text(cv: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT, maxW: Float = 0f) {
        tp.style = Paint.Style.FILL
        tp.textSize = size
        tp.textAlign = align
        tp.color = color
        tp.setShadowLayer(6f * u, 0f, 0f, col(color, Color.alpha(color)))
        val out = if (maxW > 0f) TextUtils.ellipsize(s, TextPaint(tp), maxW, TextUtils.TruncateAt.END).toString() else s
        cv.drawText(out, x, y, tp)
        tp.clearShadowLayer()
    }

    /** A neon line: a wide faint stroke under a thin bright one. */
    private fun neonArc(cv: Canvas, box: RectF, start: Float, sweep: Float, color: Int, width: Float, fade: Int) {
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = width * 3.5f
        p.color = col(color, 45 * fade / 255)
        cv.drawArc(box, start, sweep, false, p)
        p.strokeWidth = width
        p.color = col(color, 240 * fade / 255)
        cv.drawArc(box, start, sweep, false, p)
    }

    override fun onDraw(cv: Canvas) {
        if (HudOverlay.shotHold) return // a screenshot is being taken for the AI: draw nothing so it sees the real screen
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        u = d * (w / d / 412f).coerceIn(0.85f, 1.35f)
        refreshTelemetry()

        val now = SystemClock.uptimeMillis()
        val t = (now - born) / 1000f
        val fade = (((now - born) / 350f).coerceIn(0f, 1f) * 255).toInt()
        val failed = rows.lastOrNull()?.first == 2
        val main = if (failed) red else if (alert) amber else blue
        val veil = if (elsewhere) 0.55f else 1f
        val pad = 20f * u

        // background
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, 0f, 0f, h,
            intArrayOf(col(Color.rgb(4, 6, 28), (225 * veil).toInt() * fade / 255), col(Color.rgb(14, 6, 40), (190 * veil).toInt() * fade / 255), col(Color.rgb(3, 4, 22), (235 * veil).toInt() * fade / 255)),
            null, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // header
        val top = topInset() + 30f * u
        text(cv, timeFmt.format(Date()), pad, top, 22f * u, col(cyan, fade))
        text(cv, "PWR ${(batteryPct * 100).toInt()}%  " + if (online) "ONLINE" else "OFFLINE", w - pad, top, 12f * u, col(if (online) cyan else red, fade), Paint.Align.RIGHT)
        text(cv, title.uppercase(Locale.getDefault()), w / 2f, top + 34f * u, 16f * u, col(Color.WHITE, fade), Paint.Align.CENTER, w - pad * 2f)
        if (elsewhere && appLabel.isNotBlank()) text(cv, "IN " + appLabel.uppercase(Locale.getDefault()), w / 2f, top + 52f * u, 11f * u, col(violet, fade), Paint.Align.CENTER)

        // hologram: platform, light beam, turning globe, progress ring
        val cx = w / 2f
        val cy = h * 0.34f
        val r = minOf(w * 0.30f, h * 0.15f)
        val floorY = cy + r * 1.35f
        p.shader = LinearGradient(0f, floorY, 0f, cy - r, col(main, 110 * fade / 255), col(violet, 0), Shader.TileMode.CLAMP)
        panelPath.reset()
        panelPath.moveTo(cx - r * 0.45f, floorY); panelPath.lineTo(cx - r * 1.1f, cy - r); panelPath.lineTo(cx + r * 1.1f, cy - r); panelPath.lineTo(cx + r * 0.45f, floorY); panelPath.close()
        cv.drawPath(panelPath, p)
        p.shader = null
        for (i in 0 until 3) {
            val rx = r * (0.55f + 0.3f * i)
            oval.set(cx - rx, floorY - rx * 0.22f, cx + rx, floorY + rx * 0.22f)
            val spin = t * (if (i % 2 == 0) 60f else -45f)
            neonArc(cv, oval, spin, 250f, if (i % 2 == 0) main else violet, 1.6f * u, fade)
        }
        val gr = r * 0.62f
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f * u
        p.color = col(cyan, 120 * fade / 255)
        cv.drawCircle(cx, cy, gr, p)
        for (i in 0 until 5) {
            val rx = kotlin.math.abs(gr * cos((t * 0.25f + i / 5f) * Math.PI).toFloat())
            oval.set(cx - rx, cy - gr, cx + rx, cy + gr); cv.drawOval(oval, p)
        }
        for (lat in listOf(-0.55f, 0f, 0.55f)) {
            val half = gr * kotlin.math.sqrt(1f - lat * lat)
            oval.set(cx - half, cy + lat * gr - half * 0.2f, cx + half, cy + lat * gr + half * 0.2f); cv.drawOval(oval, p)
        }
        oval.set(cx - r, cy - r, cx + r, cy + r)
        neonArc(cv, oval, 0f, 360f, col(violet, 255), 1f * u, fade / 3)
        if (progress in 0f..1f) neonArc(cv, oval, -90f, 360f * progress, main, 6f * u, fade)
        else neonArc(cv, oval, t * 140f, 90f, main, 6f * u, fade)
        val centre = if (progress in 0f..1f) "${(progress * 100).toInt()}%" else if (alert) "WAITING" else "WORKING"
        text(cv, centre, cx, cy + 10f * u, if (progress in 0f..1f) 30f * u else 17f * u, col(Color.WHITE, fade), Paint.Align.CENTER)

        // current steps
        var y = floorY + r * 0.55f
        text(cv, "CURRENT STEPS", pad, y, 11f * u, col(violet, fade))
        y += 24f * u
        val shown = rows.takeLast(5)
        if (shown.isEmpty()) text(cv, "Waiting for the first step…", pad + 18f * u, y, 13f * u, col(Color.WHITE, 170 * fade / 255))
        shown.forEachIndexed { i, (kind, msg) ->
            val last = i == shown.lastIndex
            val c = when { kind == 2 -> red; last && alert -> amber; last -> cyan; else -> green }
            p.style = Paint.Style.FILL
            p.color = col(c, (if (last) (170 + 85 * sin(t * 5f)).toInt() else 200) * fade / 255)
            cv.drawCircle(pad + 5f * u, y - 4.5f * u, 4f * u, p)
            text(cv, msg, pad + 18f * u, y, 13f * u, col(if (last) Color.WHITE else c, (if (last) 255 else 190) * fade / 255), maxW = w - pad * 2f - 18f * u)
            y += 22f * u
        }

        drawCaption(cv, w, h, pad, fade)
    }

    /** What is being said (by the assistant or by you), wrapped to at most three lines. */
    private fun drawCaption(cv: Canvas, w: Float, h: Float, pad: Float, fade: Int) {
        if (System.currentTimeMillis() - HudState.captionAt > 9000L) return
        var rest = HudState.caption
        if (rest.isEmpty()) return
        tp.textSize = 15f * u
        val maxW = w - pad * 2f - 24f * u
        val lines = ArrayList<String>()
        while (rest.isNotEmpty()) {
            var n = tp.breakText(rest, true, maxW, null).coerceAtLeast(1)
            if (n < rest.length) rest.lastIndexOf(' ', n).let { if (it > 0) n = it }
            lines += rest.substring(0, n).trim()
            rest = rest.substring(n).trim()
        }
        val shown = lines.takeLast(3)
        val bottom = h - 90f * u
        oval.set(pad, bottom - shown.size * 21f * u - 20f * u, w - pad, bottom)
        p.style = Paint.Style.FILL
        p.color = col(Color.rgb(10, 8, 40), 220 * fade / 255)
        cv.drawRoundRect(oval, 14f * u, 14f * u, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.4f * u
        p.color = col(violet, 220 * fade / 255)
        cv.drawRoundRect(oval, 14f * u, 14f * u, p)
        val first = oval.top + 25f * u
        shown.forEachIndexed { i, line -> text(cv, line, w / 2f, first + i * 21f * u, 15f * u, col(Color.WHITE, fade), Paint.Align.CENTER) }
    }
}
