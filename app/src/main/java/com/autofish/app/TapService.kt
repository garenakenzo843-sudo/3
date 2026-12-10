package com.autofish.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * จำลองการ "แตะค้าง" ด้วยการต่อ stroke สั้น ๆ (SEG มิลลิวินาที) ไปเรื่อย ๆ
 * ปล่อย = ส่ง stroke สุดท้ายแบบ willContinue=false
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

    @Volatile private var want = false
    @Volatile private var active = false
    private var ending = false
    private var last: GestureDescription.StrokeDescription? = null

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    fun setPoint(x: Float, y: Float) {
        px = x
        py = y
    }

    /** เรียกได้จากทุก thread, เรียกซ้ำทุกเฟรมได้ */
    fun setHold(hold: Boolean) {
        if (hold == want && (!hold || active)) return
        want = hold
        main.post { if (want && !active) begin() }
    }

    private fun path(): Path = Path().apply { moveTo(px, py) }

    private fun begin() {
        active = true
        ending = false
        send(GestureDescription.StrokeDescription(path(), 0, SEG, true))
    }

    private fun send(s: GestureDescription.StrokeDescription) {
        last = s
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(s).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    next()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    active = false
                    ending = false
                    if (want) begin()
                }
            },
            main
        )
        if (!ok) {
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
