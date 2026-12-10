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
 * จำลองการ "แตะค้าง" ด้วยการต่อ stroke สั้น ๆ (SEG มิลลิวินาที) ไปเรื่อย ๆ
 * ปล่อย = ส่ง stroke สุดท้ายแบบ willContinue=false
 * มี watchdog: ถ้าระบบไม่ตอบกลับนานเกิน 400ms จะรีเซ็ตแล้วเริ่มใหม่ (กันค้างแล้ว "หยุดแตะ")
 */
class TapService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TapService? = null
        private const val SEG = 40L
    }

    private val main = Handler(Looper.getMainLooper())
    private var px = 500f
    private var py = 400f
    @Volatile private var nx = 500f
    @Volatile private var ny = 400f

    @Volatile private var want = false
    @Volatile private var active = false
    private var ending = false
    private var last: GestureDescription.StrokeDescription? = null
    private var gen = 0
    @Volatile private var lastDispatch = 0L

    // ตัวนับไว้วินิจฉัย: ส่งสำเร็จ / ถูกยกเลิก / ถูกปฏิเสธ
    @Volatile var okCount = 0
    @Volatile var cancelCount = 0
    @Volatile var rejectCount = 0

    val isDown: Boolean get() = active && !ending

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

    /** จุดใหม่จะมีผลตอนเริ่มแตะครั้งถัดไป (ไม่เปลี่ยนกลางการแตะค้าง) */
    fun setPoint(x: Float, y: Float) {
        nx = x
        ny = y
    }

    /** เรียกได้จากทุก thread, เรียกซ้ำทุกเฟรมได้ */
    fun setHold(hold: Boolean) {
        if (hold == want && (!hold || active)) {
            if (active && SystemClock.uptimeMillis() - lastDispatch > 400) {
                main.post { recover() }
            }
            return
        }
        want = hold
        main.post { if (want && !active) begin() }
    }

    private fun recover() {
        if (!active || SystemClock.uptimeMillis() - lastDispatch <= 400) return
        gen++
        active = false
        ending = false
        if (want) begin()
    }

    private fun path(): Path = Path().apply { moveTo(px, py) }

    private fun begin() {
        px = nx
        py = ny
        active = true
        ending = false
        send(GestureDescription.StrokeDescription(path(), 0, SEG, true))
    }

    private fun send(s: GestureDescription.StrokeDescription) {
        last = s
        val g = ++gen
        lastDispatch = SystemClock.uptimeMillis()
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(s).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (g != gen) return
                    okCount++
                    next()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (g != gen) return
                    cancelCount++
                    active = false
                    ending = false
                    if (want) begin()
                }
            },
            main
        )
        if (!ok) {
            rejectCount++
            active = false
            ending = false
        }
    }

    private fun next() {
        if (ending) {                       // stroke สุดท้ายจบแล้ว = นิ้วยกแล้ว
            active = false
            ending = false
            if (want) begin()
            return
        }
        val prev = last ?: return
        if (want) {
            send(prev.continueStroke(path(), 0, SEG, true))
        } else {
            ending = true
            send(prev.continueStroke(path(), 0, 1, false))
        }
    }
}
