package com.autofish.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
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
import android.provider.MediaStore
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
import java.util.Locale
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
    private var marker: View? = null
    private var markerLp: WindowManager.LayoutParams? = null
    private var mLeft = 0
    private var mTop = 0
    private var mSize = 0
    private var setBtn: Button? = null
    private var lastSwitch = 0.0
    private var barMiss = 0
    private var allFrames = 0
    private var lastBarW = 0.0
    private var noBarSince = -1.0
    private var noFishSince = -1.0
    private var trkL = Double.NaN
    private var trkR = Double.NaN
    private var obsMinLeft = Double.POSITIVE_INFINITY
    private var obsMaxRight = Double.NEGATIVE_INFINITY
    private var edgeMode = 0          // -1 = ปลาอยู่โซนซ้ายสุด (ปล่อยค้าง), +1 = โซนขวาสุด (กดค้าง)
    private val playLog = ArrayList<DoubleArray>()
    private var switchCount = 0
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
    private var lastFrameT = 0.0
    private val waitTimeout = Runnable {
        if (st == St.WAIT) {
            if (now() - lastFrameT > 3.0) say("ไม่ได้รับภาพหน้าจอ (หน้าจอนิ่ง?) แต่ยังง้างเบ็ดต่อ")
            startCast()
        }
    }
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

    private fun toast(msg: String) {
        ui.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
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

    // ---------------- วงแดงสำหรับกำหนดตำแหน่งปุ่มง้างเบ็ด ----------------
    private fun toggleMarker() {
        if (marker == null) showMarker() else hideMarker(true)
    }

    private fun showMarker() {
        if (marker != null) return
        refreshScreen()
        if (curW < curH) {
            Toast.makeText(this, "ต้องตั้งตำแหน่งตอนอยู่ในเกม (แนวนอน)", Toast.LENGTH_LONG).show()
            return
        }
        val dens = resources.displayMetrics.density
        mSize = (56 * dens).toInt()
        mLeft = (Cfg.castFx * curW - mSize / 2).toInt().coerceIn(0, max(0, curW - mSize))
        mTop = (Cfg.castFy * curH - mSize / 2).toInt().coerceIn(0, max(0, curH - mSize))
        val v = TextView(this).apply {
            text = "ง้าง"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66FF1744)
                setStroke((3 * dens).toInt(), 0xFFFF1744.toInt())
            }
        }
        val params = WindowManager.LayoutParams(
            mSize, mSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = mLeft
            y = mTop
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        v.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var downY = 0f
            var startL = 0
            var startT = 0

            override fun onTouch(view: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startL = mLeft
                        startT = mTop
                    }
                    MotionEvent.ACTION_MOVE -> {
                        mLeft = (startL + e.rawX - downX).toInt().coerceIn(0, max(0, curW - mSize))
                        mTop = (startT + e.rawY - downY).toInt().coerceIn(0, max(0, curH - mSize))
                        markerLp?.let {
                            it.x = mLeft
                            it.y = mTop
                            wm?.updateViewLayout(view, it)
                        }
                    }
                }
                return true
            }
        })
        wm?.addView(v, params)
        marker = v
        markerLp = params
        // ให้วงแดงอยู่ที่พิกัดจริงบนจอตรงกับที่บันทึกไว้
        correctToScreen(
            v, params,
            (Cfg.castFx * curW).toInt(), (Cfg.castFy * curH).toInt()
        ) {
            mLeft = params.x
            mTop = params.y
        }
        setBtn?.text = "✓ล็อก"
        say("ลากวงแดงไปวางบนปุ่มง้างเบ็ด แล้วกด ✓ล็อก")
    }

    private fun hideMarker(save: Boolean) {
        val v = marker ?: return
        if (save && curW > 0 && curH > 0) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            Cfg.castFx = (loc[0] + v.width / 2.0) / curW
            Cfg.castFy = (loc[1] + v.height / 2.0) / curH
            Cfg.save(this)
            say("บันทึกตำแหน่งปุ่มง้างแล้ว")
        }
        try {
            wm?.removeView(v)
        } catch (_: Exception) {
        }
        marker = null
        markerLp = null
        setBtn?.text = "ตั้งง้าง"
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
            setImageResource(R.drawable.bubble)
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
        val setB = btn("ตั้งง้าง") { toggleMarker() }
        setBtn = setB
        pnl.addView(setB)
        pnl.addView(btn("ลองง้าง") { h.post { testCast() } })
        pnl.addView(btn("วัด") { h.post { startCalib() } })
        pnl.addView(btn("✕") { stopSelf() })
        tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            text = "พร้อม - กด ▶"
            setPadding(16, 0, 8, 0)
            gravity = Gravity.CENTER_VERTICAL
            maxWidth = (300 * dens).toInt()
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
        Detector.reset()
        h.removeCallbacksAndMessages(null)
        setHold(false)
        barH.clear()
        fishH.clear()
        lostSince = -1.0
        seen = 0
    }

    /** ตั้งเวลาง้างเบ็ดด้วย timer (เดิมเช็กตอนมีภาพเข้า ซึ่งถ้าหน้าจอนิ่งจะไม่เคยง้าง) */
    private fun armWait(sec: Double) {
        h.removeCallbacks(waitTimeout)
        h.postDelayed(waitTimeout, (sec * 1000).toLong())
    }

    private fun startBot() {
        val tap = TapService.instance
        if (tap == null) {
            say("ยังไม่ได้เปิด Accessibility")
            return
        }
        tap.setPoint(screenW * 0.5f, screenH * 0.35f)
        ui.post { hideMarker(true) }
        resetPlay()
        st = St.WAIT
        armWait(1.5)
        say("เริ่มทำงาน")
        ui.post {
            Toast.makeText(this, "เริ่มแล้ว จะง้างเบ็ดใน 1.5 วินาที", Toast.LENGTH_SHORT).show()
        }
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
        if (TapService.instance == null) {
            st = St.IDLE
            say("ยังไม่ได้เปิด Accessibility")
            return
        }
        st = St.CASTING
        say("ง้างเบ็ด...")
        toast("ง้างเบ็ด")
        castNow {
            st = St.WAIT
            armWait(60.0)
            seen = 0
            say("รอปลากิน...")
        }
    }

    /** โชว์จุดแดงตรงที่จะกด 0.6 วิ แล้วกดค้างตามเวลาที่ตั้ง (นิ้วยกเอง) เสร็จแล้วเรียก done */
    private fun castNow(done: () -> Unit) {
        val tap = TapService.instance ?: return
        val x = (Cfg.castFx * screenW).toInt()
        val y = (Cfg.castFy * screenH).toInt()
        val ms = (Cfg.castHold * 1000).toLong()
        flashDot(x, y, 600)
        h.postDelayed({ tap.holdFor(x.toFloat(), y.toFloat(), ms) }, 700)
        h.postDelayed({ done() }, 700 + ms + 400)
    }

    /** ปุ่ม ลองง้าง: ทดสอบกดปุ่มง้างหนึ่งครั้งโดยไม่เริ่มบอท */
    private fun testCast() {
        if (TapService.instance == null) {
            say("ยังไม่ได้เปิด Accessibility")
            return
        }
        resetPlay()
        st = St.IDLE
        say("ลองง้าง: ดูว่าจุดแดงตรงปุ่มไหม")
        collapse()
        castNow { say("ลองง้างเสร็จ") }
    }

    /** ขยับ view ให้กึ่งกลางอยู่ที่พิกัดจริงบนจอ (ชดเชยรอยบาก/แถบระบบที่ทำให้พิกัดหน้าต่างเลื่อน) */
    private fun correctToScreen(
        v: View, p: WindowManager.LayoutParams, wantCx: Int, wantCy: Int, onFixed: () -> Unit
    ) {
        v.post {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val dx = (wantCx - v.width / 2) - loc[0]
            val dy = (wantCy - v.height / 2) - loc[1]
            if (dx != 0 || dy != 0) {
                p.x += dx
                p.y += dy
                try {
                    wm?.updateViewLayout(v, p)
                } catch (_: Exception) {
                }
            }
            onFixed()
        }
    }

    private fun flashDot(cx: Int, cy: Int, ms: Long) {
        ui.post {
            val dens = resources.displayMetrics.density
            val d = (28 * dens).toInt()
            val v = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFFFF1744.toInt())
                }
            }
            val p = WindowManager.LayoutParams(
                d, d,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = cx - d / 2
                y = cy - d / 2
                alpha = 0.6f
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            try {
                wm?.addView(v, p)
                correctToScreen(v, p, cx, cy) {}
                ui.postDelayed({
                    try {
                        wm?.removeView(v)
                    } catch (_: Exception) {
                    }
                }, ms)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- ประมวลผลทุกเฟรม ----------------
    private fun onFrame(img: Image) {
        lastFrameT = now()
        if (st == St.IDLE || st == St.CASTING || st == St.COOL) return
        val p = img.planes[0]
        lastH = img.height
        val d = Detector.detect(
            p.buffer, p.rowStride, p.pixelStride, img.width, img.height, st == St.PLAY
        )
        val t = now()
        val hasBar = d != null && d.hasBar
        // มินิเกมจริงต้องเห็นทั้งหลอดและเส้นปลา (กันของสีขาวอื่นบนจอ เช่นปุ่ม UI ทำให้เข้าใจผิดว่าเป็นหลอด)
        val isGame = hasBar && d?.fish != null
        when (st) {
            St.WAIT -> {
                if (isGame) seen++ else seen = 0
                if (seen >= 3) beginPlay(t)
            }
            St.PLAY -> play(d, t)
            St.CAL_WAIT -> {
                if (isGame) seen++ else seen = 0
                if (seen >= 3) beginCal(t)
            }
            St.CAL_RUN -> {
                if (d != null && d.hasBar) {
                    samples.add(doubleArrayOf(t - calStart, d.bar))
                    lastCalSeen = t
                } else if (t - lastCalSeen > 1.0) {
                    h.removeCallbacksAndMessages(null)   // มินิเกมจบก่อนวัดครบ ใช้ข้อมูลเท่าที่มี
                    finishCal()
                }
            }
            else -> {}
        }
    }

    private fun beginPlay(t: Double) {
        h.removeCallbacks(waitTimeout)
        st = St.PLAY
        barH.clear()
        fishH.clear()
        playLog.clear()
        frames = 0
        inside = 0
        vmax = 0.0
        t0 = t
        lostSince = -1.0
        noBarSince = -1.0
        noFishSince = -1.0
        trkL = Double.NaN
        trkR = Double.NaN
        obsMinLeft = Double.POSITIVE_INFINITY
        obsMaxRight = Double.NEGATIVE_INFINITY
        edgeMode = 0
        lastSwitch = t
        switchCount = 0
        barMiss = 0
        allFrames = 0
        lastBarW = 0.0
        toast("เจอมินิเกม")
        TapService.instance?.resetCounters()
        TapService.instance?.setPoint(screenW * 0.5f, screenH * 0.35f)
        say("มินิเกมเริ่ม")
    }

    private fun trim(l: ArrayList<DoubleArray>, t: Double) {
        while (l.size > 2 && t - l[0][0] > 0.5) l.removeAt(0)
    }

    private fun play(d: Detection?, t: Double) {
        if (d == null) {                       // ทั้งหลอดและเส้นปลาหาย
            if (lostSince < 0) lostSince = t
            if (t - lostSince > 0.3) setHold(false)
            if (t - lostSince > 1.0) endPlay(t)
            return
        }
        lostSince = -1.0
        allFrames++
        if (d.fish == null) {
            if (noFishSince < 0) noFishSince = t
            if (t - noFishSince > 1.5) {
                endPlay(t)
                return
            }
        } else {
            noFishSince = -1.0
        }
        if (d.hasBar) {
            noBarSince = -1.0
            barH.add(doubleArrayOf(t, d.bar))
            trim(barH, t)
            lastBarW = d.width
            obsMinLeft = min(obsMinLeft, d.bar - d.width / 2)
            obsMaxRight = max(obsMaxRight, d.bar + d.width / 2)
            if (!d.trackL.isNaN() && !d.trackR.isNaN()) {
                val len = d.trackR - d.trackL
                if (len >= 0.5 * lastH && len <= 1.0 * lastH) {     // ตรวจว่าเป็นความยาวรางที่สมเหตุสมผล
                    trkL = d.trackL
                    trkR = d.trackR
                }
            }
        } else {
            barMiss++                           // หลอดขาวหาย แต่ยังเห็นเส้นปลา -> คุมต่อด้วยค่าประมาณ
            if (noBarSince < 0) noBarSince = t
            if (t - noBarSince > 1.5) {
                endPlay(t)
                return
            }
        }
        if (d.fish != null) {
            fishH.add(doubleArrayOf(t, d.fish))
            trim(fishH, t)
        }
        if (barH.isEmpty() || fishH.isEmpty()) return
        val sinceBar = t - barH.last()[0]
        if (sinceBar > 0.5) {                  // หลอดหายนานเกินไป ไม่กล้าเดา
            setHold(false)
            return
        }

        val ch = lastH.toDouble()
        val b = Controller.fit(barH, Cfg.velWin)
        val f = Controller.fit(fishH, Cfg.velWin)
        val bx = b[0] + b[1] * sinceBar
        val fx = f[0] + f[1] * (t - fishH.last()[0])
        // เขตปลอดภัยกลางหลอด: ปลาคลาดจากกลางหลอดนิดหน่อยไม่ต้องรีบสลับ (ลดการกดรัว)
        val margin = max(0.004 * ch, min(0.03 * ch, 0.25 * lastBarW / 2))
        // โซนขอบราง: ถ้าดันหลอดไปสุดทางแล้วปลายังอยู่ในหลอดแน่ ๆ -> ค้างทางนั้นเลย ไม่ต้องกด/ปล่อยรัว
        val w = lastBarW
        if (w > 0 && !trkL.isNaN() && !trkR.isNaN()) {
            val tl = min(trkL, obsMinLeft)               // ใช้ค่าที่ปลอดภัยกว่า (ขอบรางกว้างกว่าที่เห็น)
            val tr = max(trkR, obsMaxRight)
            val safety = max(0.012 * ch, 0.35 * w)       // โซนขอบ = 65% ของความกว้างหลอดนับจากขอบราง (ทดสอบจำลองแล้วสลับน้อยลงโดยปลาไม่หลุดเพิ่ม)
            val lz0 = tl + w - safety                    // หลอดชิดซ้ายสุดครอบถึงตรงนี้
            val rz0 = tr - w + safety                    // หลอดชิดขวาสุดครอบตั้งแต่ตรงนี้
            if (lz0 > tl + 0.2 * w && lz0 < rz0) {
                val fp = fx + f[1] * 0.25                // ปลาในอีก 0.25 วิ
                val hy = 0.05 * w
                val lz = lz0 + (if (edgeMode == -1) hy else 0.0)
                val rz = rz0 - (if (edgeMode == 1) hy else 0.0)
                edgeMode = when {
                    fx <= lz && fp <= lz -> -1
                    fx >= rz && fp >= rz -> 1
                    else -> 0
                }
            } else {
                edgeMode = 0
            }
        } else {
            edgeMode = 0
        }
        var hold = when (edgeMode) {
            -1 -> false
            1 -> true
            else -> Controller.decide(
                bx, b[1], fx, f[1], holdNow,
                Cfg.aHold * ch, Cfg.aRel * ch, Cfg.latency, margin
            )
        }
        // ไม่สลับถี่กว่าที่ระบบแตะทำตามได้
        if (hold != holdNow && t - lastSwitch < Cfg.minDwell) hold = holdNow
        if (hold != holdNow) {
            lastSwitch = t
            switchCount++
        }
        setHold(hold)

        frames++
        if (abs(fx - bx) <= lastBarW / 2) inside++
        vmax = max(vmax, abs(b[1]))
        if (playLog.size < 6000) {
            playLog.add(
                doubleArrayOf(
                    t - t0, bx, b[1], fx, f[1],
                    if (hold) 1.0 else 0.0,
                    if (TapService.instance?.isDown == true) 1.0 else 0.0,
                    if (d.hasBar) 1.0 else 0.0,
                    edgeMode.toDouble()
                )
            )
        }
        if (t - lastUi > 0.25) {
            lastUi = t
            say("หลอด ${bx.toInt()} | ปลา ${fx.toInt()} ${if (hold) "▶" else "◀"}")
        }
    }

    private fun endPlay(t: Double) {
        setHold(false)
        st = St.COOL
        Detector.reset()
        val dur = t - t0 - 1.0
        val tap = TapService.instance
        val ok = tap?.okCount ?: 0
        val cancel = tap?.cancelCount ?: 0
        val reject = tap?.rejectCount ?: 0
        if (frames > 10 && dur > 0) {
            val pct = inside * 100 / frames
            val fps = (frames / dur).toInt()
            val sps = (switchCount / dur).toInt()
            val miss = barMiss * 100 / max(1, allFrames)
            val v = vmax / lastH
            say(
                "จบ: ในหลอด $pct% | สลับ $sps/วิ | หลอดหาย $miss% | " +
                    "v≈${"%.1f".format(v)}/s | $fps fps | แตะ ok$ok/ยกเลิก$cancel/ปฏิเสธ$reject"
            )
        } else {
            say("จบ")
        }
        writeLog(
            "capH=$lastH aHold=${Cfg.aHold} aRel=${Cfg.aRel} latency=${Cfg.latency} " +
                "velWin=${Cfg.velWin} minDwell=${Cfg.minDwell} frames=$allFrames barMiss=$barMiss " +
                "tap_ok=$ok tap_cancel=$cancel tap_reject=$reject " +
                "trkL=$trkL trkR=$trkR obsL=$obsMinLeft obsR=$obsMaxRight barW=$lastBarW"
        )
        h.postDelayed({ startCast() }, 1500)
    }

    /** บันทึกข้อมูลมินิเกมล่าสุดไว้ที่ Download/autofish_log.csv (ส่งให้ผู้พัฒนาช่วยวิเคราะห์ได้) */
    private fun writeLog(header: String) {
        if (playLog.isEmpty()) return
        try {
            val sb = StringBuilder()
            sb.append("# ").append(header).append('\n')
            sb.append("t,bar,bar_v,fish,fish_v,hold_cmd,touch_down,bar_seen,edge\n")
            for (r in playLog) {
                sb.append(
                    String.format(
                        Locale.US, "%.3f,%.1f,%.1f,%.1f,%.1f,%d,%d,%d,%d\n",
                        r[0], r[1], r[2], r[3], r[4], r[5].toInt(), r[6].toInt(), r[7].toInt(), r[8].toInt()
                    )
                )
            }
            val bytes = sb.toString().toByteArray()
            val name = "autofish_log.csv"
            if (Build.VERSION.SDK_INT >= 29) {
                val uriBase = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                contentResolver.delete(uriBase, "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name))
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val uri = contentResolver.insert(uriBase, cv)
                if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                java.io.File(getExternalFilesDir(null), name).writeBytes(bytes)
            }
        } catch (_: Exception) {
        }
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

    private var lastCalSeen = 0.0

    private fun beginCal(t: Double) {
        st = St.CAL_RUN
        samples.clear()
        switches.clear()
        calStart = t
        lastCalSeen = t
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

    /** ประมาณความเร่ง a จาก x(t) ≈ c0 + c1*t + (a/2)*t^2 ด้วย least squares (ต้องมีอย่างน้อย 5 จุด) */
    private fun fitAccel(pts: List<DoubleArray>): Double? {
        if (pts.size < 5) return null
        val tm = pts.sumOf { it[0] } / pts.size
        val sm = DoubleArray(5)
        val r = DoubleArray(3)
        for (p in pts) {
            val t = p[0] - tm
            var pw = 1.0
            for (k in 0..4) {
                sm[k] += pw
                if (k < 3) r[k] += p[1] * pw
                pw *= t
            }
        }
        val m = arrayOf(
            doubleArrayOf(sm[0], sm[1], sm[2], r[0]),
            doubleArrayOf(sm[1], sm[2], sm[3], r[1]),
            doubleArrayOf(sm[2], sm[3], sm[4], r[2])
        )
        for (c in 0..2) {
            var piv = c
            for (rr in c + 1..2) if (abs(m[rr][c]) > abs(m[piv][c])) piv = rr
            if (abs(m[piv][c]) < 1e-12) return null
            val tmp = m[c]
            m[c] = m[piv]
            m[piv] = tmp
            for (rr in c + 1..2) {
                val f = m[rr][c] / m[c][c]
                for (cc in c..3) m[rr][cc] -= f * m[c][cc]
            }
        }
        return 2 * (m[2][3] / m[2][2])
    }

    private fun finishCal() {
        if (st != St.CAL_RUN) return
        setHold(false)
        st = St.IDLE
        setBubble(cIdle)
        val ah = ArrayList<Double>()
        val ar = ArrayList<Double>()
        for (k in 1 until switches.size) {
            val ts = switches[k][0]
            val isHold = switches[k][1] > 0.5
            val pts = samples.filter { it[0] >= ts + 0.05 && it[0] <= ts + 0.34 }
            val a = fitAccel(pts) ?: continue
            if (isHold) ah.add(abs(a)) else ar.add(abs(a))
        }
        fun pct75(l: List<Double>): Double {
            val s = l.sorted()
            return s[min(s.size - 1, (s.size * 0.75).toInt())]
        }
        val span = if (samples.isNotEmpty()) samples.last()[0] else 0.0
        val fps = if (span > 0) (samples.size / span).toInt() else 0
        val ok = ah.size >= 2 && ar.size >= 2
        if (ok) {
            Cfg.aHold = pct75(ah) / lastH
            Cfg.aRel = pct75(ar) / lastH
            Cfg.save(this)
            say("วัดเสร็จ A=${"%.1f".format(Cfg.aHold)}/${"%.1f".format(Cfg.aRel)} กด ▶")
        } else {
            say(
                "วัดไม่สำเร็จ: เก็บภาพได้ ${samples.size} จุด (~$fps fps) " +
                    "ใช้ได้ กด${ah.size}/ปล่อย${ar.size} ลองใหม่"
            )
        }
        writeCalLog(
            "capH=$lastH ok=$ok fps=$fps usable_hold=${ah.size} usable_rel=${ar.size} " +
                "aHold=${Cfg.aHold} aRel=${Cfg.aRel}"
        )
    }

    private fun writeCalLog(header: String) {
        try {
            val sb = StringBuilder("# ").append(header).append('\n')
            for (w in switches) {
                sb.append(String.format(Locale.US, "S,%.3f,%d\n", w[0], w[1].toInt()))
            }
            for (p in samples) {
                sb.append(String.format(Locale.US, "B,%.3f,%.1f\n", p[0], p[1]))
            }
            val bytes = sb.toString().toByteArray()
            val name = "autofish_cal.csv"
            if (Build.VERSION.SDK_INT >= 29) {
                val uriBase = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                contentResolver.delete(uriBase, "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name))
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val uri = contentResolver.insert(uriBase, cv)
                if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                java.io.File(getExternalFilesDir(null), name).writeBytes(bytes)
            }
        } catch (_: Exception) {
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
            marker?.let { wm?.removeView(it) }
            thread.quitSafely()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
