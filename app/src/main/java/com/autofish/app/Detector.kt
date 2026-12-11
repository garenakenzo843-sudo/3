package com.autofish.app

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * bar = NaN ถ้าหาหลอดไม่เจอ (แต่ยังเห็นเส้นปลา)
 * trackL/trackR = ขอบซ้าย/ขวาของรางที่หลอดเลื่อนอยู่ (NaN ถ้าหาไม่ได้)
 */
class Detection(
    val bar: Double,
    val width: Double,
    val fish: Double?,
    val trackL: Double = Double.NaN,
    val trackR: Double = Double.NaN
) {
    val hasBar: Boolean get() = !bar.isNaN()
}

/** หาหลอด (ขาว หรือสีอื่นถ้าเกมเปลี่ยนสีตอนปลาหลุด) และเส้นปลา (RGB 67,75,91) ในแถบล่างจอ */
object Detector {
    private const val MR = 67
    private const val MG = 75
    private const val MB = 91
    private const val TOL = 10
    private const val WHITE = 225
    private const val DARK = 55      // ช่องสีสูงสุดต่ำกว่านี้ = พื้นรางมืด

    // ตำแหน่งหลอดล่าสุดที่เห็นชัด (ใช้สแกนหาหลอดต่อเมื่อสีหลอดเปลี่ยน)
    private var lastCx = -1.0
    private var lastY = -1
    private var lastW = 0.0

    fun reset() {
        lastCx = -1.0
        lastY = -1
        lastW = 0.0
    }

    private fun maxCh(row: ByteArray, px: Int, i: Int): Int {
        val o = i * px
        return max(row[o].toInt() and 0xFF, max(row[o + 1].toInt() and 0xFF, row[o + 2].toInt() and 0xFF))
    }

    private fun isMarker(row: ByteArray, px: Int, i: Int): Boolean {
        val o = i * px
        val r = row[o].toInt() and 0xFF
        val g = row[o + 1].toInt() and 0xFF
        val b = row[o + 2].toInt() and 0xFF
        return abs(r - MR) <= TOL && abs(g - MG) <= TOL && abs(b - MB) <= TOL
    }

    private fun readRow(buf: ByteBuffer, rowStride: Int, px: Int, w: Int, y: Int): ByteArray {
        val arr = ByteArray(w * px)
        buf.position(y * rowStride)
        buf.get(arr, 0, arr.size)
        return arr
    }

    /** สแกนหาหลอดจาก "ไม่มืด" รอบจุดกลางเดิม (ใช้ตอนหลอดเปลี่ยนสีจนหาด้วยสีขาวไม่เจอ) */
    private fun scanBar(row: ByteArray, px: Int, w: Int, cx: Int): IntArray? {
        var i0 = cx.coerceIn(0, w - 1)
        if (maxCh(row, px, i0) < DARK) {
            var found = -1
            for (d in 1..12) {
                if (i0 - d >= 0 && maxCh(row, px, i0 - d) >= DARK) {
                    found = i0 - d
                    break
                }
                if (i0 + d < w && maxCh(row, px, i0 + d) >= DARK) {
                    found = i0 + d
                    break
                }
            }
            if (found < 0) return null
            i0 = found
        }
        var l = i0
        var gap = 0
        var i = i0 - 1
        while (i >= 0) {
            if (maxCh(row, px, i) >= DARK) {
                l = i
                gap = 0
            } else {
                gap++
                if (gap > 3) break
            }
            i--
        }
        var r = i0
        gap = 0
        i = i0 + 1
        while (i < w) {
            if (maxCh(row, px, i) >= DARK) {
                r = i
                gap = 0
            } else {
                gap++
                if (gap > 3) break
            }
            i++
        }
        return intArrayOf(l, r)
    }

    /** วิ่งจากขอบหลอดออกไปตามพื้นรางมืดจนเจอขอบราง (เส้นปลานับเป็นพื้นราง) */
    private fun scanTrack(row: ByteArray, px: Int, w: Int, start: Int, dir: Int): Double {
        var i = start + dir
        var edge = start
        var bright = 0
        while (i in 0 until w) {
            if (maxCh(row, px, i) < DARK || isMarker(row, px, i)) {
                edge = i
                bright = 0
            } else {
                bright++
                if (bright >= 3) return edge.toDouble()
            }
            i += dir
        }
        return Double.NaN
    }

    fun detect(
        buf: ByteBuffer, rowStride: Int, pxStride: Int, w: Int, h: Int, allowFallback: Boolean
    ): Detection? {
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
        val rowWhite = IntArray(y1 - y0)
        val row = ByteArray(bw * pxStride)
        for (y in y0 until y1) {
            buf.position(y * rowStride + x0 * pxStride)
            buf.get(row, 0, row.size)
            var o = 0
            var rw = 0
            for (i in 0 until bw) {
                val r = row[o].toInt() and 0xFF
                val g = row[o + 1].toInt() and 0xFF
                val b = row[o + 2].toInt() and 0xFF
                if (r > WHITE && g > WHITE && b > WHITE) {
                    white[i]++
                    rw++
                } else if (abs(r - MR) <= TOL && abs(g - MG) <= TOL && abs(b - MB) <= TOL) {
                    mark[i]++
                }
                o += pxStride
            }
            rowWhite[y - y0] = rw
        }

        val minWhite = max(3, (0.025 * h).toInt())
        val minMark = max(3, (0.03 * h).toInt())
        val minBarW = max(10, (0.03 * h).toInt())
        var first = -1
        var last = -1
        for (i in 0 until bw) {
            if (white[i] >= minWhite) {
                if (first < 0) first = i
                last = i
            }
        }
        var barOk = first >= 0 && last - first >= minBarW
        var barL = -1
        var barR = -1
        if (barOk) {
            barL = x0 + first
            barR = x0 + last
            var mx = 0
            for (v in rowWhite) mx = max(mx, v)
            var ys = 0
            var yc = 0
            for (k in rowWhite.indices) {
                if (rowWhite[k] >= 0.6 * mx) {
                    ys += k
                    yc++
                }
            }
            lastY = y0 + (if (yc > 0) ys / yc else (y1 - y0) / 2)
            lastCx = (barL + barR) / 2.0
            lastW = (barR - barL).toDouble()
        } else if (allowFallback && lastY >= 0 && lastCx >= 0) {
            // หลอดไม่ขาวแล้ว (เช่นเปลี่ยนสีตอนปลาหลุด) -> สแกนหาจากความ "ไม่มืด" รอบจุดเดิม
            val rb = readRow(buf, rowStride, pxStride, w, lastY)
            val lr = scanBar(rb, pxStride, w, lastCx.toInt())
            if (lr != null) {
                val ww = (lr[1] - lr[0]).toDouble()
                if (ww >= minBarW && (lastW <= 0 || ww <= lastW * 1.3)) {
                    barL = lr[0]
                    barR = lr[1]
                    barOk = true
                    lastCx = (barL + barR) / 2.0
                }
            }
        }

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

        var tl = Double.NaN
        var tr = Double.NaN
        if (barOk && lastY >= 0) {
            val rb = readRow(buf, rowStride, pxStride, w, lastY)
            tl = scanTrack(rb, pxStride, w, barL, -1)
            tr = scanTrack(rb, pxStride, w, barR, 1)
        }
        return Detection(
            if (barOk) (barL + barR) / 2.0 else Double.NaN,
            if (barOk) (barR - barL).toDouble() else 0.0,
            fish, tl, tr
        )
    }
}
