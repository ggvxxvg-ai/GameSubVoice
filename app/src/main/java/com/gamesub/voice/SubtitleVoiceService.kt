package com.gamesub.voice

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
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
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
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
        const val EXTRA_CONTRAST = "EXTRA_CONTRAST"
        private const val CHANNEL_ID = "game_sub_voice_v2"
        private const val NOTIFICATION_ID = 708
    }

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var subtitleBoxView: FrameLayout? = null
    private var controlBarView: LinearLayout? = null
    private var liveTickerView: TextView? = null
    private lateinit var boxParams: WindowManager.LayoutParams
    private lateinit var barParams: WindowManager.LayoutParams

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var isTtsReady = false
    @Volatile private var isReadingActive = true
    @Volatile private var isReconfiguring = false
    @Volatile private var lastSpeechStartMs = 0L
    @Volatile private var isSpeakingNow = false

    private var isBoxLocked = false
    private var lastSpokenText = ""
    private var pendingCandidateText = ""

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 320

    private var langCode = "AUTO"
    private var speechRate = 1.25f
    private var highContrastMode = true

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scanJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        captureThread = HandlerThread("SubCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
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
            langCode = intent.getStringExtra(EXTRA_LANG) ?: "AUTO"
            speechRate = intent.getFloatExtra(EXTRA_SPEED, 1.25f)
            highContrastMode = intent.getBooleanExtra(EXTRA_CONTRAST, true)

            setupRecognizer()
            initTtsEngine()
            setupOverlays()

            if (resultData != null && mediaProjection == null) {
                startScreenCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    // गेम खोलने पर Portrait <-> Landscape रोटेशन को अपने आप हैंडल करना
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.postDelayed({
            handleScreenResize()
        }, 250L)
    }

    private fun handleScreenResize() {
        val oldW = screenWidth
        val oldH = screenHeight
        updateScreenMetrics()
        if (oldW == screenWidth && oldH == screenHeight) return

        isReconfiguring = true
        try {
            imageReader?.close()
            imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
            virtualDisplay?.resize(screenWidth, screenHeight, screenDensity)
            virtualDisplay?.setSurface(imageReader?.surface)

            // नए ओरिएंटेशन (Landscape/Portrait) में बॉक्स को नीचे बीच में रीसेट करें
            subtitleBoxView?.let { box ->
                boxParams.width = (screenWidth * 0.78).toInt()
                boxParams.height = (screenHeight * 0.16).toInt().coerceAtLeast(110)
                boxParams.x = (screenWidth - boxParams.width) / 2
                boxParams.y = (screenHeight * 0.76).toInt()
                windowManager.updateViewLayout(box, boxParams)
            }
            updateLiveTicker("🔄 Screen resized (${screenWidth}x${screenHeight})")
        } catch (_: Exception) {
        } finally {
            isReconfiguring = false
        }
    }

    private fun updateScreenMetrics() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels.coerceAtLeast(320)
        screenHeight = metrics.heightPixels.coerceAtLeast(320)
        screenDensity = metrics.densityDpi
    }

    private fun setupRecognizer() {
        recognizer = if (langCode == "EN") {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } else {
            // Devanagari Recognizer एक साथ Hindi और English दोनों अक्षर पहचानता है
            TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }
    }

    // Anti-Freeze TTS इंजन (Watchdog के साथ)
    private fun initTtsEngine() {
        isTtsReady = false
        isSpeakingNow = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = if (langCode == "HI") Locale("hi", "IN") else Locale.US
                tts?.setSpeechRate(speechRate)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeakingNow = true
                        lastSpeechStartMs = System.currentTimeMillis()
                    }
                    override fun onDone(utteranceId: String?) {
                        isSpeakingNow = false
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeakingNow = false
                    }
                })
                isTtsReady = true
            }
        }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return

        subtitleBoxView = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1200FF00"))
                setStroke(4, Color.parseColor("#00E676"))
                cornerRadius = 12f
            }
        }

        val hintText = TextView(this).apply {
            text = "सबटाइटल पर रखें • नीचे कोने से साइज़ बदलें"
            textSize = 11f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            gravity = Gravity.CENTER
        }
        subtitleBoxView?.addView(hintText)

        val resizeHandle = TextView(this).apply {
            text = "↘"
            textSize = 16f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00E676"))
            setPadding(14, 2, 14, 2)
        }
        subtitleBoxView?.addView(
            resizeHandle,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )

        val boxFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        boxParams = WindowManager.LayoutParams(
            (screenWidth * 0.80).toInt(),
            (screenHeight * 0.15).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            boxFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.10).toInt()
            y = (screenHeight * 0.74).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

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
                    boxParams.x = (initX + (event.rawX - touchX).toInt()).coerceIn(0, screenWidth - 100)
                    boxParams.y = (initY + (event.rawY - touchY).toInt()).coerceIn(0, screenHeight - 60)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                else -> false
            }
        }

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
                    boxParams.width = (initW + (event.rawX - touchX).toInt()).coerceIn(180, screenWidth)
                    boxParams.height = (initH + (event.rawY - touchY).toInt()).coerceIn(70, screenHeight / 2)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(subtitleBoxView, boxParams)

        // ऊपर फ्लोटिंग कंट्रोल बार + Live Ticker
        val barContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        controlBarView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9181818"))
                cornerRadius = 32f
                setStroke(2, Color.parseColor("#66FFFFFF"))
            }
            setPadding(18, 8, 18, 8)
        }

        val btnToggleRead = TextView(this).apply {
            text = "⏸ Pause"
            setTextColor(Color.parseColor("#00E676"))
            textSize = 12f
            setPadding(10, 4, 14, 4)
            setOnClickListener {
                isReadingActive = !isReadingActive
                text = if (isReadingActive) "⏸ Pause" else "▶ Read"
                if (!isReadingActive) {
                    tts?.stop()
                    isSpeakingNow = false
                    updateLiveTicker("⏸ Paused")
                } else {
                    lastSpokenText = ""
                    updateLiveTicker("👀 Scanning...")
                }
            }
        }

        val btnLock = TextView(this).apply {
            text = "🔓 Lock"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(10, 4, 14, 4)
            setOnClickListener {
                isBoxLocked = !isBoxLocked
                if (isBoxLocked) {
                    text = "🔒 Locked"
                    hintText.visibility = View.GONE
                    resizeHandle.visibility = View.GONE
                    boxParams.flags = boxParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    text = "🔓 Lock"
                    hintText.visibility = View.VISIBLE
                    resizeHandle.visibility = View.VISIBLE
                    boxParams.flags = boxParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                windowManager.updateViewLayout(subtitleBoxView, boxParams)
            }
        }

        // One-Tap Reset बटन (अगर भारी गेम के कारण कभी वॉइस अटके)
        val btnReset = TextView(this).apply {
            text = "↻ Reset"
            setTextColor(Color.parseColor("#FFD54F"))
            textSize = 12f
            setPadding(10, 4, 14, 4)
            setOnClickListener {
                lastSpokenText = ""
                pendingCandidateText = ""
                handleScreenResize()
                initTtsEngine()
                updateLiveTicker("↻ Engine Reset Done")
            }
        }

        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            setPadding(10, 4, 8, 4)
            setOnClickListener { stopSelf() }
        }

        controlBarView?.addView(btnToggleRead)
        controlBarView?.addView(btnLock)
        controlBarView?.addView(btnReset)
        controlBarView?.addView(btnClose)

        liveTickerView = TextView(this).apply {
            text = "👀 Subtitles का इंतज़ार..."
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = 650
            setTextColor(Color.parseColor("#E0F2F1"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3000000"))
                cornerRadius = 16f
            }
            setPadding(16, 4, 16, 4)
        }

        barContainer.addView(controlBarView)
        barContainer.addView(liveTickerView)

        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 24
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        windowManager.addView(barContainer, barParams)
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        updateScreenMetrics()
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SubCaptureDisplayV2",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            captureHandler
        )

        startAutoScanLoop()
    }

    private fun startAutoScanLoop() {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            while (isActive) {
                try {
                    // TTS Watchdog: अगर वॉइस 6.5 सेकंड से ज़्यादा अटक जाए तो ऑटो-रीस्टार्ट करें
                    if (isSpeakingNow && (System.currentTimeMillis() - lastSpeechStartMs > 6500L)) {
                        withContext(Dispatchers.Main) {
                            initTtsEngine()
                            updateLiveTicker("⚡ TTS Auto-Recovered")
                        }
                    }

                    if (isReadingActive && isTtsReady && !isReconfiguring) {
                        val cropped = captureSubtitleBoxBitmap()
                        if (cropped != null) {
                            val processed = if (highContrastMode) enhanceBitmapForOcr(cropped) else cropped
                            // 1.2 सेकंड का टाइमआउट ताकि भारी गेम पर कभी न अटके
                            val rawText = withTimeoutOrNull(1200L) { runOcr(processed) } ?: ""
                            if (processed !== cropped) processed.recycle()
                            cropped.recycle()

                            val cleanText = cleanSubtitleText(rawText)
                            if (isValidSubtitle(cleanText) && isNewDialogue(cleanText, lastSpokenText)) {
                                // 1-फ्रेम स्टेबिलिटी चेक ताकि आधे-अधूरे एनिमेटेड अक्षर न बोले जाएँ
                                if (cleanText == pendingCandidateText || cleanText.length > 18) {
                                    lastSpokenText = cleanText
                                    pendingCandidateText = ""
                                    speakOut(cleanText)
                                    updateLiveTicker("🔊 $cleanText")
                                } else {
                                    pendingCandidateText = cleanText
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // किसी भी एक फ्रेम की त्रुटि से लूप को रुकने न दें
                }
                delay(350L)
            }
        }
    }

    private fun captureSubtitleBoxBitmap(): Bitmap? {
        if (isReconfiguri
