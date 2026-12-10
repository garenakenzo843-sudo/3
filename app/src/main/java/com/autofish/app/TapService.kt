package com.autofish.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * วิธีแตะแบบใหม่ (ไม่ต่อ stroke สั้น ๆ แล้ว เพราะบนบางเครื่องถูกระบบยกเลิกเกือบครึ่ง):
 *  - กดค้าง  = ส่ง stroke ยาว (20 วินาที) ครั้งเดียว นิ้วจึงกดต่อเนื่องจริง
 *  - ปล่อย   = ส่งการแตะสั้น 1ms ที่จุดเดิม ซึ่งระบบจะยกเลิกการกดค้างให้ทันที
 *             (dispatchGesture ยกเลิกท่าทางที่ค้างอยู่เสมอ)
 *  - ง้างเบ็ด = holdFor(): กด 1 ครั้งตามเวลาที่กำหนดแล้วนิ้วยกเองตามธรรมชาติ
 */
class TapService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TapService? = null
        private const val HOLD_MS = 20000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var px = 500f
    private var py = 400f
    @Volatile private var nx = 500f
    @Volatile private var ny = 400f
    @Volatile private var rx = 500f
    @Volatile private var ry = 400f

    @Volatile private var want = false
    @Volatile private var down = false
    private var gen = 0
    private var lastPress = 0L

    // ตัวนับไว้วินิจฉัย: ส่งสำเร็จ / ถูกยกเลิก / ถูกปฏิเสธ
    @Volatile var okCount = 0
    @Volatile var cancelCount = 0
    @Volatile var rejectCount = 0

    val isDown: Boolean get() = down

    fun resetCounters() {
        okCount = 0
        cancelCount = 0
        rejectCount = 0
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    /** จุดกดค้าง/จุดแตะปล่อย (มีผลตอนเริ่มกดครั้งถัดไป) */
    fun setPoint(x: Float, y: Float) {
        nx = x
        ny = y
        rx = x
        ry = y
    }

    /** เรียกได้จากทุก thread, เรียกซ้ำทุกเฟรมได้ */
    fun setHold(hold: Boolean) {
        if (hold == want) {
            if (hold && !down) main.post { if (want && !down) press() }   // นิ้วหลุด -> กดใหม่
            return
        }
        want = hold
        main.post { if (want) press() else release() }
    }

    /** ง้างเบ็ด: กดที่จุด (x,y) นาน ms มิลลิวินาที แล้วนิ้วยกเอง */
    fun holdFor(x: Float, y: Float, ms: Long) {
        main.post {
            want = false
            down = false
            fire(x, y, ms) { }
        }
    }

    private fun fire(x: Float, y: Float, dur: Long, onEnd: () -> Unit) {
        val g = ++gen
        val p = Path().apply { moveTo(x, y) }
        val s = GestureDescription.StrokeDescription(p, 0, dur, false)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(s).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (g != gen) return
                    okCount++
                    onEnd()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (g != gen) return
                    cancelCount++
                    onEnd()
                }
            },
            main
        )
        if (!ok) {
            rejectCount++
            onEnd()
        }
    }

    private fun press() {
        if (down) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPress < 30) {                 // กันยิงถี่เกินไป
            main.postDelayed({ if (want && !down) press() }, 30)
            return
        }
        lastPress = now
        px = nx
        py = ny
        down = true
        fire(px, py, HOLD_MS) {
            down = false
            if (want) main.postDelayed({ if (want && !down) press() }, 30)
        }
    }

    private fun release() {
        if (!down) return
        down = false
        fire(rx, ry, 1) { }      // แตะสั้นที่จุดเดิม = ยกเลิกการกดค้าง
    }
}
