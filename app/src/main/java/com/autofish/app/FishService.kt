package com.autofish.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewOutlineProvider
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * จับภาพหน้าจอ (MediaProjection) -> หาหลอด/ปลา -> คุมการแตะค้างผ่าน TapService
 * ทุกอย่างของ state machine ทำงานบน thread เดียว (handler h)
 */
class FishService : Service() {

    companion object {
        @Volatile
        var running = false
    }

    private enum class St { IDLE, CASTING, WAIT, PLAY, COOL, CAL_WAIT, CAL_RUN }

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private lateinit var thread: HandlerThread
    private lateinit var h: Handler
    private val ui = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var overlay: View? = null
    private var tv: TextView? = null
    private var bubble: ImageView? = null
    private var ring: GradientDrawable? = null
    private var panel: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private var expanded = false
    private var anchorEnd = false
    private var bLeft = 0
    private var bTop = 0
    private var bSize = 0
    private val cIdle = 0xFF9E9E9E.toInt()
    private val cRun = 0xFF00C853.toInt()
    private val cCal = 0xFFFF9800.toInt()
    private var curW = 0
    private var curH = 0
    private var fx = 1f
    private var fy = 0.25f

    private var screenW = 0
    private var screenH = 0

    private var st = St.IDLE
    private var deadline = 0.0
    private var seen = 0
    private var holdNow = false
    private val barH = ArrayList<DoubleArray>()
    private val fishH = ArrayList<DoubleArray>()
    private var lostSince = -1.0
    private var frames = 0
    private var inside = 0
    private var vmax = 0.0
    private var t0 = 0.0
    private var lastUi = 0.0
    private var lastH = 1080

    private val samples = ArrayList<DoubleArray>()
    private val switches = ArrayList<DoubleArray>()
    private var calStart = 0.0

    private fun now() = System.nanoTime() / 1e9

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Cfg.load(this)
        thread = HandlerThread("fish-bot").also { it.start() }
        h = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection == null) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = mpm.getMediaProjection(code, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, h)
            setupCapture()
            showOverlay()
            running = true
            Toast.makeText(this, "ปุ่มรูปลอยอยู่ขอบจอด้านขวา (ลากย้ายได้)", Toast.LENGTH_LONG).show()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("fish", "Auto Fish", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "fish")
            .setContentTitle("Auto Fish ทำงานอยู่ (แตะเพื่อเปิดแอพ)")
            .setContentIntent(pi)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    // ---------------- จับภาพหน้าจอ ----------------
    private fun setupCapture() {
        val wmgr = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wmgr.defaultDisplay.getRealMetrics(dm)
        screenW = max(dm.widthPixels, dm.heightPixels)   // เกมอยู่แนวนอนเสมอ
        screenH = min(dm.widthPixels, dm.heightPixels)
        val scale = min(1.0, 1280.0 / screenW)
        val cw = (screenW * scale).toInt()
        val ch = (screenH * scale).toInt()

        val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage()
            if (img != null) {
                try {
                    onFrame(img)
                } finally {
                    img.close()
                }
            }
        }, h)
        reader = r
        vd = projection?.createVirtualDisplay(
            "fish", cw, ch, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h
        )
    }

    // ---------------- ปุ่มลอย (รูป) แตะเพื่อเปิด/ซ่อนแผง ลากย้ายได้ ----------------
    private fun say(msg: String) {
        ui.post { tv?.text = msg }
    }

    private fun setBubble(color: Int) {
        ui.post { ring?.setStroke((3 * resources.displayMetrics.density).toInt(), color) }
    }

    private fun collapse() {
        ui.post {
            if (expanded) {
                expanded = false
                applyLayout()
            }
        }
    }

    private fun toggle() {
        expanded = !expanded
        anchorEnd = expanded && (bLeft + bSize / 2 > curW / 2)
        applyLayout()
    }

    private fun refreshScreen() {
        val wmgr = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wmgr.defaultDisplay.getRealMetrics(dm)
        curW = dm.widthPixels
        curH = dm.heightPixels
    }

    private fun posFromFraction() {
        bLeft = (fx * max(0, curW - bSize)).toInt()
        bTop = (fy * max(0, curH - bSize)).toInt()
    }

    /** เรียงปุ่มใหม่ (เฉพาะตอนเปิด/ปิดแผง ไม่เรียกระหว่างลาก) */
    private fun applyLayout() {
        val r = overlay as? LinearLayout ?: return
        val pn = panel ?: return
        val b = bubble ?: return
        r.removeAllViews()
        if (expanded) {
            if (anchorEnd) {
                r.addView(pn)
                r.addView(b)
            } else {
                r.addView(b)
                r.addView(pn)
            }
        } else {
            r.addView(b)
        }
        updatePos()
    }

    private fun updatePos() {
        val p = lp ?: return
        val r = overlay ?: return
        p.gravity = Gravity.TOP or (if (anchorEnd) Gravity.END else Gravity.START)
        p.x = if (anchorEnd) curW - bLeft - bSize else bLeft
        p.y = bTop
        wm?.updateViewLayout(r, p)
    }

    private fun showOverlay() {
        val dens = resources.displayMetrics.density
        refreshScreen()
        bSize = (52 * dens).toInt()
        posFromFraction()

        val ringDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke((3 * dens).toInt(), cIdle)
        }
        val bub = ImageView(this).apply {
            // ใช้ getIdentifier เพื่อไม่ให้บิลด์ล้มถ้ายังไม่มีไฟล์ drawable/bubble
            val bubbleRes = resources.getIdentifier("bubble", "drawable", packageName)
            setImageResource(if (bubbleRes != 0) bubbleRes else android.R.drawable.ic_media_play)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(bSize, bSize)
            alpha = 0.9f
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            foreground = ringDrawable
        }
        ring = ringDrawable

        val pnl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xB0000000.toInt())
            setPadding(8, 4, 8, 4)
        }
        fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 13f
            minWidth = 0
            minHeight = 0
            setPadding(24, 10, 24, 10)
            setOnClickListener { onClick() }
        }
        pnl.addView(btn("▶") { h.post { startBot() } })
        pnl.addView(btn("■") { h.post { stopBot() } })
        pnl.addView(btn("วัด") { h.post { startCalib() } })
        pnl.addView(btn("✕") { stopSelf() })
        tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            text = "พร้อม - กด ▶"
            setPadding(16, 0, 8, 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        pnl.addView(tv)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bub)          // เริ่มต้นแสดงแค่ปุ่มรูปกลม
        }

        bub.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var downY = 0f
            var startL = 0
            var startT = 0
            var moved = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startL = bLeft
                        startT = bTop
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (abs(dx) > 10 || abs(dy) > 10) moved = true
                        if (moved) {
                            val maxX = max(0, curW - bSize)
                            val maxY = max(0, curH - bSize)
                            bLeft = (startL + dx).toInt().coerceIn(0, maxX)
                            bTop = (startT + dy).toInt().coerceIn(0, maxY)
                            fx = if (maxX > 0) bLeft.toFloat() / maxX else 0f
                            fy = if (maxY > 0) bTop.toFloat() / maxY else 0f
                            updatePos()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) toggle()
                        return true
                    }
                }
                return false
            }
        })

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bLeft
            y = bTop
        }
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        wm?.addView(root, params)
        lp = params
        overlay = root
        bubble = bub
        panel = pnl
    }

    // ---------------- ควบคุมการแตะ ----------------
    private fun setHold(v: Boolean) {
        holdNow = v
        TapService.instance?.setHold(v)
    }

    private fun resetPlay() {
        h.removeCallbacksAndMessages(null)
        setHold(false)
        barH.clear()
        fishH.clear()
        lostSince = -1.0
        seen = 0
    }

    private fun startBot() {
        val tap = TapService.instance
        if (tap == null) {
            say("ยังไม่ได้เปิด Accessibility")
            return
        }
        tap.setPoint(screenW * 0.5f, screenH * 0.35f)
        resetPlay()
        st = St.WAIT
        deadline = now() + 1.5
        say("เริ่มทำงาน")
        setBubble(cRun)
        collapse()
    }

    private fun stopBot() {
        resetPlay()
        st = St.IDLE
        say("หยุดแล้ว")
        setBubble(cIdle)
    }

    private fun startCast() {
        st = St.CASTING
        say("ง้างเบ็ด...")
        setHold(true)
        h.postDelayed({
            setHold(false)
            st = St.WAIT
            deadline = now() + 60.0
            seen = 0
            say("รอปลากิน...")
        }, (Cfg.castHold * 1000).toLong())
    }

    // ---------------- ประมวลผลทุกเฟรม ----------------
    private fun onFrame(img: Image) {
        if (st == St.IDLE || st == St.CASTING || st == St.COOL) return
        val p = img.planes[0]
        lastH = img.height
        val d = Detector.detect(p.buffer, p.rowStride, p.pixelStride, img.width, img.height)
        val t = now()
        when (st) {
            St.WAIT -> {
                if (d != null) seen++ else seen = 0
                if (seen >= 3) beginPlay(t) else if (t > deadline) startCast()
            }
            St.PLAY -> play(d, t)
            St.CAL_WAIT -> {
                if (d != null) seen++ else seen = 0
                if (seen >= 3) beginCal(t)
            }
            St.CAL_RUN -> if (d != null) samples.add(doubleArrayOf(t - calStart, d.bar))
            else -> {}
        }
    }

    private fun beginPlay(t: Double) {
        st = St.PLAY
        barH.clear()
        fishH.clear()
        frames = 0
        inside = 0
        vmax = 0.0
        t0 = t
        lostSince = -1.0
        say("มินิเกมเริ่ม")
    }

    private fun trim(l: ArrayList<DoubleArray>, t: Double) {
        while (l.size > 2 && t - l[0][0] > 0.5) l.removeAt(0)
    }

    private fun play(d: Detection?, t: Double) {
        if (d == null) {
            if (lostSince < 0) lostSince = t
            if (t - lostSince > 1.0) endPlay(t)
            return
        }
        lostSince = -1.0
        barH.add(doubleArrayOf(t, d.bar))
        trim(barH, t)
        if (d.fish != null) {
            fishH.add(doubleArrayOf(t, d.fish))
            trim(fishH, t)
        }
        if (fishH.isEmpty()) return

        val ch = lastH.toDouble()
        val b = Controller.fit(barH, Cfg.velWin)
        val f = Controller.fit(fishH, Cfg.velWin)
        val fx = f[0] + f[1] * (t - fishH.last()[0])
        val hold = Controller.decide(
            b[0], b[1], fx, f[1], holdNow,
            Cfg.aHold * ch, Cfg.aRel * ch, Cfg.latency, 0.004 * ch
        )
        setHold(hold)

        frames++
        if (abs(fx - b[0]) <= d.width / 2) inside++
        vmax = max(vmax, abs(b[1]))
        if (t - lastUi > 0.25) {
            lastUi = t
            say("หลอด ${b[0].toInt()} | ปลา ${fx.toInt()} ${if (hold) "▶" else "◀"}")
        }
    }

    private fun endPlay(t: Double) {
        setHold(false)
        st = St.COOL
        val dur = t - t0 - 1.0
        if (frames > 10 && dur > 0) {
            val pct = inside * 100 / frames
            val fps = (frames / dur).toInt()
            val v = vmax / lastH
            say("จบ: ปลาในหลอด $pct% | v≈${"%.1f".format(v)}/s | $fps fps")
        } else {
            say("จบ")
        }
        h.postDelayed({ startCast() }, 1500)
    }

    // ---------------- วัดฟิสิกส์ของเบ็ด ----------------
    private fun startCalib() {
        if (TapService.instance == null) {
            say("ยังไม่ได้เปิด Accessibility")
            return
        }
        TapService.instance?.setPoint(screenW * 0.5f, screenH * 0.35f)
        resetPlay()
        st = St.CAL_WAIT
        say("วัด: ตกปลาเอง รอมินิเกมขึ้น")
        setBubble(cCal)
        collapse()
    }

    private fun beginCal(t: Double) {
        st = St.CAL_RUN
        samples.clear()
        switches.clear()
        calStart = t
        say("กำลังวัด... อย่าแตะจอ")
        for (i in 0 until 12) {
            h.postDelayed({
                val s = i % 2 == 0
                switches.add(doubleArrayOf(now() - calStart, if (s) 1.0 else 0.0))
                setHold(s)
            }, i * 350L)
        }
        h.postDelayed({ finishCal() }, 12 * 350L + 200L)
    }

    private fun velAt(t: Double): Double? {
        val pts = samples.filter { abs(it[0] - t) <= 0.04 }
        if (pts.size < 3) return null
        return Controller.fit(pts, 1.0)[1]
    }

    private fun finishCal() {
        setHold(false)
        st = St.IDLE
        setBubble(cIdle)
        val ah = ArrayList<Double>()
        val ar = ArrayList<Double>()
        for (k in 1 until switches.size) {
            val ts = switches[k][0]
            val isHold = switches[k][1] > 0.5
            val v0 = velAt(ts + 0.02) ?: continue
            val v1 = velAt(ts + 0.17) ?: continue
            val a = (v1 - v0) / 0.15
            if (isHold) ah.add(abs(a)) else ar.add(abs(a))
        }
        fun pct75(l: List<Double>): Double {
            val s = l.sorted()
            return s[min(s.size - 1, (s.size * 0.75).toInt())]
        }
        if (ah.size >= 2 && ar.size >= 2) {
            Cfg.aHold = pct75(ah) / lastH
            Cfg.aRel = pct75(ar) / lastH
            Cfg.save(this)
            say("วัดเสร็จ A=${"%.1f".format(Cfg.aHold)}/${"%.1f".format(Cfg.aRel)} กด ▶")
        } else {
            say("วัดไม่สำเร็จ (ข้อมูลไม่พอ) ลองใหม่")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ui.post {
            if (overlay != null) {
                refreshScreen()
                posFromFraction()
                updatePos()
            }
        }
    }

    override fun onDestroy() {
        running = false
        try {
            h.removeCallbacksAndMessages(null)
            TapService.instance?.setHold(false)
            vd?.release()
            reader?.close()
            projection?.stop()
            overlay?.let { wm?.removeView(it) }
            thread.quitSafely()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
