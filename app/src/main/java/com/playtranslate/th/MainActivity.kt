package com.playtranslate.th

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var rgSourceLang: RadioGroup
    private lateinit var rgEngine: RadioGroup
    private lateinit var rbJapanese: RadioButton
    private lateinit var rbEnglish: RadioButton
    private lateinit var rbOffline: RadioButton
    private lateinit var rbGemini: RadioButton
    private lateinit var etApiKey: EditText
    private lateinit var projectionManager: MediaProjectionManager

    private val prefs by lazy { getSharedPreferences("playtranslate_prefs", MODE_PRIVATE) }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveSettings()
            val serviceIntent = Intent(this, FloatingService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "ยกเลิกสิทธิ์จับภาพหน้าจอ", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        rgSourceLang = findViewById(R.id.rgSourceLang)
        rgEngine = findViewById(R.id.rgEngine)
        rbJapanese = findViewById(R.id.rbJapanese)
        rbEnglish = findViewById(R.id.rbEnglish)
        rbOffline = findViewById(R.id.rbOffline)
        rbGemini = findViewById(R.id.rbGemini)
        etApiKey = findViewById(R.id.etApiKey)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        restoreSettings()
        requestNotificationPermissionIfNeeded()
        downloadOfflineModel(getSelectedSourceLang())

        rgSourceLang.setOnCheckedChangeListener { _, _ ->
            saveSettings()
            downloadOfflineModel(getSelectedSourceLang())
        }

        rgEngine.setOnCheckedChangeListener { _, _ ->
            saveSettings()
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            saveSettings()
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                Toast.makeText(this, "กรุณาเปิดสิทธิ์แสดงทับแอปอื่นก่อน", Toast.LENGTH_LONG).show()
            } else {
                captureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, FloatingService::class.java))
            Toast.makeText(this, "ปิดปุ่มลอยแล้ว", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun getSelectedSourceLang(): String =
        if (rbEnglish.isChecked) TranslateLanguage.ENGLISH else TranslateLanguage.JAPANESE

    private fun saveSettings() {
        prefs.edit()
            .putString("source_lang", getSelectedSourceLang())
            .putBoolean("use_gemini", rbGemini.isChecked)
            .putString("gemini_api_key", etApiKey.text.toString().trim())
            .apply()
    }

    private fun restoreSettings() {
        val lang = prefs.getString("source_lang", TranslateLanguage.JAPANESE)
        if (lang == TranslateLanguage.ENGLISH) rbEnglish.isChecked = true else rbJapanese.isChecked = true

        val useGemini = prefs.getBoolean("use_gemini", false)
        if (useGemini) rbGemini.isChecked = true else rbOffline.isChecked = true

        etApiKey.setText(prefs.getString("gemini_api_key", ""))
    }

    private fun downloadOfflineModel(sourceLang: String) {
        val label = if (sourceLang == TranslateLanguage.ENGLISH) "EN → TH" else "JP → TH"
        tvStatus.text = "กำลังเช็คโมเดลออฟไลน์ ($label)..."
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(TranslateLanguage.THAI)
            .build()
        val translator = Translation.getClient(options)
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                tvStatus.text = "พร้อมใช้งาน • โมเดลออฟไลน์ $label โหลดเรียบร้อย"
                translator.close()
            }
            .addOnFailureListener {
                tvStatus.text = "โหลดโมเดล $label ไม่สำเร็จ (ต้องต่อเน็ตครั้งแรกเพื่อโหลดไฟล์)"
                translator.close()
            }
    }
}
