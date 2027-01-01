package com.venice.pooloverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var pm: MediaProjectionManager

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            val i = Intent(this, OverlayService::class.java).apply {
                putExtra("code", res.resultCode)
                putExtra("data", res.data)
            }
            ContextCompat.startForegroundService(this, i)
            Toast.makeText(this, "اشتغل. افتح اللعبة بالعرض.", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        }
    }

    private val notif = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        if (Build.VERSION.SDK_INT >= 33) notif.launch("android.permission.POST_NOTIFICATIONS")

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
        }

        fun btn(t: String, a: () -> Unit) = Button(this).apply {
            text = t
            setOnClickListener { a() }
            box.addView(this)
        }

        btn("1) صلاحية الرسم فوق التطبيقات") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        btn("2) صلاحية تصوير الشاشة") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "سوِّ الخطوة 1 أول", Toast.LENGTH_SHORT).show()
            } else {
                capture.launch(pm.createScreenCaptureIntent())
            }
        }
        btn("3) إيقاف") { stopService(Intent(this, OverlayService::class.java)) }

        setContentView(box)
    }
}

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var overlay: AimView
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val thread = HandlerThread("cap").apply { start() }
    private val handler = Handler(thread.looper)
    private val engine = AimEngine()
    private var frame = 0
    private var capW = 0
    private var capH = 0

    private val rebuild = Runnable { runCatching { startCapture() } }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            handler.removeCallbacks(rebuild)
            handler.postDelayed(rebuild, 600)
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundSafe()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        overlay = AimView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            wm.addView(overlay, lp)
        } catch (e: Throwable) {
            toast("فشل الرسم فوق التطبيقات: ${e.message}")
        }
    }

    private fun startForegroundSafe() {
        val ch = NotificationChannel("cap", "Capture", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val n: Notification = NotificationCompat.Builder(this, "cap")
            .setContentTitle("PoolOverlay")
            .setContentText("شغال")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun currentSize(): IntArray {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            intArrayOf(b.width(), b.height())
        } else {
            val dm = resources.displayMetrics
            intArrayOf(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun startCapture() {
        val proj = projection ?: return
        val size = currentSize()
        val w = size[0] / 3
        val h = size[1] / 3
        if (w < 40 || h < 40) return
        if (w == capW && h == capH && vd != null) return

        runCatching { reader?.close() }
        runCatching { vd?.release() }
        reader = null
        vd = null
        capW = w
        capH = h
        engine.reset()

        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = ir
        ir.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                frame++
                if (frame % 3 != 0) return@setOnImageAvailableListener
                val plane = img.planes[0]
                val buf = plane.buffer
                val px = IntArray(w * h)
                val rowPx = plane.rowStride / plane.pixelStride
                for (y in 0 until h) {
                    val base = y * rowPx
                    for (x in 0 until w) px[y * w + x] = buf.getInt((base + x) * 4)
                }
                val res = engine.solve(px, w, h)
                overlay.post { overlay.setResult(res, w, h) }
            } catch (_: Throwable) {
            } finally {
                img.close()
            }
        }, handler)

        vd = proj.createVirtualDisplay(
            "cap", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, handler
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data") ?: return START_STICKY

        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            if (proj == null) {
                toast("صلاحية الشاشة مرفوضة")
                return START_STICKY
            }
            projection = proj

            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { runCatching { stopSelf() } }
            }, handler)

            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, handler)

            handler.postDelayed(rebuild, 300)
        } catch (e: Throwable) {
            toast("خطأ في بدء التصوير: ${e.message}")
        }
        return START_STICKY
    }

    private fun toast(m: String) {
        Handler(mainLooper).post { Toast.makeText(applicationContext, m, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        runCatching {
            (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        }
        runCatching { reader?.close() }
        runCatching { vd?.release() }
        runCatching { projection?.stop() }
        thread.quitSafely()
        runCatching { wm.removeView(overlay) }
        super.onDestroy()
    }
}

class AimView(c: Context) : View(c) {
    private var segs: List<AimEngine.Seg> = emptyList()
    private var balls: List<AimEngine.Ball> = emptyList()
    private var cw = 0
    private var chh = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun setResult(r: AimEngine.Result, capW: Int, capH: Int) {
        segs = r.segs
        balls = r.balls
        cw = capW
        chh = capH
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (cw <= 0 || chh <= 0) return
        val kx = width.toFloat() / cw
        val ky = height.toFloat() / chh
        for (s in segs) {
            p.color = s.color
            p.strokeWidth = if (s.thick) 7f else 4f
            canvas.drawLine(s.x1 * kx, s.y1 * ky, s.x2 * kx, s.y2 * ky, p)
        }
        for (b in balls) {
            p.color = b.color
            p.strokeWidth = 3f
            canvas.drawOval(
                b.x * kx - b.r * kx, b.y * ky - b.r * ky,
                b.x * kx + b.r * kx, b.y * ky + b.r * ky, p
            )
        }
    }
}

class AimEngine {

    data class Ball(val x: Float, val y: Float, val r: Float, val color: Int, val kind: Int)
    data class Seg(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val color: Int, val thick: Boolean)
    data class Result(val segs: List<Seg>, val balls: List<Ball>)

    private var tick = 0
    private var cached: IntArray? = null

    fun reset() {
        cached = null
        tick = 0
    }

    fun solve(px: IntArray, w: Int, h: Int): Result {
        if (w < 40 || h < 40) return Result(emptyList(), emptyList())

        if (cached == null || tick++ % 12 == 0) {
            cached = findTable(px, w, h) ?: cached
        }
        val box = cached ?: intArrayOf(
            (w * 0.157f).toInt(), (h * 0.250f).toInt(),
            (w * 0.838f).toInt(), (h * 0.875f).toInt(),
            -1, -1, -1
        )

        val left = box[0].toFloat()
        val top = box[1].toFloat()
        val right = box[2].toFloat()
        val bottom = box[3].toFloat()
        val fr = box[4]
        val fg = box[5]
        val fb = box[6]
        if (right - left < 40f || bottom - top < 25f) return Result(emptyList(), emptyList())

        val x0 = left.toInt().coerceIn(0, w - 1)
        val x1 = right.toInt().coerceIn(0, w - 1)
        val y0 = top.toInt().coerceIn(0, h - 1)
        val y1 = bottom.toInt().coerceIn(0, h - 1)
        val rad = ((right - left) * 0.0187f).coerceAtLeast(3f)
        val areaBall = PI * rad * rad

        val cw = rad.toInt().coerceIn(4, 24)
        val gw = maxOf(1, w / cw)
        val gh = maxOf(1, h / cw)
        val acc = Array(10) { IntArray(gw * gh) }
        val total = IntArray(gw * gh)

        for (y in y0..y1) {
            val row = y * w
            val gy = (y / cw) * gw
            for (x in x0..x1) {
                val c = classify(px[row + x], fr, fg, fb) ?: continue
                val i = gy + x / cw
                acc[c][i]++
                total[i]++
            }
        }

        val expect = (areaBall / (cw * cw)).toFloat()
        val th = maxOf(1, (expect * 0.40f).toInt())

        val idx = ArrayList<Int>()
        for (i in total.indices) if (total[i] >= th) idx.add(i)
        idx.sortByDescending { total[it] }

        val found = ArrayList<FloatArray>()
        for (i in idx) {
            if (found.size >= 22) break
            val gx = i % gw
            val gy = i / gw
            val cx0 = (gx + 0.5f) * cw
            val cy0 = (gy + 0.5f) * cw
            if (cx0 < left || cx0 > right || cy0 < top || cy0 > bottom) continue
            var dup = false
            for (f in found) if (hypot(f[0] - cx0, f[1] - cy0) < rad * 1.7f) { dup = true; break }
            if (dup) continue

            var bc = 0
            var bv = -1
            for (c in 1..9) if (acc[c][i] > bv) { bv = acc[c][i]; bc = c }
            if (bc == 0 || bc == 9) continue

            val rx0 = maxOf(x0, (cx0 - rad * 1.2f).toInt())
            val rx1 = minOf(x1, (cx0 + rad * 1.2f).toInt())
            val ry0 = maxOf(y0, (cy0 - rad * 1.2f).toInt())
            val ry1 = minOf(y1, (cy0 + rad * 1.2f).toInt())
            var sx = 0f
            var sy = 0f
            var n = 0
            for (y in ry0..ry1) {
                val row = y * w
                for (x in rx0..rx1) {
                    if (classify(px[row + x], fr, fg, fb) != bc) continue
                    sx += x; sy += y; n++
                }
            }
            if (n < (areaBall * 0.30).toInt()) continue
            val cx = sx / n
            val cy = sy / n
            if (cx < left || cx > right || cy < top || cy > bottom) continue
            found.add(floatArrayOf(cx, cy, bc.toFloat(), n.toFloat()))
        }

        val balls = ArrayList<Ball>()
        for (f in found) balls.add(Ball(f[0], f[1], rad, colorOf(f[2].toInt()), f[2].toInt()))

        val cue = balls.filter { it.kind == 1 }.maxByOrNull { it.r } ?: return Result(emptyList(), balls)
        val others = balls.filter { it.kind != 1 }
        if (others.isEmpty()) return Result(emptyList(), balls)

        val nb = 72
        val hist = FloatArray(nb)
        for (y in y0..y1) {
            val row = y * w
            for (x in x0..x1) {
                if (classify(px[row + x], fr, fg, fb) != 1) continue
                val vx = x - cue.x
                val vy = y - cue.y
                val d = hypot(vx, vy)
                if (d < rad * 2.5f || d > rad * 30f) continue
                var b = ((atan2(vy, vx) + PI) / (2 * PI) * nb).toInt()
                if (b < 0) b = 0
                if (b >= nb) b = nb - 1
                hist[b] += 1f / sqrt(d)
            }
        }

        var bestBin = -1
        var bestVal = 0f
        for (b in 0 until nb) {
            val v = hist[(b + nb - 1) % nb] * 0.5f + hist[b] + hist[(b + 1) % nb] * 0.5f
            if (v > bestVal) { bestVal = v; bestBin = b }
        }
        if (bestBin < 0 || bestVal <= 0f) return Result(emptyList(), balls)

        val center = ((bestBin + 0.5f) / nb * 2f - 1f) * PI.toFloat()
        var ux = cos(center)
        var uy = sin(center)

        var sx2 = 0f
        var sy2 = 0f
        var cnt2 = 0
        for (y in y0..y1) {
            val row = y * w
            for (x in x0..x1) {
                if (classify(px[row + x], fr, fg, fb) != 1) continue
                val vx = x - cue.x
                val vy = y - cue.y
                val d = hypot(vx, vy)
                if (d < rad * 2.5f || d > rad * 30f) continue
                val u1 = vx / d
                val u2 = vy / d
                if (u1 * ux + u2 * uy < 0.975f) continue
                sx2 += u1; sy2 += u2; cnt2++
            }
        }
        if (cnt2 > 3) {
            val l = hypot(sx2, sy2)
            if (l > 0.001f) { ux = sx2 / l; uy = sy2 / l }
        }

        val segs = ArrayList<Seg>()
        val shown = ArrayList(balls)

        var bestT = Float.MAX_VALUE
        var hit: Ball? = null
        for (b in others) {
            val ox = cue.x - b.x
            val oy = cue.y - b.y
            val rr = rad * 2f
            val bq = ox * ux + oy * uy
            val cq = ox * ox + oy * oy - rr * rr
            val disc = bq * bq - cq
            if (disc < 0f) continue
            val t = -bq - sqrt(disc)
            if (t > 0f && t < bestT) { bestT = t; hit = b }
        }

        if (hit != null && bestT < 3f * hypot(w.toFloat(), h.toFloat())) {
            val gx = cue.x + ux * bestT
            val gy = cue.y + uy * bestT
            segs.add(Seg(cue.x, cue.y, gx, gy, 0xFFFFFFFF.toInt(), true))
            shown.add(Ball(gx, gy, rad, 0xFFFFFFFF.toInt(), 1))
            var tx = hit.x - gx
            var ty = hit.y - gy
            val tl = hypot(tx, ty)
            if (tl > 0.001f) {
                tx /= tl; ty /= tl
                val len = rad * 14f
                segs.add(Seg(hit.x, hit.y, hit.x + tx * len, hit.y + ty * len, hit.color, true))
            }
        } else {
            var px0 = cue.x
            var py0 = cue.y
            var vx = ux
            var vy = uy
            val lf = left + rad
            val rt = right - rad
            val tp = top + rad
            val bt = bottom - rad
            for (i in 0 until 3) {
                var btt = Float.MAX_VALUE
                var axis = 0
                if (vx > 0.001f) { val t = (rt - px0) / vx; if (t > 0 && t < btt) { btt = t; axis = 1 } }
                if (vx < -0.001f) { val t = (lf - px0) / vx; if (t > 0 && t < btt) { btt = t; axis = 1 } }
                if (vy > 0.001f) { val t = (bt - py0) / vy; if (t > 0 && t < btt) { btt = t; axis = 2 } }
                if (vy < -0.001f) { val t = (tp - py0) / vy; if (t > 0 && t < btt) { btt = t; axis = 2 } }
                if (btt == Float.MAX_VALUE) break
                val ex = px0 + vx * btt
                val ey = py0 + vy * btt
                segs.add(Seg(px0, py0, ex, ey, 0xFFFFFFFF.toInt(), i == 0))
                px0 = ex; py0 = ey
                if (axis == 1) vx = -vx else vy = -vy
            }
        }
        return Result(segs, shown)
    }

    private fun findTable(px: IntArray, w: Int, h: Int): IntArray? {
        val sx0 = (w * 0.30f).toInt()
        val sx1 = (w * 0.70f).toInt()
        val sy0 = (h * 0.35f).toInt()
        val sy1 = (h * 0.65f).toInt()
        if (sx1 - sx0 < 10 || sy1 - sy0 < 10) return null

        val hist = HashMap<Int, Int>()
        for (y in sy0 until sy1 step 2) {
            val row = y * w
            for (x in sx0 until sx1 step 2) {
                val p = px[row + x]
                val key = ((((p shr 16) and 0xFF) shr 4) shl 8) or
                    ((((p shr 8) and 0xFF) shr 4) shl 4) or
                    ((p and 0xFF) shr 4)
                hist[key] = (hist[key] ?: 0) + 1
            }
        }
        val bestKey = hist.maxByOrNull { it.value }?.key ?: return null
        val qr = (bestKey shr 8) and 0xF
        val qg = (bestKey shr 4) and 0xF
        val qb = bestKey and 0xF

        var ar = 0L
        var ag = 0L
        var ab = 0L
        var n = 0
        for (y in sy0 until sy1 step 2) {
            val row = y * w
            for (x in sx0 until sx1 step 2) {
                val p = px[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if ((r shr 4) == qr && (g shr 4) == qg && (b shr 4) == qb) {
                    ar += r; ag += g; ab += b; n++
                }
            }
        }
        if (n < 40) return null
        val fr = (ar / n).toInt()
        val fg = (ag / n).toInt()
        val fb = (ab / n).toInt()

        val cs = 6
        val gw = maxOf(1, w / cs)
        val gh = maxOf(1, h / cs)
        val raw = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var c = 0
                var t = 0
                val py = gy * cs
                val px2 = gx * cs
                for (y in py until minOf(py + cs, h)) {
                    val row = y * w
                    for (x in px2 until minOf(px2 + cs, w)) {
                        t++
                        val p = px[row + x]
                        val r = (p shr 16) and 0xFF
                        val g = (p shr 8) and 0xFF
                        val b = p and 0xFF
                        if (abs(r - fr) + abs(g - fg) + abs(b - fb) < 60) c++
                    }
                }
                if (t > 0 && c * 2 > t) raw[gy * gw + gx] = true
            }
        }

        val felt = BooleanArray(gw * gh)
        for (gy in 1 until gh - 1) {
            for (gx in 1 until gw - 1) {
                if (!raw[gy * gw + gx]) continue
                var k = 0
                for (oy in -1..1) for (ox in -1..1) if (raw[(gy + oy) * gw + (gx + ox)]) k++
                if (k >= 6) felt[gy * gw + gx] = true
            }
        }

        val seen = BooleanArray(gw * gh)
        var bestArea = 0
        var bl = 0
        var bt = 0
        var br = 0
        var bb = 0
        for (start in 0 until gw * gh) {
            if (seen[start] || !felt[start]) continue
            val q = ArrayDeque<Int>()
            q.addLast(start)
            seen[start] = true
            var area = 0
            var l = Int.MAX_VALUE
            var t = Int.MAX_VALUE
            var r = -1
            var bo = -1
            while (q.isNotEmpty()) {
                val j = q.removeFirst()
                area++
                val jx = j % gw
                val jy = j / gw
                if (jx < l) l = jx
                if (jx > r) r = jx
                if (jy < t) t = jy
                if (jy > bo) bo = jy
                for (oy in -1..1) for (ox in -1..1) {
                    val nx = jx + ox
                    val ny = jy + oy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val kk = ny * gw + nx
                    if (!seen[kk] && felt[kk]) { seen[kk] = true; q.addLast(kk) }
                }
            }
            if (area > bestArea) {
                bestArea = area; bl = l; bt = t; br = r; bb = bo
            }
        }

        val bw = br - bl + 1
        val bh = bb - bt + 1
        if (bw < 14 || bh < 9) return null
        if (bestArea < gw * gh * 0.15) return null
        val ratio = bw.toFloat() / bh.toFloat()
        if (ratio < 1.35f || ratio > 3.0f) return null

        val pad = (bw * cs * 0.012f).toInt()
        return intArrayOf(
            (bl * cs + pad).coerceAtMost(w - 1),
            (bt * cs + pad).coerceAtMost(h - 1),
            (br * cs - pad).coerceAtLeast(0),
            (bb * cs - pad).coerceAtLeast(0),
            fr, fg, fb
        )
    }

    private fun classify(p: Int, fr: Int, fg: Int, fb: Int): Int? {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        if (abs(r - fr) + abs(g - fg) + abs(b - fb) < 60) return null
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val d = mx - mn
        if (mx < 75) return 2
        if (mx > 185 && d < 40) return 1
        if (d < 45) return null
        val hue = when (mx) {
            r -> 60f * (((g - b).toFloat() / d) % 6f)
            g -> 60f * (((b - r).toFloat() / d) + 2f)
            else -> 60f * (((r - g).toFloat() / d) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        return when {
            hue >= 40f && hue < 72f -> 3
            hue >= 20f && hue < 40f -> 7
            hue >= 340f || hue < 20f -> 5
            hue >= 260f && hue < 325f -> 6
            hue >= 195f && hue < 260f -> 4
            hue >= 72f && hue < 175f -> 8
            else -> null
        }
    }

    private fun colorOf(c: Int): Int = when (c) {
        1 -> 0xFFFFFFFF.toInt()
        2 -> 0xFF111111.toInt()
        3 -> 0xFFFFD400.toInt()
        4 -> 0xFF1E6BFF.toInt()
        5 -> 0xFFE53935.toInt()
        6 -> 0xFF9C27B0.toInt()
        7 -> 0xFFFF7A00.toInt()
        8 -> 0xFF2E7D32.toInt()
        else -> 0xFFFFFFFF.toInt()
    }
}
