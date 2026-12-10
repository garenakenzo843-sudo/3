package com.autofish.app

import kotlin.math.abs

/** ตัวคุมหลอด: วัดความเร็วแล้วคำนวณระยะเบรก (bang-bang แบบ time-optimal) */
object Controller {

    /**
     * ประมาณตำแหน่งปัจจุบัน (เรียบแล้ว) และความเร็วด้วย linear regression
     * h = รายการ [เวลา(วินาที), ตำแหน่ง(px)] เรียงตามเวลา, win = ช่วงเวลาที่ใช้ย้อนหลัง
     * คืนค่า [ตำแหน่ง, ความเร็ว px/s]
     */
    fun fit(h: List<DoubleArray>, win: Double): DoubleArray {
        val last = h.last()
        val tEnd = last[0]
        var n = 0
        var st = 0.0
        var sx = 0.0
        var stt = 0.0
        var stx = 0.0
        for (i in h.indices.reversed()) {
            val p = h[i]
            val t = p[0] - tEnd
            if (-t > win) break
            n++
            st += t
            sx += p[1]
            stt += t * t
            stx += t * p[1]
        }
        if (n < 3) return doubleArrayOf(last[1], 0.0)
        val den = n * stt - st * st
        if (abs(den) < 1e-12) return doubleArrayOf(last[1], 0.0)
        val v = (n * stx - st * sx) / den
        val x0 = (sx - v * st) / n
        return doubleArrayOf(x0, v)
    }

    /** true = กดค้าง (หลอดเร่งไปขวา), false = ปล่อย (หลอดเร่งไปซ้าย) */
    fun decide(
        bar: Double, bv: Double, fish: Double, fv: Double, prev: Boolean,
        aHold: Double, aRel: Double, latency: Double, margin: Double
    ): Boolean {
        val barP = bar + bv * latency
        val fishP = fish + fv * latency
        val bvP = bv + (if (prev) aHold else -aRel) * latency
        val e = fishP - barP          // + = ปลาอยู่ขวาของหลอด
        val w = bvP - fv              // + = หลอดวิ่งไปทางขวาเร็วกว่าปลา
        val brake = if (w > 0) w * w / (2 * aRel) else -w * w / (2 * aHold)
        val s = e - brake
        return when {
            s > margin -> true
            s < -margin -> false
            else -> prev
        }
    }
}
