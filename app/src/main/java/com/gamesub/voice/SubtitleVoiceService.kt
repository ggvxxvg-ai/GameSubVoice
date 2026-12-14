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
        const val EXTRA_LANG = "EXTRA_LANG"
        const val EXTRA_SPEED = "EXTRA_SPEED"
        const val EXTRA_CONTRAST = "EXTRA_CONTRAST"
        const val EXTRA_ACTING = "EXTRA_ACTING"
        const val EXTRA_SPEAK_NAME = "EXTRA_SPEAK_NAME"
        private const val CHANNEL_ID = "game_sub_voice_v42"
        private const val NOTIFICATION_ID = 742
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

    private var subtitleBoxView: FrameLayout? = null
    private var barContainerView: LinearLayout? = null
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

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                mainHandler.postDelayed({ handleScreenResize() }, 200L)
            }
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
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            langCode = intent.getStringExtra(EXTRA_LANG) ?: "AUTO"
            baseSpeechRate = intent.getFloatExtra(EXTRA_SPEED, 1.20f)
            highContrastMode = intent.getBooleanExtra(EXTRA_CONTRAST, true)
            expressiveActing = intent.getBooleanExtra(EXTRA_ACTING, true)
            speakSpeakerName = intent.getBooleanExtra(EXTRA_SPEAK_NAME, true)

            setupRecognizer()
            initTtsEngine()
            setupOverlays()
            if (resultData != null && mediaProjection == null) {
                startScreenCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.postDelayed({ handleScreenResize() }, 200L)
    }

    private fun handleScreenResize() {
        val oldW = screenWidth; val oldH = screenHeight
        updateScreenMetrics()
        if (oldW == screenWidth && oldH == screenHeight) return

        clearCachedFrame()
        setupVirtualDisplayAndReader()
        subtitleBoxView?.let { box ->
            boxParams.width = (screenWidth * 0.78).toInt()
            boxParams.height = (screenHeight * 0.16).toInt().coerceAtLeast(110)
            boxParams.x = (screenWidth - boxParams.width) / 2
            boxParams.y = (screenHeight * 0.76).toInt()
            try { windowManager.updateViewLayout(box, boxParams) } catch (_: Exception) {}
        }
        lastSpokenText = ""
        updateLiveTicker("🔄 Screen resized (${screenWidth}x${screenHeight})")
    }

    private fun clearCachedFrame() {
        synchronized(frameLock) {
            cachedFullBitmap?.recycle()
            cachedFullBitmap = null
        }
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
            if (bestVoice != null && bestVoice.quality >= Voice.QUALITY_NORMAL) {
                engine.voice = bestVoice
            }
        } catch (_: Exception) {}
    }

    private fun applyBoxBorderStyle(locked: Boolean) {
        subtitleBoxView?.background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(
                if (locked) 2 else 3,
                Color.parseColor(if (locked) "#4400E676" else "#AA00E676")
            )
            cornerRadius = 10f
        }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return

        // पूरी तरह साफ़ हरा बॉक्स: अंदर कोई भी टेक्स्ट नहीं रहेगा
        subtitleBoxView = FrameLayout(this)
        applyBoxBorderStyle(false)

        // केवल निचले-दाएँ कोने में छोटा रिसाइज़ हैंडल
        val resizeHandle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC00E676"))
                cornerRadius = 6f
            }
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

        barContainerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }

        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9181818")); cornerRadius = 32f; setStroke(2, Color.parseColor("#66FFFFFF"))
            }
            setPadding(16, 8, 16, 8)
        }

        val btnToggle = TextView(this).apply {
            text = "⏸"; setTextColor(Color.parseColor("#00E676")); textSize = 13f; setPadding(10, 4, 12, 4)
            setOnClickListener {
                isReadingActive = !isReadingActive
                text = if (isReadingActive) "⏸" else "▶"
                if (!isReadingActive) { tts?.stop(); isSpeakingNow = false; updateLiveTicker("⏸ Paused") }
                else { lastSpokenText = ""; updateLiveTicker("👀 Scanning...") }
            }
        }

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
            text = "↻ Reset"; setTextColor(Color.parseColor("#FFD54F")); textSize = 12f; setPadding(10, 4, 12, 4)
            setOnClickListener {
                lastSpokenText = ""; pendingCandidateText = ""; diagNullFrames = 0
                updateScreenMetrics(); clearCachedFrame(); setupVirtualDisplayAndReader()
                initTtsEngine(); updateLiveTicker("↻ Capture & Voice Reset")
            }
        }

        val btnDiag = TextView(this).apply {
            text = "🩺 Info"; setTextColor(Color.parseColor("#40C4FF")); textSize = 12f; setPadding(10, 4, 12, 4)
            setOnClickListener { generateAndCopyDiagnosticReport() }
        }

        val btnClose = TextView(this).apply {
            text = "✕"; setTextColor(Color.parseColor("#FF5252")); textSize = 14f; setPadding(10, 4, 8, 4)
            setOnClickListener { stopSelf() }
        }

        controlBar.addView(btnToggle); controlBar.addView(btnLock); controlBar.addView(btnReset)
        controlBar.addView(btnDiag); controlBar.addView(btnClose)

        liveTickerView = TextView(this).apply {
            text = "🎭 Dialogue Actor तैयार है..."; textSize = 11f; maxLines = 1
            ellipsize = TextUtils.TruncateAt.END; maxWidth = 700
            setTextColor(Color.parseColor("#E0F2F1"))
            background = GradientDrawable().apply { setColor(Color.parseColor("#B3000000")); cornerRadius = 16f }
            setPadding(16, 4, 16, 4)
        }

        barContainerView?.addView(controlBar); barContainerView?.addView(liveTickerView)

        barParams = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 24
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
            totalFramesReceived == 0L -> "स्क्रीन से 0 फ्रेम मिले — पहले गेम खोलें, फिर Start दबाकर 'Entire Screen' चुनें"
            !hasCache -> "फ्रेम रीसेट हो रहा है — ↻ Reset दबाएँ"
            !isTtsReady -> "TTS वॉइस इंजन तैयार नहीं है"
            else -> diagReason
        }

        val report = """
            [GameSubVoice v4.2 Diagnostic]
            Reason: $finalReason
            Frames: $totalFramesReceived | CaptureVisible: $isCaptureVisible | HasCache: $hasCache
            Screen: ${screenWidth}x${screenHeight} | Lang: $langCode | Acting: $expressiveActing
            BoxPos: (${boxParams.x},${boxParams.y}) Size: ${boxParams.width}x${boxParams.height}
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
                    clearCachedFrame()
                    lastSpokenText = ""
                    diagReason = "Android ने Capture पॉज़ किया — Start दबाकर 'Entire Screen' चुनें"
                    updateLiveTicker("⚠️ Entire Screen चुनें!")
                } else {
                    updateLiveTicker("👀 Scanning...")
                }
            }
        }, mainHandler)

        setupVirtualDisplayAndReader()
        startAutoScanLoop()
    }

    private fun setupVirtualDisplayAndReader() {
        val projection = mediaProjection ?: return
        isReconfiguring = true
        try {
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()

            val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r ->
                if (isReconfiguring || !isCaptureVisible) return@setOnImageAvailableListener
                val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val totalW = screenWidth + (plane.rowStride - plane.pixelStride * screenWidth) / plane.pixelStride
                    val freshBmp = Bitmap.createBitmap(totalW, screenHeight, Bitmap.Config.ARGB_8888)
                    freshBmp.copyPixelsFromBuffer(plane.buffer)
                    synchronized(frameLock) {
                        cachedFullBitmap?.recycle()
                        cachedFullBitmap = freshBmp
                        totalFramesReceived++
                        diagNullFrames = 0
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, captureHandler)

            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                "SubCaptureV42", screenWidth, screenHeight, screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, captureHandler
            )
        } catch (e: Exception) {
            diagReason = "VirtualDisplay Error: ${e.message}"
        } finally {
            isReconfiguring = false
        }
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
                            if (diagNullFrames == 10 && totalFramesReceived == 0L) {
                                mainHandler.post { setupVirtualDisplayAndReader() }
                            }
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

    // ऐप के अपने UI लेबल्स को पढ़ने से रोकने वाला फ़िल्टर
    private fun isOwnOverlayText(text: String): Boolean {
        val low = text.lowercase()
        return low.contains("सबटाइटल पर रखें") ||
                low.contains("कोने से साइज़") ||
                low.contains("dialogue actor") ||
                low.contains("subtitles का इंतज़ार") ||
                low.contains("locked") ||
                low.contains("reset")
    }

    private fun parseSpeakerAndDialogue(text: String): DialogueLine {
        val bracketMatch = Regex("^\\[([A-Za-z0-9 .'-]{2,22})\\]\\s*[:\\-]?\\s*(.{3,})$").find(text)
        if (bracketMatch != null) {
            return DialogueLine(bracketMatch.groupValues[1].trim(), bracketMatch.groupValues[2].trim())
        }

        val colonMatch = Regex("^([A-Za-z][A-Za-z0-9 .'-]{1,20})\\s*[:\\-]\\s+(.{3,})$").find(text)
        if (colonMatch != null) {
            val possibleName = colonMatch.groupValues[1].trim()
            val wordCount = possibleName.split(" ").filter { it.isNotBlank() }.size
            if (wordCount <= 3) {
                return DialogueLine(possibleName, colonMatch.groupValues[2].trim())
            }
        }
        return DialogueLine("", text)
    }

    private fun getVoiceForCharacter(speaker: String): VoiceCast {
        if (speaker.isEmpty()) return VoiceCast(1.0f, 1.0f)
        val key = speaker.uppercase()
        return characterVoices.getOrPut(key) {
            val words = key.split(" ")
            val isFemale = words.any { it in femaleHints }
            if (isFemale) VoiceCast(1.14f, 1.03f)
            else maleCastPresets[abs(key.hashCode()) % maleCastPresets.size]
        }
    }

    private fun expandAbbreviations(s: String): String {
        return s.replace(Regex("\\bMr\\."), "Mister")
            .replace(Regex("\\bMrs\\."), "Missus")
            .replace(Regex("\\bDr\\."), "Doctor")
            .replace(Regex("\\bSgt\\."), "Sergeant")
            .replace(Regex("\\bLt\\."), "Lieutenant")
            .replace(Regex("\\bCapt\\."), "Captain")
    }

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
            engine.setPitch(1.0f)
            engine.setSpeechRate(baseSpeechRate)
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
            isExcited -> 0.07f
            isQuestion -> 0.05f
            else -> 0f
        }).coerceIn(0.75f, 1.30f)

        val finalRate = (baseSpeechRate * cast.rateFactor * when {
            isExcited -> 1.06f
            fullLine.contains("...") -> 0.93f
            else -> 1.0f
        }).coerceIn(0.75f, 2.0f)

        engine.setPitch(finalPitch)
        engine.setSpeechRate(finalRate)

        val chunks = fullLine.split(Regex("(?<=[.!?])\\s+|\\.\\.\\.+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (chunks.isEmpty()) {
            val mode = if (hasQueuedFirst) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
            engine.speak(fullLine, mode, null, "line_$uid")
        } else {
            chunks.forEachIndexed { idx, chunk ->
                val mode = if (!hasQueuedFirst && idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                engine.speak(chunk, mode, null, "chunk_${uid}_$idx")
                if (idx < chunks.lastIndex) {
                    engine.playSilentUtterance(140L, TextToSpeech.QUEUE_ADD, "breath_${uid}_$idx")
                }
            }
        }
    }

    private fun captureSubtitleBoxBitmap(): Bitmap? {
        if (isReconfiguring || !isCaptureVisible) return null
        val box = subtitleBoxView ?: return null

        synchronized(frameLock) {
            val sourceBmp = cachedFullBitmap
            if (sourceBmp == null || sourceBmp.isRecycled) {
                diagNullFrames++
                return null
            }

            val loc = IntArray(2)
            box.getLocationOnScreen(loc)
            if (loc[0] >= sourceBmp.width - 20 || loc[1] >= sourceBmp.height - 20) {
                diagReason = "सबटाइटल बॉक्स स्क्रीन की सीमा से बाहर चला गया है"
                return null
            }

            val x = loc[0].coerceAtLeast(0)
            val y = loc[1].coerceAtLeast(0)
            val w = box.width.coerceAtMost(sourceBmp.width - x)
            val h = box.height.coerceAtMost(sourceBmp.height - y)

            if (w <= 20 || h <= 20) return null
            return try { Bitmap.createBitmap(sourceBmp, x, y, w, h) } catch (_: Exception) { null }
        }
    }

    private fun analyzeFrameHealth(bmp: Bitmap) {
        var sumLuma = 0; var minLuma = 255; var maxLuma = 0; var count = 0
        val stepX = (bmp.width / 6).coerceAtLeast(1)
        val stepY = (bmp.height / 4).coerceAtLeast(1)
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
        if (count > 0) {
            diagBrightness = sumLuma / count
            diagContrast = maxLuma - minLuma
        }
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
                NotificationChannel(CHANNEL_ID, "GameSub Voice v4.2", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("GameSub Voice v4.2 (Dialogue Actor)")
            .setContentText("क्लीन सबटाइटल बॉक्स और कैरेक्टर वॉइस सक्रिय")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
    }

    override fun onDestroy() {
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
