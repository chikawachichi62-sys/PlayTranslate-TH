package com.playtranslate.th

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.view.*
import android.widget.ImageView
import android.widget.Toast
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private var floatingButton: ImageView? = null
    private var overlayView: TranslationOverlayView? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var screenDensity = 320
    private var isTranslating = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val recognizer = TextRecognition.getClient(
        JapaneseTextRecognizerOptions.Builder().build()
    )
    private var offlineTranslator: Translator? = null
    private var currentSourceLang: String = TranslateLanguage.JAPANESE

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post { stopSelf() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification()
        refreshTranslatorFromPrefs()

        releaseCaptureResources()
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(projectionCallback, mainHandler)
        setupVirtualDisplay()

        if (floatingButton == null) {
            setupFloatingButton()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenWidth
        val oldH = screenHeight
        updateScreenMetrics()
        if (oldW != screenWidth || oldH != screenHeight) {
            clearOverlay()
            if (mediaProjection != null) {
                virtualDisplay?.release()
                imageReader?.close()
                setupVirtualDisplay()
            }
        }
    }

    private fun updateScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
            screenDensity = resources.displayMetrics.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
            screenDensity = metrics.densityDpi
        }
    }

    private fun refreshTranslatorFromPrefs() {
        val prefs = getSharedPreferences("playtranslate_prefs", MODE_PRIVATE)
        val sourceLang = prefs.getString("source_lang", TranslateLanguage.JAPANESE)
            ?: TranslateLanguage.JAPANESE
        if (offlineTranslator == null || currentSourceLang != sourceLang) {
            offlineTranslator?.close()
            currentSourceLang = sourceLang
            offlineTranslator = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(sourceLang)
                    .setTargetLanguage(TranslateLanguage.THAI)
                    .build()
            )
        }
    }

    private fun startForegroundNotification() {
        val channelId = "playtranslate_channel"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "PlayTranslate Service",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("PlayTranslate กำลังทำงาน")
            .setContentText("แตะปุ่มลอยเพื่อแปลหน้าจอ")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupFloatingButton() {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E62563EB"))
            setStroke(3, Color.parseColor("#66FFFFFF"))
        }
        floatingButton = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_search)
            setColorFilter(Color.WHITE)
            background = bg
            setPadding(30, 30, 30, 30)
            elevation = 12f
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            136, 136, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 32
            y = 320
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        floatingButton?.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(floatingButton, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && !isTranslating) {
                        if (overlayView != null) {
                            clearOverlay()
                        } else {
                            captureAndTranslate()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(floatingButton, params)
    }

    private fun setupVirtualDisplay() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PlayTranslateDisplay",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun setButtonBusy(busy: Boolean) {
        isTranslating = busy
        val bg = floatingButton?.background as? GradientDrawable
        bg?.setColor(if (busy) Color.parseColor("#E6D97706") else Color.parseColor("#E62563EB"))
    }

    private fun captureAndTranslate() {
        refreshTranslatorFromPrefs()
        setButtonBusy(true)
        imageReader?.acquireLatestImage()?.close()
        floatingButton?.visibility = View.INVISIBLE

        acquireFrameWithRetry(attemptsLeft = 4)
    }

    private fun acquireFrameWithRetry(attemptsLeft: Int) {
        mainHandler.postDelayed({
            val image = imageReader?.acquireLatestImage()
            if (image == null) {
                if (attemptsLeft > 1) {
                    acquireFrameWithRetry(attemptsLeft - 1)
                } else {
                    floatingButton?.visibility = View.VISIBLE
                    setButtonBusy(false)
                    Toast.makeText(this, "จับภาพไม่ทัน ลองแตะอีกครั้ง", Toast.LENGTH_SHORT).show()
                }
                return@postDelayed
            }

            floatingButton?.visibility = View.VISIBLE
            val bitmap = try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * screenWidth
                val rawBitmap = Bitmap.createBitmap(
                    screenWidth + rowPadding / pixelStride,
                    screenHeight,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                if (rowPadding > 0) {
                    val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, screenWidth, screenHeight)
                    rawBitmap.recycle()
                    cropped
                } else {
                    rawBitmap
                }
            } finally {
                image.close()
            }

            val inputImage = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    bitmap.recycle()
                    val blocks = visionText.textBlocks
                        .mapNotNull { block ->
                            val rect = block.boundingBox ?: return@mapNotNull null
                            val clean = block.text.replace("\n", " ").trim()
                            if (clean.isEmpty()) null else Pair(rect, clean)
                        }

                    if (blocks.isEmpty()) {
                        setButtonBusy(false)
                        Toast.makeText(this, "ไม่พบข้อความบนหน้าจอ", Toast.LENGTH_SHORT).show()
                        return@addOnSuccessListener
                    }

                    translateBlocks(blocks)
                }
                .addOnFailureListener {
                    bitmap.recycle()
                    setButtonBusy(false)
                    Toast.makeText(this, "อ่านข้อความบนจอไม่สำเร็จ", Toast.LENGTH_SHORT).show()
                }
        }, 140)
    }

    private fun translateBlocks(blocks: List<Pair<Rect, String>>) {
        val prefs = getSharedPreferences("playtranslate_prefs", MODE_PRIVATE)
        val useGemini = prefs.getBoolean("use_gemini", false)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()

        if (useGemini && apiKey.isNotEmpty()) {
            translateWithGeminiBatch(blocks, apiKey)
        } else {
            translateWithOfflineMlKit(blocks)
        }
    }

    private fun translateWithOfflineMlKit(blocks: List<Pair<Rect, String>>) {
        val translator = offlineTranslator ?: run {
            setButtonBusy(false)
            return
        }
        val results = arrayOfNulls<Pair<Rect, String>>(blocks.size)
        var pending = blocks.size

        blocks.forEachIndexed { idx, (rect, rawText) ->
            translator.translate(rawText)
                .addOnSuccessListener { translated ->
                    results[idx] = Pair(rect, translated)
                }
                .addOnFailureListener {
                    results[idx] = Pair(rect, rawText)
                }
                .addOnCompleteListener {
                    pending--
                    if (pending == 0) {
                        setButtonBusy(false)
                        showOverlay(results.filterNotNull())
                    }
                }
        }
    }

    private fun translateWithGeminiBatch(blocks: List<Pair<Rect, String>>, apiKey: String) {
        ioExecutor.execute {
            try {
                val inputArray = JSONArray()
                blocks.forEach { (_, text) -> inputArray.put(text) }

                val prompt = "Translate each item in this JSON array into natural, concise Thai suitable for game/manga dialogue. Return ONLY a JSON array of translated strings in the exact same order and length.\n" + inputArray.toString()

                val body = JSONObject().apply {
                    put("contents", JSONArray().put(
                        JSONObject().put("parts", JSONArray().put(
                            JSONObject().put("text", prompt)
                        ))
                    ))
                    put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
                }

                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 20000
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    doOutput = true
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }

                if (conn.responseCode in 200..299) {
                    val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(responseText)
                    val rawJson = root.getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                        .trim()
                    val translatedArr = JSONArray(rawJson)
                    val mapped = blocks.mapIndexed { idx, (rect, orig) ->
                        val th = if (idx < translatedArr.length()) translatedArr.optString(idx, orig) else orig
                        Pair(rect, th)
                    }
                    mainHandler.post {
                        setButtonBusy(false)
                        showOverlay(mapped)
                    }
                } else {
                    mainHandler.post {
                        Toast.makeText(this, "Gemini API ขัดข้อง สลับใช้โหมดออฟไลน์แทน", Toast.LENGTH_SHORT).show()
                        translateWithOfflineMlKit(blocks)
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "ต่อเน็ตไม่สำเร็จ สลับใช้โหมดออฟไลน์แทน", Toast.LENGTH_SHORT).show()
                    translateWithOfflineMlKit(blocks)
                }
            }
        }
    }

    private fun showOverlay(items: List<Pair<Rect, String>>) {
        clearOverlay()
        overlayView = TranslationOverlayView(this, items) {
            clearOverlay()
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(overlayView, params)
    }

    private fun clearOverlay() {
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
            overlayView = null
        }
    }

    private fun releaseCaptureResources() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onDestroy() {
        super.onDestroy()
        clearOverlay()
        floatingButton?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
            floatingButton = null
        }
        releaseCaptureResources()
        offlineTranslator?.close()
        recognizer.close()
        ioExecutor.shutdownNow()
    }
}

class TranslationOverlayView(
    context: Context,
    private val items: List<Pair<Rect, String>>,
    private val onTapDismiss: () -> Unit
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E614161D")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 12f
        val maxW = (width - 24).coerceAtLeast(160)

        for ((rect, text) in items) {
            val targetWidth = max(rect.width(), min(320, maxW)).coerceAtMost(maxW)
            var fontSize = min(40f, max(24f, rect.height() * 0.42f))
            var layout = buildLayout(text, targetWidth, fontSize)

            while (layout.height > rect.height() + 48 && fontSize > 22f) {
                fontSize -= 3f
                layout = buildLayout(text, targetWidth, fontSize)
            }

            val boxW = targetWidth.toFloat()
            val boxH = max(rect.height().toFloat(), layout.height.toFloat())
            val left = rect.left.toFloat().coerceIn(pad, (width - boxW - pad).coerceAtLeast(pad))
            val top = rect.top.toFloat().coerceIn(pad, (height - boxH - pad).coerceAtLeast(pad))

            val bgRect = RectF(left - pad, top - pad, left + boxW + pad, top + boxH + pad)
            canvas.drawRoundRect(bgRect, 14f, 14f, bgPaint)
            canvas.drawRoundRect(bgRect, 14f, 14f, borderPaint)

            canvas.save()
            val textOffsetY = top + (boxH - layout.height) / 2f
            canvas.translate(left, textOffsetY)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, widthPx: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, widthPx.coerceAtLeast(60))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(2f, 1.05f)
            .setIncludePad(false)
            .build()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            onTapDismiss()
            return true
        }
        return super.onTouchEvent(event)
    }
}
