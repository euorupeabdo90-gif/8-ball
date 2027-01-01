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
import kotlin.math.hypot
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
            Toast.makeText(this, "اشتغل. ارجع للعبة.", Toast.LENGTH_SHORT).show()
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
                override fun onStop() {
                    runCatching { stopSelf() }
                }
            }, handler)

            val dm = resources.displayMetrics
            val w = dm.widthPixels / 3
            val h = dm.heightPixels / 3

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
                    overlay.post { overlay.setResult(res, w, dm.widthPixels) }
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }, handler)

            vd = proj.createVirtualDisplay(
                "cap", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                ir.surface, null, handler
            )
        } catch (e: Throwable) {
            toast("خطأ في بدء التصوير: ${e.message}")
        }
        return START_STICKY
    }

    private fun toast(m: String) {
        Handler(mainLooper).post { Toast.makeText(applicationContext, m, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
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
    private var k = 1f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun setResult(r: AimEngine.Result, capW: Int, fullW: Int) {
        segs = r.segs; balls = r.balls
        k = fullW.toFloat() / capW.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for (s in segs) {
            p.color = s.color
            p.strokeWidth = if (s.thick) 9f else 5f
            canvas.drawLine(s.x1 * k, s.y1 * k, s.x2 * k, s.y2 * k, p)
        }
        for (b in balls) {
            p.color = b.color
            p.strokeWidth = 3f
            canvas.drawCircle(b.x * k, b.y * k, b.r * k, p)
        }
    }
}

class AimEngine {

    data class Ball(val x: Float, val y: Float, val r: Float, val color: Int, val kind: Int)
    data class Seg(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val color: Int, val thick: Boolean)
    data class Result(val segs: List<Seg>, val balls: List<Ball>)

    private val cell = 2

    fun solve(px: IntArray, w: Int, h: Int): Result {
        val gw = maxOf(1, w / cell)
        val gh = maxOf(1, h / cell)
        val cls = IntArray(gw * gh)

        for (y in 0 until h) {
            val row = y * w
            val gy = (y / cell) * gw
            for (x in 0 until w) {
                val c = classify(px[row + x]) ?: continue
                if (c != 9) cls[gy + x / cell] = c
            }
        }

        val seen = BooleanArray(gw * gh)
        val balls = ArrayList<Ball>()

        for (start in 0 until gw * gh) {
            if (seen[start] || cls[start] == 0) continue
            val c = cls[start]
            val q = ArrayDeque<Int>()
            q.addLast(start); seen[start] = true
            var n = 0; var sx = 0L; var sy = 0L
            var minX = Int.MAX_VALUE; var maxX = -1
            var minY = Int.MAX_VALUE; var maxY = -1
            while (q.isNotEmpty()) {
                val j = q.removeFirst()
                n++
                val jx = j % gw; val jy = j / gw
                sx += jx; sy += jy
                if (jx < minX) minX = jx
                if (jx > maxX) maxX = jx
                if (jy < minY) minY = jy
                if (jy > maxY) maxY = jy
                for (oy in -1..1) for (ox in -1..1) {
                    val nx = jx + ox; val ny = jy + oy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val kk = ny * gw + nx
                    if (!seen[kk] && cls[kk] == c) { seen[kk] = true; q.addLast(kk) }
                }
            }
            if (n < 6 || n > 90) continue
            val bw = maxX - minX + 1; val bh = maxY - minY + 1
            if (bw < 2 || bh < 2) continue
            val ratio = bw.toFloat() / bh.toFloat()
            if (ratio < 0.45f || ratio > 2.2f) continue
            val cx = (sx.toFloat() / n + 0.5f) * cell
            val cy = (sy.toFloat() / n + 0.5f) * cell
            val area = n * cell * cell
            val r = sqrt(area / PI).toFloat().coerceIn(w * 0.006f, w * 0.03f)
            balls.add(Ball(cx, cy, r, colorOf(c), c))
        }

        val cue = balls.filter { it.kind == 1 }.maxByOrNull { it.r } ?: return Result(emptyList(), balls)
        val others = balls.filter { it.kind != 1 }
        if (others.isEmpty()) return Result(emptyList(), balls)

        var sx = 0f; var sy = 0f
        var refX = 0f; var refY = 0f
        for (pass in 0..1) {
            sx = 0f; sy = 0f
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if (classify(px[row + x]) != 1) continue
                    val vx = x - cue.x; val vy = y - cue.y
                    val d = hypot(vx, vy)
                    if (d < cue.r * 1.7f || d > cue.r * 45f) continue
                    val ux = vx / d; val uy = vy / d
                    if (pass == 1 && ux * refX + uy * refY < 0.88f) continue
                    sx += ux; sy += uy
                }
            }
            val l = hypot(sx, sy)
            if (l < 0.6f) return Result(emptyList(), balls)
            refX = sx / l; refY = sy / l
        }

        val ux = refX; val uy = refY
        val segs = ArrayList<Seg>()
        val shown = ArrayList(balls)

        var bestT = Float.MAX_VALUE
        var hit: Ball? = null
        for (b in others) {
            val ox = cue.x - b.x; val oy = cue.y - b.y
            val rad = cue.r + b.r
            val bq = ox * ux + oy * uy
            val cq = ox * ox + oy * oy - rad * rad
            val disc = bq * bq - cq
            if (disc < 0f) continue
            val t = -bq - sqrt(disc)
            if (t > 0f && t < bestT) { bestT = t; hit = b }
        }

        if (hit != null && bestT < 2f * hypot(w.toFloat(), h.toFloat())) {
            val gx = cue.x + ux * bestT
            val gy = cue.y + uy * bestT
            segs.add(Seg(cue.x, cue.y, gx, gy, 0xFFFFFFFF.toInt(), true))
            shown.add(Ball(gx, gy, cue.r, 0xFFFFFFFF.toInt(), 1))
            var tx = hit.x - gx; var ty = hit.y - gy
            val tl = hypot(tx, ty)
            if (tl > 0.001f) {
                tx /= tl; ty /= tl
                val len = cue.r * 16f
                segs.add(Seg(hit.x, hit.y, hit.x + tx * len, hit.y + ty * len, hit.color, true))
            }
        } else {
            var x0 = cue.x; var y0 = cue.y
            var vx = ux; var vy = uy
            val left = cue.r; val right = w - cue.r
            val top = cue.r; val bottom = h - cue.r
            for (i in 0 until 3) {
                var bt = Float.MAX_VALUE; var axis = 0
                if (vx > 0.001f) { val t = (right - x0) / vx; if (t > 0 && t < bt) { bt = t; axis = 1 } }
                if (vx < -0.001f) { val t = (left - x0) / vx; if (t > 0 && t < bt) { bt = t; axis = 1 } }
                if (vy > 0.001f) { val t = (bottom - y0) / vy; if (t > 0 && t < bt) { bt = t; axis = 2 } }
                if (vy < -0.001f) { val t = (top - y0) / vy; if (t > 0 && t < bt) { bt = t; axis = 2 } }
                if (bt == Float.MAX_VALUE) break
                val ex = x0 + vx * bt; val ey = y0 + vy * bt
                segs.add(Seg(x0, y0, ex, ey, 0xFFFFFFFF.toInt(), i == 0))
                x0 = ex; y0 = ey
                if (axis == 1) vx = -vx else vy = -vy
            }
        }
        return Result(segs, shown)
    }

    private fun classify(p: Int): Int? {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        if (mx < 70) return 2
        if (mn > 195 && mx - mn < 30) return 1
        if (mx - mn < 55) return null
        if (r > 150 && g > 130 && b < 110 && r - b > 70) return 3
        if (b > 110 && b - r > 45 && b - g > 30) return 4
        if (r > 130 && g < 95 && b < 95) return 5
        if (r > 100 && b > 100 && g < 95) return 6
        if (r > 180 && g in 70..165 && b < 95) return 7
        if (g > 110 && r < 70 && b < 70 && g - b > 55) return 8
        if (g > 60 && r < 80 && b < 130 && g - b > 20) return 9
        return null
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
