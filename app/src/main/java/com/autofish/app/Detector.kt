package com.autofish.app

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** bar = NaN ถ้าหาหลอดขาวไม่เจอ (แต่ยังเห็นเส้นปลา) */
class Detection(val bar: Double, val width: Double, val fish: Double?) {
    val hasBar: Boolean get() = !bar.isNaN()
}

/** หาหลอดขาว (พิกเซลสว่าง) และเส้นปลา (สี RGB 67,75,91) ในแถบด้านล่างของจอ */
object Detector {
    private const val MR = 67
    private const val MG = 75
    private const val MB = 91
    private const val TOL = 10
    private const val WHITE = 225

    fun detect(buf: ByteBuffer, rowStride: Int, pxStride: Int, w: Int, h: Int): Detection? {
        val cx = w / 2
        val half = (0.55 * h).toInt()
        val x0 = max(0, cx - half)
        val x1 = min(w, cx + half)
        val y0 = (0.78 * h).toInt()
        val y1 = (0.90 * h).toInt()
        val bw = x1 - x0
        if (bw <= 0 || y1 <= y0) return null

        val white = IntArray(bw)
        val mark = IntArray(bw)
        val row = ByteArray(bw * pxStride)
        for (y in y0 until y1) {
            buf.position(y * rowStride + x0 * pxStride)
            buf.get(row, 0, row.size)
            var o = 0
            for (i in 0 until bw) {
                val r = row[o].toInt() and 0xFF
                val g = row[o + 1].toInt() and 0xFF
                val b = row[o + 2].toInt() and 0xFF
                if (r > WHITE && g > WHITE && b > WHITE) {
                    white[i]++
                } else if (abs(r - MR) <= TOL && abs(g - MG) <= TOL && abs(b - MB) <= TOL) {
                    mark[i]++
                }
                o += pxStride
            }
        }

        val minWhite = max(3, (0.025 * h).toInt())
        val minMark = max(3, (0.03 * h).toInt())
        var first = -1
        var last = -1
        for (i in 0 until bw) {
            if (white[i] >= minWhite) {
                if (first < 0) first = i
                last = i
            }
        }
        val barOk = first >= 0 && last - first >= max(10, (0.03 * h).toInt())

        var sum = 0.0
        var cnt = 0
        for (i in 0 until bw) {
            if (mark[i] >= minMark) {
                sum += i
                cnt++
            }
        }
        val fish = if (cnt > 0) x0 + sum / cnt else null
        if (!barOk && fish == null) return null
        return Detection(
            if (barOk) x0 + (first + last) / 2.0 else Double.NaN,
            if (barOk) (last - first).toDouble() else 0.0,
            fish
        )
    }
}
