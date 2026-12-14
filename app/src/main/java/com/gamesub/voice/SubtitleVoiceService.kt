package com.gamesub.voice

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.util.DisplayMetrics
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.coroutines.resume

class SubtitleVoiceService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        const val EXTRA_LANG = "EXTRA_LANG"
        const val EXTRA_SPEED = "EXTRA_SPEED"
        private const val CHANNEL_ID = "game_sub_voice_channel"
        private const val NOTIFICATION_ID = 707
    }

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var subtitleBoxView: FrameLayout? = null
    private var controlBarView: LinearLayout? = null
    private lateinit var boxParams: WindowManager.LayoutParams
    private lateinit var barParams: WindowManager.LayoutParams

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var isReadingActive = true
    private var isBoxLocked = false
    private var lastSpokenText = ""

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 320

    private var langCode = "EN"
    private var speechRate = 1.25f

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scanJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        updateScreenMetrics()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        if (intent?.action == ACTION_START) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            langCode = intent.getStringExtra(EXTRA_LANG) ?: "EN"
            speechRate = intent.getFloatExtra(EXTRA_SPEED, 1.25f)

            setupRecognizerAndTts()
            setupOverlays()

            if (resultData != null) {
                startScreenCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun updateScreenMetrics() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
    }

    private fun setupRecognizerAndTts() {
        recognizer = if (langCode == "HI") {
            TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        } else {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = if (langCode == "HI") Locale("hi", "IN") else Locale.US
                tts?.setSpeechRate(speechRate)
                isTtsReady = true
            }
        }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return

        // 1. रिसाइज़ेबल सबटाइटल कैप्चर बॉक्स (हरे बॉर्डर वाला)
        subtitleBoxView = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1400FF00"))
                setStroke(4, Color.parseColor("#00E676"))
                cornerRadius = 12f
            }
        }

        val hintText = TextView(this).apply {
            text = "सबटाइटल एरिया (खींचें / नीचे से बड़ा करें)"
            textSize = 11f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            gravity = Gravity.CENTER
        }
        subtitleBoxView?.addView(hintText)

        // कोने में Resize Handle
        val resizeHandle = TextView(this).apply {
            text = "↘"
            textSize = 16f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00E676"))
            setPadding(12, 2, 12, 2)
        }
        val handleParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        )
        subtitleBoxView?.addView(resizeHandle, handleParams)

        boxParams = WindowManager.LayoutParams(
            (screenWidth * 0.80).toInt(),
            (screenHeight * 0.14).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.10).toInt()
            y = (screenHeight * 0.72).toInt()
        }

        // बॉक्स को मूव करने का टच लिसनर
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        subtitleBoxView?.setOnTouchListener { _, event ->
            if (isBoxLocked) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = boxParams.x
                    initY = boxParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    boxParams.x = initX + (event.rawX - touchX).toInt()
                    boxParams.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                else -> false
            }
        }

        // बॉक्स का साइज़ बदलने का टच लिसनर
        var initW = 0
        var initH = 0
        resizeHandle.setOnTouchListener { _, event ->
            if (isBoxLocked) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initW = boxParams.width
                    initH = boxParams.height
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    boxParams.width = (initW + (event.rawX - touchX).toInt()).coerceAtLeast(180)
                    boxParams.height = (initH + (event.rawY - touchY).toInt()).coerceAtLeast(70)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(subtitleBoxView, boxParams)

        // 2. ऊपर छोटा फ्लोटिंग कंट्रोल बार (Pause/Play, Lock, Close)
        controlBarView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E1E1E"))
                cornerRadius = 32f
                setStroke(2, Color.parseColor("#55FFFFFF"))
            }
            setPadding(20, 10, 20, 10)
        }

        val btnToggleRead = TextView(this).apply {
            text = "⏸ Pause"
            setTextColor(Color.parseColor("#00E676"))
            textSize = 13f
            setPadding(12, 4, 16, 4)
            setOnClickListener {
                isReadingActive = !isReadingActive
                text = if (isReadingActive) "⏸ Pause" else "▶ Read"
                if (!isReadingActive) tts?.stop()
            }
        }

        val btnLock = TextView(this).apply {
            text = "🔓 Lock Box"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(12, 4, 16, 4)
            setOnClickListener {
                isBoxLocked = !isBoxLocked
                if (isBoxLocked) {
                    text = "🔒 Locked"
                    hintText.visibility = View.GONE
                    resizeHandle.visibility = View.GONE
                    // लॉक होने पर टच सीधे गेम/मूवी के पास जाएगा
                    boxParams.flags = boxParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    text = "🔓 Lock Box"
                    hintText.visibility = View.VISIBLE
                    resizeHandle.visibility = View.VISIBLE
                    boxParams.flags = boxParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                windowManager.updateViewLayout(subtitleBoxView, boxParams)
            }
        }

        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            setPadding(12, 4, 8, 4)
            setOnClickListener { stopSelf() }
        }

        controlBarView?.addView(btnToggleRead)
        controlBarView?.addView(btnLock)
        controlBarView?.addView(btnClose)

        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 40
        }

        windowManager.addView(controlBarView, barParams)
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        updateScreenMetrics()
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SubCaptureDisplay",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )

        startAutoScanLoop()
    }

    private fun startAutoScanLoop() {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            while (isActive) {
                if (isReadingActive && isTtsReady) {
                    val cropped = captureSubtitleBoxBitmap()
                    if (cropped != null) {
                        val rawText = runOcr(cropped)
                        cropped.recycle()

                        val cleanText = cleanSubtitleText(rawText)
                        if (cleanText.length >= 3 && isNewDialogue(cleanText, lastSpokenText)) {
                            lastSpokenText = cleanText
                            speakOut(cleanText)
                        }
                    }
                }
                delay(400L) // हर 0.4 सेकंड में सबटाइटल चेक
            }
        }
    }

    private fun captureSubtitleBoxBitmap(): Bitmap? {
        val box = subtitleBoxView ?: return null
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val fullBitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)

            val loc = IntArray(2)
            box.getLocationOnScreen(loc)

            val safeX = loc[0].coerceIn(0, fullBitmap.width - 10)
            val safeY = loc[1].coerceIn(0, fullBitmap.height - 10)
            val safeW = box.width.coerceAtMost(fullBitmap.width - safeX)
            val safeH = box.height.coerceAtMost(fullBitmap.height - safeY)

            if (safeW <= 10 || safeH <= 10) {
                fullBitmap.recycle()
                null
            } else {
                val cropped = Bitmap.createBitmap(fullBitmap, safeX, safeY, safeW, safeH)
                fullBitmap.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private suspend fun runOcr(bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result.text)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("")
                }
        }

    private fun cleanSubtitleText(raw: String): String {
        return raw.replace("\n", " ")
            .replace(Regex("\\[.*?\\]|\\(.*?\\)"), "") // [Music] या (Sighs) जैसे टैग हटाना
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isNewDialogue(current: String, previous: String): Boolean {
        if (previous.isEmpty()) return true
        val normCurr = current.lowercase().trim()
        val normPrev = previous.lowercase().trim()
        if (normCurr == normPrev) return false

        val currWords = normCurr.split(" ").filter { it.isNotBlank() }.toSet()
        val prevWords = normPrev.split(" ").filter { it.isNotBlank() }.toSet()
        if (currWords.isEmpty()) return false

        val common = currWords.intersect(prevWords).size
        val similarity = common.toFloat() / maxOf(currWords.size, prevWords.size)
        return similarity < 0.70f
    }

    private fun speakOut(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                ).build()
            audioManager.requestAudioFocus(req)
        }
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sub_voice_id")
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Subtitle Voice Reader",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("GameSub Voice चल रहा है")
            .setContentText("गेम या मूवी के सबटाइटल्स लाइव पढ़े जा रहे हैं")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
    }

    override fun onDestroy() {
        scanJob?.cancel()
        serviceScope.cancel()
        tts?.stop()
        tts?.shutdown()
        if (::recognizer.isInitialized) recognizer.close()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        subtitleBoxView?.let { windowManager.removeView(it) }
        controlBarView?.let { windowManager.removeView(it) }
        super.onDestroy()
    }
}
