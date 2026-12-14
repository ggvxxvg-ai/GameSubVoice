package com.gamesub.voice

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

class SubtitleVoiceService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        private const val CHANNEL_ID = "game_sub_voice_v44"
        private const val NOTIFICATION_ID = 744
    }

    private data class DialogueLine(val speaker: String, val line: String)
    private data class VoiceCast(val pitch: Float, val rateFactor: Float)

    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val frameLock = Any()
    private var cachedFullBitmap: Bitmap? = null
    @Volatile private var totalFramesReceived = 0L
    @Volatile private var lastFrameCopyMs = 0L

    private var subtitleBoxView: FrameLayout? = null
    private var barContainerView: LinearLayout? = null
    private var controlBarLayout: LinearLayout? = null
    private var btnToggleView: TextView? = null
    private var liveTickerView: TextView? = null
    private lateinit var boxParams: WindowManager.LayoutParams
    private lateinit var barParams: WindowManager.LayoutParams

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var isTtsReady = false
    @Volatile private var isReadingActive = true
    @Volatile private var isReconfiguring = false
    @Volatile private var isCaptureVisible = true
    @Volatile private var lastSpeechStartMs = 0L
    @Volatile private var isSpeakingNow = false

    @Volatile private var diagReason = "सब सामान्य है, सबटाइटल का इंतज़ार"
    @Volatile private var diagRawOcr = ""
    @Volatile private var diagBrightness = 0
    @Volatile private var diagContrast = 0
    @Volatile private var diagNullFrames = 0
    @Volatile private var diagSimilarityPct = 0

    private var isBoxLocked = false
    private var isBarCollapsed = false
    private var lastSpokenText = ""
    private var pendingCandidateText = ""
    private var emptyScanCount = 0
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 320

    private var langCode = "AUTO"
    private var baseSpeechRate = 1.20f
    private var highContrastMode = true
    private var expressiveActing = true
    private var speakSpeakerName = true

    private var startIconText = "▶"
    private var pauseIconText = "⏸"
    private var iconColorInt = Color.parseColor("#00E676")
    private var iconSizeSp = 16f
    private var barAlpha = 215

    private val characterVoices = mutableMapOf<String, VoiceCast>()
    private val femaleHints = setOf(
        "KENDL", "CATALINA", "MARIA", "DENISE", "MILLIE", "BARBARA", "HELGA", "KATIE",
        "MICHELLE", "LISA", "SARAH", "ANNA", "EMMA", "SOPHIA", "MAYA", "PRIYA", "ANJALI",
        "NEHA", "POOJA", "RANI", "SITA", "RADHA", "WOMAN", "GIRL", "LADY", "MOM", "MOTHER", "SISTER"
    )
    private val maleCastPresets = listOf(
        VoiceCast(0.86f, 0.96f),
        VoiceCast(0.94f, 1.00f),
        VoiceCast(1.03f, 1.05f),
        VoiceCast(0.82f, 0.93f),
        VoiceCast(0.98f, 1.02f)
    )

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scanJob: Job? = null
    private val debouncedResizeRunnable = Runnable { performSafeLandscapeResize() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) scheduleResize()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        captureThread = HandlerThread("SubCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        updateScreenMetrics()
        displayManager.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        if (intent?.action == ACTION_START) {
            loadCustomSettings()
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            setupRecognizer()
            initTtsEngine()
            if (subtitleBoxView == null) {
                setupOverlays()
            } else {
                applyControlBarStyle()
            }
            if (resultData != null && mediaProjection == null) {
                startScreenCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun loadCustomSettings() {
        val prefs = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)
        langCode = prefs.getString("lang_code", "AUTO") ?: "AUTO"
        baseSpeechRate = prefs.getFloat("speech_rate", 1.20f)
        highContrastMode = prefs.getBoolean("high_contrast", true)
        expressiveActing = prefs.getBoolean("expressive_acting", true)
        speakSpeakerName = prefs.getBoolean("speak_name", true)
        startIconText = prefs.getString("start_icon", "▶") ?: "▶"
        pauseIconText = prefs.getString("pause_icon", "⏸") ?: "⏸"
        val hex = prefs.getString("icon_color", "#00E676") ?: "#00E676"
        iconColorInt = try { Color.parseColor(hex) } catch (_: Exception) { Color.parseColor("#00E676") }
        iconSizeSp = prefs.getFloat("icon_size", 16f)
        barAlpha = prefs.getInt("bar_alpha", 215)
        isBarCollapsed = prefs.getBoolean("compact_mode", false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleResize()
    }

    private fun scheduleResize() {
        mainHandler.removeCallbacks(debouncedResizeRunnable)
        mainHandler.postDelayed(debouncedResizeRunnable, 300L)
    }

    private fun performSafeLandscapeResize() {
        val oldW = screenWidth
        val oldH = screenHeight
        updateScreenMetrics()
        if (oldW == screenWidth && oldH == screenHeight) return

        swapImageReaderSurface()

        subtitleBoxView?.let { box ->
            boxParams.width = (screenWidth * 0.78).toInt()
            boxParams.height = (screenHeight * 0.16).toInt().coerceAtLeast(110)
            boxParams.x = (screenWidth - boxParams.width) / 2
            boxParams.y = (screenHeight * 0.76).toInt()
            try { windowManager.updateViewLayout(box, boxParams) } catch (_: Exception) {}
        }

        barContainerView?.let { bar ->
            barParams.x = barParams.x.coerceIn(0, (screenWidth - 140).coerceAtLeast(0))
            barParams.y = barParams.y.coerceIn(0, (screenHeight - 80).coerceAtLeast(0))
            try { windowManager.updateViewLayout(bar, barParams) } catch (_: Exception) {}
        }

        lastSpokenText = ""
        updateLiveTicker("🔄 Screen (${screenWidth}x${screenHeight})")
    }

    private fun swapImageReaderSurface() {
        val vd = virtualDisplay ?: return
        isReconfiguring = true
        try {
            clearCachedFrame()
            val newReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            attachImageListener(newReader)
            vd.resize(screenWidth, screenHeight, screenDensity)
            vd.setSurface(newReader.surface)
            val oldReader = imageReader
            imageReader = newReader
            try { oldReader?.setOnImageAvailableListener(null, null); oldReader?.close() } catch (_: Exception) {}
        } catch (e: Exception) {
            diagReason = "Resize Surface Error: ${e.message}"
        } finally {
            isReconfiguring = false
        }
    }

    private fun clearCachedFrame() {
        synchronized(frameLock) { cachedFullBitmap?.recycle(); cachedFullBitmap = null }
    }

    private fun updateScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(320)
            screenHeight = bounds.height().coerceAtLeast(320)
            screenDensity = resources.displayMetrics.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels.coerceAtLeast(320)
            screenHeight = metrics.heightPixels.coerceAtLeast(320)
            screenDensity = metrics.densityDpi
        }
    }

    private fun setupRecognizer() {
        recognizer = if (langCode == "EN") {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } else {
            TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }
    }

    private fun initTtsEngine() {
        isTtsReady = false; isSpeakingNow = false
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val targetLocale = if (langCode == "HI") Locale("hi", "IN") else Locale.US
                tts?.language = targetLocale
                selectBestNaturalVoice(targetLocale)
                tts?.setSpeechRate(baseSpeechRate)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { isSpeakingNow = true; lastSpeechStartMs = System.currentTimeMillis() }
                    override fun onDone(id: String?) { isSpeakingNow = false }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { isSpeakingNow = false; diagReason = "TTS Voice Playback Error" }
                })
                isTtsReady = true
            } else {
                diagReason = "TTS Engine Init Failed (कोड: $status)"
            }
        }
    }

    private fun selectBestNaturalVoice(locale: Locale) {
        try {
            val engine = tts ?: return
            val bestVoice = engine.voices
                ?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
                ?.maxByOrNull { it.quality }
            if (bestVoice != null && bestVoice.quality >= Voice.QUALITY_NORMAL) engine.voice = bestVoice
        } catch (_: Exception) {}
    }

    private fun applyBoxBorderStyle(locked: Boolean) {
        subtitleBoxView?.background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(if (locked) 2 else 3, Color.parseColor(if (locked) "#4400E676" else "#AA00E676"))
            cornerRadius = 10f
        }
    }

    private fun applyControlBarStyle() {
        controlBarLayout?.background = GradientDrawable().apply {
            setColor(Color.argb(barAlpha, 22, 22, 22))
            cornerRadius = 40f
            setStroke(2, iconColorInt)
        }
        btnToggleView?.text = if (isReadingActive) pauseIconText else startIconText
        btnToggleView?.textSize = iconSizeSp
        btnToggleView?.setTextColor(iconColorInt)
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return

        subtitleBoxView = FrameLayout(this)
        applyBoxBorderStyle(false)

        val resizeHandle = View(this).apply {
            background = GradientDrawable().apply { setColor(Color.parseColor("#CC00E676")); cornerRadius = 6f }
        }
        subtitleBoxView?.addView(resizeHandle, FrameLayout.LayoutParams(26, 26, Gravity.BOTTOM or Gravity.END))

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        boxParams = WindowManager.LayoutParams(
            (screenWidth * 0.80).toInt(), (screenHeight * 0.15).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.10).toInt(); y = (screenHeight * 0.74).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f
        subtitleBoxView?.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { initX = boxParams.x; initY = boxParams.y; touchX = e.rawX; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    boxParams.x = (initX + (e.rawX - touchX).toInt()).coerceIn(0, screenWidth - 100)
                    boxParams.y = (initY + (e.rawY - touchY).toInt()).coerceIn(0, screenHeight - 60)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams); true
                }
                MotionEvent.ACTION_UP -> { lastSpokenText = ""; true }
                else -> false
            }
        }

        var initW = 0; var initH = 0
        resizeHandle.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { initW = boxParams.width; initH = boxParams.height; touchX = e.rawX; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    boxParams.width = (initW + (e.rawX - touchX).toInt()).coerceIn(180, screenWidth)
                    boxParams.height = (initH + (e.rawY - touchY).toInt()).coerceIn(70, screenHeight / 2)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams); true
                }
                MotionEvent.ACTION_UP -> { lastSpokenText = ""; true }
                else -> false
            }
        }
        windowManager.addView(subtitleBoxView, boxParams)

        // --- पूरी स्क्रीन पर मूवेबल कस्टम Start/Pause कंट्रोल बार ---
        barContainerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 8, 16, 8)
        }
        controlBarLayout = controlBar

        // पूरी स्क्रीन पर खींचने के लिए Unified Drag-or-Click Listener
        var barStartX = 0; var barStartY = 0; var rawDownX = 0f; var rawDownY = 0f; var wasDragged = false
        val fullScreenDragListener = View.OnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    barStartX = barParams.x; barStartY = barParams.y
                    rawDownX = e.rawX; rawDownY = e.rawY
                    wasDragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - rawDownX).toInt()
                    val dy = (e.rawY - rawDownY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) wasDragged = true
                    if (wasDragged) {
                        val maxX = (screenWidth - (barContainerView?.width ?: 110)).coerceAtLeast(0)
                        val maxY = (screenHeight - (barContainerView?.height ?: 60)).coerceAtLeast(0)
                        barParams.x = (barStartX + dx).coerceIn(0, maxX)
                        barParams.y = (barStartY + dy).coerceIn(0, maxY)
                        try { windowManager.updateViewLayout(barContainerView, barParams) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!wasDragged) v.performClick()
                    true
                }
                else -> false
            }
        }

        val dragGrip = TextView(this).apply {
            text = "⠿"
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 14f
            setPadding(4, 4, 10, 4)
            setOnTouchListener(fullScreenDragListener)
        }

        val btnToggle = TextView(this).apply {
            setPadding(12, 4, 14, 4)
            setOnClickListener {
                isReadingActive = !isReadingActive
                text = if (isReadingActive) pauseIconText else startIconText
                if (!isReadingActive) {
                    tts?.stop(); isSpeakingNow = false
                    updateLiveTicker("⏸ Paused")
                } else {
                    lastSpokenText = ""
                    updateLiveTicker("👀 Scanning...")
                }
            }
            setOnTouchListener(fullScreenDragListener)
        }
        btnToggleView = btnToggle

        val btnLock = TextView(this).apply {
            text = "🔓 Lock"; setTextColor(Color.WHITE); textSize = 12f; setPadding(10, 4, 12, 4)
            setOnClickListener {
                isBoxLocked = !isBoxLocked
                text = if (isBoxLocked) "🔒 Locked" else "🔓 Lock"
                resizeHandle.visibility = if (isBoxLocked) View.GONE else View.VISIBLE
                applyBoxBorderStyle(isBoxLocked)
                boxParams.flags = if (isBoxLocked) boxParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                else boxParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                windowManager.updateViewLayout(subtitleBoxView, boxParams)
            }
        }

        val btnReset = TextView(this).apply {
            text = "↻"; setTextColor(Color.parseColor("#FFD54F")); textSize = 14f; setPadding(10, 4, 12, 4)
            setOnClickListener {
                lastSpokenText = ""; pendingCandidateText = ""; diagNullFrames = 0
                updateScreenMetrics(); swapImageReaderSurface()
                initTtsEngine(); updateLiveTicker("↻ Reset Done")
            }
        }

        val btnDiag = TextView(this).apply {
            text = "🩺"; setTextColor(Color.parseColor("#40C4FF")); textSize = 13f; setPadding(10, 4, 12, 4)
            setOnClickListener { generateAndCopyDiagnosticReport() }
        }

        val btnClose = TextView(this).apply {
            text = "✕"; setTextColor(Color.parseColor("#FF5252")); textSize = 14f; setPadding(10, 4, 8, 4)
            setOnClickListener { stopSelf() }
        }

        liveTickerView = TextView(this).apply {
            text = "🎭 तैयार है (आइकॉन को कहीं भी खींचें)"; textSize = 11f; maxLines = 1
            ellipsize = TextUtils.TruncateAt.END; maxWidth = 620
            setTextColor(Color.parseColor("#E0F2F1"))
            background = GradientDrawable().apply { setColor(Color.parseColor("#B3000000")); cornerRadius = 16f }
            setPadding(14, 3, 14, 3)
        }

        // Compact / Full टॉगल बटन (⋮)
        val btnExpand = TextView(this).apply {
            text = if (isBarCollapsed) "⋮" else "◀"
            setTextColor(Color.parseColor("#CCCCCC")); textSize = 14f; setPadding(10, 4, 6, 4)
            setOnClickListener {
                isBarCollapsed = !isBarCollapsed
                text = if (isBarCollapsed) "⋮" else "◀"
                val vis = if (isBarCollapsed) View.GONE else View.VISIBLE
                btnLock.visibility = vis; btnReset.visibility = vis; btnDiag.visibility = vis; btnClose.visibility = vis
                liveTickerView?.visibility = vis
            }
        }

        val initialVis = if (isBarCollapsed) View.GONE else View.VISIBLE
        btnLock.visibility = initialVis; btnReset.visibility = initialVis
        btnDiag.visibility = initialVis; btnClose.visibility = initialVis
        liveTickerView?.visibility = initialVis

        controlBar.setOnTouchListener(fullScreenDragListener)
        controlBar.addView(dragGrip); controlBar.addView(btnToggle); controlBar.addView(btnLock)
        controlBar.addView(btnReset); controlBar.addView(btnDiag); controlBar.addView(btnClose); controlBar.addView(btnExpand)

        applyControlBarStyle()
        barContainerView?.addView(controlBar)
        barContainerView?.addView(liveTickerView)

        barParams = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.25).toInt()
            y = 32
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(barContainerView, barParams)
    }

    private fun generateAndCopyDiagnosticReport() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val hasCache = synchronized(frameLock) { cachedFullBitmap != null }
        val finalReason = when {
            vol == 0 -> "फ़ोन का Media Volume 0 (Mute) है"
            !isCaptureVisible -> "Android ने Capture पॉज़ किया — Start दबाकर 'Entire Screen' चुनें"
            totalFramesReceived == 0L -> "स्क्रीन से 0 फ्रेम मिले — Start दबाकर 'Entire Screen' चुनें"
            !hasCache -> "फ्रेम रीसेट हो रहा है — ↻ दबाएँ"
            !isTtsReady -> "TTS वॉइस इंजन तैयार नहीं है"
            else -> diagReason
        }

        val report = """
            [GameSubVoice v4.4 Diagnostic]
            Reason: $finalReason
            Frames: $totalFramesReceived | CaptureVisible: $isCaptureVisible | HasCache: $hasCache
            Screen: ${screenWidth}x${screenHeight} | Lang: $langCode | Acting: $expressiveActing
            BoxPos: (${boxParams.x},${boxParams.y}) | IconPos: (${barParams.x},${barParams.y})
            Stats: Bright=$diagBrightness/255, Contrast=$diagContrast, NullTicks=$diagNullFrames
            LastRawOCR: "${diagRawOcr.take(60)}" | LastSpoken: "${lastSpokenText.take(60)}"
        """.trimIndent()

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("GameSubVoiceReport", report))

        updateLiveTicker("🩺 $finalReason")
        Toast.makeText(this, "कारण: $finalReason\n(रिपोर्ट कॉपी हो गई है)", Toast.LENGTH_LONG).show()
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        updateScreenMetrics()
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { diagReason = "OS ने Screen Capture बंद कर दिया"; stopSelf() }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                isCaptureVisible = isVisible
                if (!isVisible) {
                    clearCachedFrame(); lastSpokenText = ""
                    diagReason = "Android ने Capture पॉज़ किया — Start दबाकर 'Entire Screen' चुनें"
                    updateLiveTicker("⚠️ Entire Screen चुनें!")
                } else {
                    updateLiveTicker("👀 Scanning...")
                }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        attachImageListener(reader)
        imageReader = reader

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SubCaptureV44", screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, captureHandler
        )
        startAutoScanLoop()
    }

    private fun attachImageListener(reader: ImageReader) {
        reader.setOnImageAvailableListener({ r ->
            if (isReconfiguring || !isCaptureVisible) {
                try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                return@setOnImageAvailableListener
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameCopyMs < 260L) {
                try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                return@setOnImageAvailableListener
            }
            val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val totalW = screenWidth + (plane.rowStride - plane.pixelStride * screenWidth) / plane.pixelStride
                synchronized(frameLock) {
                    var target = cachedFullBitmap
                    if (target == null || target.isRecycled || target.width != totalW || target.height != screenHeight) {
                        target?.recycle()
                        target = Bitmap.createBitmap(totalW, screenHeight, Bitmap.Config.ARGB_8888)
                        cachedFullBitmap = target
                    }
                    plane.buffer.rewind()
                    target.copyPixelsFromBuffer(plane.buffer)
                    lastFrameCopyMs = now
                    totalFramesReceived++
                    diagNullFrames = 0
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, captureHandler)
    }

    private fun startAutoScanLoop() {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (isSpeakingNow && (System.currentTimeMillis() - lastSpeechStartMs > 6500L)) {
                        withContext(Dispatchers.Main) { initTtsEngine(); updateLiveTicker("⚡ TTS Auto-Recovered") }
                    }
                    if (isReadingActive && isTtsReady && !isReconfiguring && isCaptureVisible) {
                        val cropped = captureSubtitleBoxBitmap()
                        if (cropped != null) {
                            analyzeFrameHealth(cropped)

                            val processed = if (highContrastMode) enhanceBitmapForOcr(cropped) else cropped
                            val rawText = withTimeoutOrNull(1200L) { runOcr(processed) } ?: ""
                            if (processed !== cropped) processed.recycle()
                            cropped.recycle()

                            val cleanText = cleanSubtitleText(rawText)
                            diagRawOcr = cleanText

                            if (cleanText.isEmpty() || isOwnOverlayText(cleanText)) {
                                emptyScanCount++
                                if (emptyScanCount >= 4) lastSpokenText = ""
                                diagReason = when {
                                    diagBrightness < 6 && diagContrast < 5 -> "काली स्क्रीन या सबटाइटल नहीं दिख रहे"
                                    diagBrightness > 195 -> "बैकग्राउंड बहुत सफ़ेद/चमकदार है"
                                    diagContrast < 25 -> "बॉक्स के अंदर कोई साफ़ सबटाइटल नहीं दिख रहा"
                                    else -> "इमेज दिख रही है पर OCR अक्षर नहीं पढ़ पाया"
                                }
                            } else if (!isValidSubtitle(cleanText)) {
                                diagReason = "अस्पष्ट अक्षर या HUD सिंबल मिले: \"$cleanText\""
                            } else if (!isNewDialogue(cleanText, lastSpokenText)) {
                                emptyScanCount = 0
                                diagReason = "स्क्रीन पर वही सबटाइटल अभी भी चालू है ($diagSimilarityPct% मैच)"
                            } else {
                                emptyScanCount = 0
                                if (cleanText == pendingCandidateText || cleanText.length > 16) {
                                    lastSpokenText = cleanText
                                    pendingCandidateText = ""
                                    diagReason = "सफलतापूर्वक पढ़ा और बोला गया"
                                    val parsed = parseSpeakerAndDialogue(cleanText)
                                    speakExpressiveDialogue(parsed)
                                    val tag = if (parsed.speaker.isNotEmpty()) "[🎭 ${parsed.speaker}] " else "🔊 "
                                    updateLiveTicker("$tag${parsed.line}")
                                } else {
                                    pendingCandidateText = cleanText
                                }
                            }
                        } else {
                            diagReason = "गेम से फ्रेम प्रतीक्षित (Frames=$totalFramesReceived, Ticks=$diagNullFrames)"
                        }
                    }
                } catch (e: Exception) {
                    diagReason = "Loop Exception: ${e.javaClass.simpleName}"
                }
                delay(350L)
            }
        }
    }

    private fun isOwnOverlayText(text: String): Boolean {
        val low = text.lowercase()
        return low == startIconText.lowercase() ||
                low == pauseIconText.lowercase() ||
                low.contains("तैयार है") ||
                low.contains("locked") ||
                low.contains("scanning")
    }

    private fun parseSpeakerAndDialogue(text: String): DialogueLine {
        val bracketMatch = Regex("^\\[([A-Za-z0-9 .'-]{2,22})\\]\\s*[:\\-]?\\s*(.{3,})$").find(text)
        if (bracketMatch != null) return DialogueLine(bracketMatch.groupValues[1].trim(), bracketMatch.groupValues[2].trim())

        val colonMatch = Regex("^([A-Za-z][A-Za-z0-9 .'-]{1,20})\\s*[:\\-]\\s+(.{3,})$").find(text)
        if (colonMatch != null) {
            val possibleName = colonMatch.groupValues[1].trim()
            if (possibleName.split(" ").filter { it.isNotBlank() }.size <= 3) {
                return DialogueLine(possibleName, colonMatch.groupValues[2].trim())
            }
        }
        return DialogueLine("", text)
    }

    private fun getVoiceForCharacter(speaker: String): VoiceCast {
        if (speaker.isEmpty()) return VoiceCast(1.0f, 1.0f)
        val key = speaker.uppercase()
        return characterVoices.getOrPut(key) {
            val isFemale = key.split(" ").any { it in femaleHints }
            if (isFemale) VoiceCast(1.14f, 1.03f)
            else maleCastPresets[abs(key.hashCode()) % maleCastPresets.size]
        }
    }

    private fun expandAbbreviations(s: String): String = s.replace(Regex("\\bMr\\."), "Mister")
        .replace(Regex("\\bMrs\\."), "Missus").replace(Regex("\\bDr\\."), "Doctor")
        .replace(Regex("\\bSgt\\."), "Sergeant").replace(Regex("\\bLt\\."), "Lieutenant")
        .replace(Regex("\\bCapt\\."), "Captain")

    private fun speakExpressiveDialogue(dialogue: DialogueLine) {
        val engine = tts ?: return
        val fullLine = expandAbbreviations(dialogue.line)

        if (langCode == "AUTO") {
            val targetLoc = if (fullLine.any { it in '\u0900'..'\u097F' }) Locale("hi", "IN") else Locale.US
            if (engine.language?.language != targetLoc.language) {
                engine.language = targetLoc
                selectBestNaturalVoice(targetLoc)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            audioManager.requestAudioFocus(req)
        }

        lastSpeechStartMs = System.currentTimeMillis()
        isSpeakingNow = true
        val uid = System.currentTimeMillis()

        if (!expressiveActing) {
            engine.setPitch(1.0f); engine.setSpeechRate(baseSpeechRate)
            val fallbackText = if (dialogue.speaker.isNotEmpty()) "${dialogue.speaker}: $fullLine" else fullLine
            engine.speak(fallbackText, TextToSpeech.QUEUE_FLUSH, null, "sub_$uid")
            return
        }

        var hasQueuedFirst = false
        if (dialogue.speaker.isNotEmpty() && speakSpeakerName) {
            engine.setPitch(1.0f)
            engine.setSpeechRate((baseSpeechRate * 0.95f).coerceIn(0.8f, 1.8f))
            engine.speak(dialogue.speaker, TextToSpeech.QUEUE_FLUSH, null, "spk_$uid")
            engine.playSilentUtterance(220L, TextToSpeech.QUEUE_ADD, "pause_$uid")
            hasQueuedFirst = true
        }

        val cast = getVoiceForCharacter(dialogue.speaker)
        val isExcited = fullLine.contains("!")
        val isQuestion = fullLine.endsWith("?")

        val finalPitch = (cast.pitch + when {
            isExcited -> 0.07f; isQuestion -> 0.05f; else -> 0f
        }).coerceIn(0.75f, 1.30f)

        val finalRate = (baseSpeechRate * cast.rateFactor * when {
            isExcited -> 1.06f; fullLine.contains("...") -> 0.93f; else -> 1.0f
        }).coerceIn(0.75f, 2.0f)

        engine.setPitch(finalPitch)
        engine.setSpeechRate(finalRate)

        val chunks = fullLine.split(Regex("(?<=[.!?])\\s+|\\.\\.\\.+"))
            .map { it.trim() }.filter { it.isNotEmpty() }

        if (chunks.isEmpty()) {
            val mode = if (hasQueuedFirst) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
            engine.speak(fullLine, mode, null, "line_$uid")
        } else {
            chunks.forEachIndexed { idx, chunk ->
                val mode = if (!hasQueuedFirst && idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                engine.speak(chunk, mode, null, "chunk_${uid}_$idx")
                if (idx < chunks.lastIndex) engine.playSilentUtterance(140L, TextToSpeech.QUEUE_ADD, "breath_${uid}_$idx")
            }
        }
    }

    private fun captureSubtitleBoxBitmap(): Bitmap? {
        if (isReconfiguring || !isCaptureVisible) return null
        val box = subtitleBoxView ?: return null

        synchronized(frameLock) {
            val sourceBmp = cachedFullBitmap
            if (sourceBmp == null || sourceBmp.isRecycled) { diagNullFrames++; return null }

            val loc = IntArray(2)
            box.getLocationOnScreen(loc)
            if (loc[0] >= sourceBmp.width - 20 || loc[1] >= sourceBmp.height - 20) {
                diagReason = "सबटाइटल बॉक्स स्क्रीन की सीमा से बाहर चला गया है"; return null
            }

            val x = loc[0].coerceAtLeast(0); val y = loc[1].coerceAtLeast(0)
            val w = box.width.coerceAtMost(sourceBmp.width - x)
            val h = box.height.coerceAtMost(sourceBmp.height - y)

            if (w <= 20 || h <= 20) return null
            return try { Bitmap.createBitmap(sourceBmp, x, y, w, h) } catch (_: Exception) { null }
        }
    }

    private fun analyzeFrameHealth(bmp: Bitmap) {
        var sumLuma = 0; var minLuma = 255; var maxLuma = 0; var count = 0
        val stepX = (bmp.width / 6).coerceAtLeast(1); val stepY = (bmp.height / 4).coerceAtLeast(1)
        var x = stepX
        while (x < bmp.width) {
            var y = stepY
            while (y < bmp.height) {
                val p = bmp.getPixel(x, y)
                val luma = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                sumLuma += luma
                if (luma < minLuma) minLuma = luma
                if (luma > maxLuma) maxLuma = luma
                count++; y += stepY
            }
            x += stepX
        }
        if (count > 0) { diagBrightness = sumLuma / count; diagContrast = maxLuma - minLuma }
    }

    private fun enhanceBitmapForOcr(src: Bitmap): Bitmap {
        val scale = if (src.height < 140) 1.5f else 1.0f
        val out = Bitmap.createBitmap((src.width * scale).toInt(), (src.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val c = 1.55f; val t = (-0.5f * c + 0.5f) * 255f
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f
            )))
        }
        Canvas(out).drawBitmap(src, null, Rect(0, 0, out.width, out.height), paint)
        return out
    }

    private suspend fun runOcr(bmp: Bitmap): String = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) }
            .addOnFailureListener { diagReason = "MLKit OCR Error: ${it.message}"; if (cont.isActive) cont.resume("") }
    }

    private fun cleanSubtitleText(raw: String): String = raw.replace("\n", " ")
        .replace(Regex("\\(.*?\\)"), "")
        .replace(Regex("[|_~`^*<>]+"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private fun isValidSubtitle(text: String): Boolean {
        if (text.length < 3) return false
        val letters = text.count { it.isLetter() }
        return letters >= 2 && (letters.toFloat() / text.length) >= 0.45f
    }

    private fun isNewDialogue(curr: String, prev: String): Boolean {
        if (prev.isEmpty()) { diagSimilarityPct = 0; return true }
        val a = curr.lowercase().trim(); val b = prev.lowercase().trim()
        if (a == b) { diagSimilarityPct = 100; return false }
        val wa = a.split(" ").filter { it.isNotBlank() }.toSet()
        val wb = b.split(" ").filter { it.isNotBlank() }.toSet()
        if (wa.isEmpty()) return false
        val sim = wa.intersect(wb).size.toFloat() / maxOf(wa.size, wb.size)
        diagSimilarityPct = (sim * 100).toInt()
        return sim < 0.65f
    }

    private fun updateLiveTicker(msg: String) {
        mainHandler.post { liveTickerView?.text = msg }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "GameSub Voice v4.4", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("GameSub Voice v4.4")
            .setContentText("Movable Start/Pause आइकॉन और कैरेक्टर वॉइस सक्रिय")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(debouncedResizeRunnable)
        scanJob?.cancel(); serviceScope.cancel()
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        if (::recognizer.isInitialized) recognizer.close()
        clearCachedFrame()
        virtualDisplay?.release(); imageReader?.close(); mediaProjection?.stop()
        captureThread?.quitSafely()
        subtitleBoxView?.let { windowManager.removeView(it) }
        barContainerView?.let { windowManager.removeView(it) }
        super.onDestroy()
    }
}
// === END OF FILE ===
