package com.autofish.app

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * bar = NaN ถ้าหาหลอดไม่เจอ (แต่ยังเห็นเส้นปลา)
 * trackL/trackR = ขอบซ้าย/ขวาของรางที่หลอดเลื่อนอยู่ (หน่วยพิกเซลของภาพที่จับ)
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

/**
 * ตรวจจับหลอด+เส้นปลาแบบ "ไม่พึ่งสี" (ใช้ได้กับหลอดทุกเบ็ด ทุกสี):
 *  1) หาสีพื้นรางจากสีมืดที่พบมากที่สุดในแถวกลางราง
 *  2) ส่วนที่สีต่างจากพื้นรางและอยู่ในรางคือหลอด (ก้อนกว้าง) หรือเส้นปลา (ก้อนแคบ)
 *  3) ถ้าเส้นปลาอยู่ในหลอด หาด้วยความเป็น "เส้นแคบ" ที่สูงเต็มแถบ (เทียบแถวบน/ล่างของหลอด)
 *  4) จำขอบรางไว้ เผื่อหลอดชิดปลายรางจนบังพื้นรางด้านนั้น
 * ทดสอบกับภาพหลอด 6 แบบ (ขาว/เขียว/ฟ้า/แดงเข้ม/ดำ) คลาดเคลื่อน ≤ 2 พิกเซล
 */
object Detector {
    private const val DARK_MAX = 75

    private var memL = Double.NaN
    private var memR = Double.NaN

    fun reset() {
        memL = Double.NaN
        memR = Double.NaN
    }

    private class Prof(val r: DoubleArray, val g: DoubleArray, val b: DoubleArray)

    /** สีเฉลี่ยของแต่ละคอลัมน์ในช่วงแถว ya..yb (คอลัมน์ x0 ถึง x0+n-1) */
    private fun profile(
        buf: ByteBuffer, rowStride: Int, px: Int, h: Int, x0: Int, n: Int, ya: Int, yb: Int
    ): Prof {
        val y0 = max(0, ya)
        val y1 = min(h - 1, yb)
        val sr = IntArray(n)
        val sg = IntArray(n)
        val sb = IntArray(n)
        val row = ByteArray(n * px)
        for (y in y0..y1) {
            buf.position(y * rowStride + x0 * px)
            buf.get(row, 0, row.size)
            var o = 0
            for (i in 0 until n) {
                sr[i] += row[o].toInt() and 0xFF
                sg[i] += row[o + 1].toInt() and 0xFF
                sb[i] += row[o + 2].toInt() and 0xFF
                o += px
            }
        }
        val cnt = max(1, y1 - y0 + 1).toDouble()
        return Prof(
            DoubleArray(n) { sr[it] / cnt },
            DoubleArray(n) { sg[it] / cnt },
            DoubleArray(n) { sb[it] / cnt }
        )
    }

    private fun l1(a: Prof, i: Int, b: Prof, j: Int): Double =
        abs(a.r[i] - b.r[j]) + abs(a.g[i] - b.g[j]) + abs(a.b[i] - b.b[j])

    private fun median(v: DoubleArray): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sortedArray()
        return s[s.size / 2]
    }

    private fun regionMean(
        buf: ByteBuffer, rowStride: Int, px: Int, h: Int, xs: Int, xe: Int, ya: Int, yb: Int
    ): DoubleArray {
        val p = profile(buf, rowStride, px, h, xs, xe - xs, ya, yb)
        var r = 0.0
        var g = 0.0
        var b = 0.0
        for (i in p.r.indices) {
            r += p.r[i]
            g += p.g[i]
            b += p.b[i]
        }
        val c = max(1, p.r.size).toDouble()
        return doubleArrayOf(r / c, g / c, b / c)
    }

    private fun dist(a: DoubleArray, b: DoubleArray): Double =
        abs(a[0] - b[0]) + abs(a[1] - b[1]) + abs(a[2] - b[2])

    @Suppress("UNUSED_PARAMETER")
    fun detect(
        buf: ByteBuffer, rowStride: Int, pxStride: Int, w: Int, h: Int, allowFallback: Boolean
    ): Detection? {
        val cx = w / 2
        val half = (0.5 * h).toInt()
        val x0 = max(0, cx - half)
        val x1 = min(w, cx + half)
        val n = x1 - x0
        if (n < 50 || h < 100) return null

        // ---- โปรไฟล์สีตามแนวนอนที่แถวกลางราง ----
        val ya = (0.842 * h).toInt()
        val yb = (0.850 * h).toInt()
        val p = profile(buf, rowStride, pxStride, h, x0, n, ya, yb)

        // ---- สีพื้นราง = สีมืดที่พบมากที่สุด ----
        val dark = BooleanArray(n)
        var darkCount = 0
        val keys = IntArray(n) { -1 }
        val counts = HashMap<Int, Int>()
        for (i in 0 until n) {
            val mx = max(p.r[i], max(p.g[i], p.b[i]))
            if (mx < DARK_MAX) {
                dark[i] = true
                darkCount++
                val k = (p.r[i] / 12).toInt() * 10000 + (p.g[i] / 12).toInt() * 100 + (p.b[i] / 12).toInt()
                keys[i] = k
                counts[k] = (counts[k] ?: 0) + 1
            }
        }
        if (darkCount < 0.25 * h) return null
        var bestKey = -1
        var bestCnt = 0
        for ((k, c) in counts) {
            if (c > bestCnt || (c == bestCnt && k < bestKey)) {
                bestKey = k
                bestCnt = c
            }
        }
        val selIdx = ArrayList<Int>()
        for (i in 0 until n) if (dark[i] && keys[i] == bestKey) selIdx.add(i)
        if (selIdx.isEmpty()) return null
        val t = doubleArrayOf(
            median(DoubleArray(selIdx.size) { p.r[selIdx[it]] }),
            median(DoubleArray(selIdx.size) { p.g[selIdx[it]] }),
            median(DoubleArray(selIdx.size) { p.b[selIdx[it]] })
        )
        val dd = DoubleArray(n) {
            abs(p.r[it] - t[0]) + abs(p.g[it] - t[1]) + abs(p.b[it] - t[2])
        }
        val noise = median(DoubleArray(selIdx.size) { dd[selIdx[it]] })
        val thr = max(14.0, 3 * noise)
        val trackLike = BooleanArray(n) { dd[it] <= thr }

        // ---- ช่วงที่เป็นพื้นรางยาว ๆ -> ขอบราง ----
        val minRun = (0.03 * h).toInt()
        var lExt = -1
        var rExt = -1
        var s = -1
        for (i in 0..n) {
            val m = i < n && trackLike[i]
            if (m && s < 0) {
                s = i
            } else if (!m && s >= 0) {
                if (i - s >= minRun) {
                    if (lExt < 0) lExt = s
                    rExt = i - 1
                }
                s = -1
            }
        }
        if (lExt < 0) return null

        val tlen = rExt - lExt + 1
        val tol = (0.04 * h).toInt()
        val full = tlen >= 0.55 * h && tlen <= 0.97 * h &&
            abs((lExt + rExt) / 2.0 + x0 - cx) <= 0.06 * h
        if (full) {
            memL = lExt + x0.toDouble()
            memR = rExt + x0.toDouble()
        } else if (!memL.isNaN() &&
            lExt + x0 >= memL - tol && rExt + x0 <= memR + tol &&
            (abs(lExt + x0 - memL) <= tol || abs(rExt + x0 - memR) <= tol)
        ) {
            // ปลายรางข้างหนึ่งถูกหลอดบังอยู่ -> ใช้ขอบรางที่จำไว้
            lExt = max(0, (memL - x0).toInt())
            rExt = min(n - 1, (memR - x0).toInt())
        } else {
            return null
        }

        // ---- ยืนยันว่าเป็นราง: แถวรางต้องต่างจากแถวเหนือ/ใต้ราง ที่ปลายราง ----
        val wnd = max(4, (0.04 * h).toInt())
        val inset = (0.01 * h).toInt()
        var contrast = 0.0
        for (xa in intArrayOf(lExt + inset, rExt - inset - wnd)) {
            if (xa < 0 || xa + wnd > n) continue
            val xs = x0 + xa
            val core = regionMean(buf, rowStride, pxStride, h, xs, xs + wnd, ya, yb)
            val above = regionMean(buf, rowStride, pxStride, h, xs, xs + wnd, (0.790 * h).toInt(), (0.800 * h).toInt())
            val below = regionMean(buf, rowStride, pxStride, h, xs, xs + wnd, (0.875 * h).toInt(), (0.885 * h).toInt())
            contrast = max(contrast, min(dist(core, above), dist(core, below)))
        }
        if (contrast < 25) return null

        // ---- ก้อนที่ต่างจากพื้นราง (รวมก้อนที่ห่างกันไม่เกิน gap) ----
        val gap = max(2, (0.012 * h).toInt())
        val cs = ArrayList<IntArray>()
        var cStart = -1
        var cLast = -1
        for (i in lExt..rExt) {
            if (!trackLike[i]) {
                if (cStart < 0) cStart = i
                cLast = i
            } else if (cStart >= 0 && i - cLast > gap) {
                cs.add(intArrayOf(cStart, cLast))
                cStart = -1
            }
        }
        if (cStart >= 0) cs.add(intArrayOf(cStart, cLast))

        var barIdx = -1
        var bestW = 0
        for (k in cs.indices) {
            val wd = cs[k][1] - cs[k][0] + 1
            if (wd > bestW) {
                bestW = wd
                barIdx = k
            }
        }
        val bar: IntArray? = if (barIdx >= 0 && bestW >= 0.05 * h) cs[barIdx] else null

        // ---- เส้นปลา: ก้อนแคบนอกหลอด (ต้องต่างจากพื้นรางชัดเจน) ----
        var marker = Double.NaN
        for (k in cs.indices) {
            if (bar != null && k == barIdx) continue
            val c = cs[k]
            val wd = c[1] - c[0] + 1
            if (wd > 0.03 * h) continue
            var mxd = 0.0
            for (i in c[0]..c[1]) mxd = max(mxd, dd[i])
            if (mxd >= 40) {
                marker = (c[0] + c[1]) / 2.0
                break
            }
        }

        // ---- เส้นปลาอยู่ในหลอด: หาเส้นแคบที่สูงเต็ม (เทียบแถวบนและแถวล่างของหลอด) ----
        if (bar != null && marker.isNaN()) {
            val sp = max(3, (0.012 * h).toInt())
            val p1 = profile(buf, rowStride, pxStride, h, x0, n, (0.826 * h).toInt(), (0.832 * h).toInt())
            val p2 = profile(buf, rowStride, pxStride, h, x0, n, (0.858 * h).toInt(), (0.864 * h).toInt())
            val sc = DoubleArray(n)
            var bi = -1
            var bv = 0.0
            for (i in (bar[0] + sp)..(bar[1] - sp)) {
                if (i - sp < 0 || i + sp >= n) continue
                val s1 = min(l1(p1, i, p1, i - sp), l1(p1, i, p1, i + sp))
                val s2 = min(l1(p2, i, p2, i - sp), l1(p2, i, p2, i + sp))
                val v = min(s1, s2)
                sc[i] = v
                if (v > bv) {
                    bv = v
                    bi = i
                }
            }
            if (bi >= 0 && bv >= 25) {
                val lo = max(bar[0], bi - sp)
                val hi = min(bar[1], bi + sp)
                var sw = 0.0
                var sx = 0.0
                for (i in lo..hi) {
                    sw += sc[i]
                    sx += sc[i] * i
                }
                if (sw > 0) marker = sx / sw
            }
        }

        val fish: Double? = if (marker.isNaN()) null else x0 + marker
        if (bar == null && fish == null) return null
        val margin = 0.012 * h
        return Detection(
            if (bar != null) x0 + (bar[0] + bar[1]) / 2.0 else Double.NaN,
            if (bar != null) (bar[1] - bar[0]).toDouble() else 0.0,
            fish,
            x0 + lExt - margin,
            x0 + rExt + margin
        )
    }
}
