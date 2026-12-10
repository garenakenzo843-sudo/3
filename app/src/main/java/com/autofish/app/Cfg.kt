package com.autofish.app

import android.content.Context

/** ค่าตั้งค่า (เก็บถาวรใน SharedPreferences). ความเร่ง A มีหน่วย "ความสูงจอ / วินาที²" เพื่อไม่ขึ้นกับความละเอียดจอ */
object Cfg {
    var castHold = 1.5      // วินาทีที่กดค้างเพื่อง้างเบ็ด
    var latency = 0.14      // ความหน่วงรวม (จับภาพ + ส่งแตะ + เกม) วินาที
    var velWin = 0.05       // หน้าต่างวัดความเร็ว (วินาที)
    var minDwell = 0.07     // เวลาขั้นต่ำก่อนสลับกด/ปล่อย (กันรัวเกินที่ระบบแตะทำตามไม่ทัน)
    var aHold = 2.3         // ความเร่งไปขวาตอนกดค้าง (วัดด้วยปุ่ม "วัด")
    var aRel = 2.3          // ความเร่งไปซ้ายตอนปล่อย
    var castFx = 0.5        // ตำแหน่งปุ่มง้างเบ็ด (สัดส่วนของความกว้างจอ แนวนอน)
    var castFy = 0.35       // ตำแหน่งปุ่มง้างเบ็ด (สัดส่วนของความสูงจอ)

    fun load(c: Context) {
        val p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        castHold = p.getFloat("castHold", 1.5f).toDouble()
        latency = p.getFloat("latency", 0.14f).toDouble()
        velWin = p.getFloat("velWin", 0.05f).toDouble()
        minDwell = p.getFloat("minDwell", 0.07f).toDouble()
        aHold = p.getFloat("aHold", 2.3f).toDouble()
        aRel = p.getFloat("aRel", 2.3f).toDouble()
        castFx = p.getFloat("castFx", 0.5f).toDouble()
        castFy = p.getFloat("castFy", 0.35f).toDouble()
    }

    fun save(c: Context) {
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putFloat("castHold", castHold.toFloat())
            .putFloat("latency", latency.toFloat())
            .putFloat("velWin", velWin.toFloat())
            .putFloat("minDwell", minDwell.toFloat())
            .putFloat("aHold", aHold.toFloat())
            .putFloat("aRel", aRel.toFloat())
            .putFloat("castFx", castFx.toFloat())
            .putFloat("castFy", castFy.toFloat())
            .apply()
    }
}
