package com.autofish.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var fCast: EditText
    private lateinit var fLat: EditText
    private lateinit var fWin: EditText
    private lateinit var fMin: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.load(this)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun label(s: String, size: Float = 15f) = TextView(this).apply {
            text = s
            textSize = size
            setPadding(0, pad / 2, 0, pad / 2)
        }
        fun button(s: String, f: () -> Unit) = Button(this).apply {
            text = s
            setOnClickListener { f() }
        }
        fun field(v: Double) = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(v.toString())
        }

        col.addView(label("Auto Fish", 24f))
        col.addView(
            label(
                "1) เปิด Accessibility ให้ Auto Fish\n" +
                    "   (ถ้าเปิดไม่ได้: ตั้งค่า > แอป > Auto Fish > ⋮ > อนุญาตการตั้งค่าที่ถูกจำกัด)\n" +
                    "2) อนุญาตแสดงแถบลอย\n" +
                    "3) กด \"เริ่ม\" แล้วเลือกแชร์ \"ทั้งหน้าจอ\"\n" +
                    "4) เปิด Roblox ถือเบ็ดไว้ จะเห็นปุ่มรูปกลมที่ขอบจอขวา (ลากย้ายได้) แตะเพื่อเปิดแผง แล้วกด ▶\n   แผงจะซ่อนเองหลังกด ▶ ปุ่มกลมเขียว = กำลังทำงาน, เทา = หยุด\n" +
                    "   ปุ่ม \"ตั้งง้าง\" บนแผง: กดแล้วลากวงแดงไปวางทับปุ่มง้างเบ็ดจริงของเกม แล้วกด ✓ล็อก (ทำครั้งเดียว)\n" +
                    "5) ครั้งแรกของแต่ละเบ็ด: กด \"วัด\" แล้วตกปลาเองหนึ่งรอบ"
            )
        )
        status = label("")
        col.addView(status)
        col.addView(button("1) เปิดหน้า Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(button("2) อนุญาตแถบลอย") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        col.addView(button("3) เริ่ม (ขอสิทธิ์จับภาพหน้าจอ)") { startCapture() })

        col.addView(label("ตั้งค่า", 18f))
        col.addView(label("เวลากดค้างง้างเบ็ด (วินาที)"))
        fCast = field(Cfg.castHold)
        col.addView(fCast)
        col.addView(label("ความหน่วง LATENCY (วินาที) - หลอดแกว่งเลยปลา ให้เพิ่ม"))
        fLat = field(Cfg.latency)
        col.addView(fLat)
        col.addView(label("หน้าต่างวัดความเร็ว (วินาที) - หลอดสั่น ให้เพิ่มเป็น 0.08"))
        fWin = field(Cfg.velWin)
        col.addView(fWin)
        col.addView(label("เวลาขั้นต่ำก่อนสลับกด/ปล่อย (วินาที) - ถ้ากด/ปล่อยรัวเกินไปให้เพิ่มเป็น 0.10"))
        fMin = field(Cfg.minDwell)
        col.addView(fMin)
        col.addView(button("บันทึกการตั้งค่า") { save() })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val a11y = if (TapService.instance != null) "✅" else "❌"
        val ov = if (Settings.canDrawOverlays(this)) "✅" else "❌"
        val svc = if (FishService.running) "✅" else "❌"
        status.text = "Accessibility: $a11y   แถบลอย: $ov   บริการ: $svc\n" +
            "(ถ้าปุ่มรูปหาย/บริการ ❌ ให้กดข้อ 3 เริ่มใหม่)\n" +
            "ฟิสิกส์ที่วัดได้: A_HOLD=${"%.2f".format(Cfg.aHold)}  A_REL=${"%.2f".format(Cfg.aRel)}"
    }

    private fun save() {
        fCast.text.toString().toDoubleOrNull()?.let { Cfg.castHold = it }
        fLat.text.toString().toDoubleOrNull()?.let { Cfg.latency = it }
        fWin.text.toString().toDoubleOrNull()?.let { Cfg.velWin = it }
        fMin.text.toString().toDoubleOrNull()?.let { Cfg.minDwell = it }
        Cfg.save(this)
        Toast.makeText(this, "บันทึกแล้ว", Toast.LENGTH_SHORT).show()
    }

    private fun startCapture() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "ต้องอนุญาตแถบลอยก่อน (ข้อ 2)", Toast.LENGTH_LONG).show()
            return
        }
        if (TapService.instance == null) {
            Toast.makeText(this, "ต้องเปิด Accessibility ก่อน (ข้อ 1)", Toast.LENGTH_LONG).show()
            return
        }
        save()
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, FishService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(
                this, "พร้อมแล้ว เปิด Roblox แล้วกด ▶ ที่แถบด้านบนจอ", Toast.LENGTH_LONG
            ).show()
            moveTaskToBack(true)
        }
    }
}
