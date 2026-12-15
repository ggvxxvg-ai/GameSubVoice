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
        const val EXTRA_CINEMA_MODE = "EXTRA_CINEMA_MODE"
        const val EXTRA_UNCENSORED = "EXTRA_UNCENSORED"
        const val EXTRA_ENGINE_PKG = "EXTRA_ENGINE_PKG"
        const val EXTRA_MALE_VOICE = "EXTRA_MALE_VOICE"
        const val EXTRA_FEMALE_VOICE = "EXTRA_FEMALE_VOICE"
        private const val CHANNEL_ID = "game_sub_voice_v63"
        private const val NOTIFICATION_ID = 763

        fun isFemaleVoiceName(voiceName: String): Boolean {
            val n = voiceName.lowercase()
            val femaleCodes = listOf(
                "female", "woman", "girl", "amy", "priyamvada", "sfg", "tpf", "iob", "iog",
                "ene", "enc", "hia", "hie", "gba", "gbc", "au-x-afa", "au-x-afc", "f00", "f01", "f02"
            )
            return femaleCodes.any { n.contains(it) }
        }
    }

    private enum class Gender { MALE, FEMALE }

    private data class DialogueTurn(
        val speaker: String,
        val line: String,
        val gender: Gender,
        val isWhisper: Boolean = false
    )

    private data class VoiceProfile(val voiceIndex: Int, val pitch: Float, val rateFactor: Float)

    // एक ही टच में पूरे फ्लोटिंग बार को स्मूद स्लाइड करने वाला कस्टम लेआउट
    private inner class DraggableBarLayout(context: Context) : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var startRawX = 0f
        private var startRawY = 0f
        private var startParamX = 0
        private var startParamY = 0
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startParamX = barParams.x
                    startParamY = barParams.y
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(ev.rawX - startRawX)
                    val dy = abs(ev.rawY - startRawY)
                    if (dx > touchSlop || dy > touchSlop) {
                        isDragging = true
                        return true
                    }
                }
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startParamX = barParams.x
                    startParamY = barParams.y
                    isDragging = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (screenWidth - width).coerceAtLeast(0)
                    val maxY = (screenHeight - height).coerceAtLeast(0)
                    barParams.x = (startParamX + (event.rawX - startRawX).toInt()).coerceIn(0, maxX)
                    barParams.y = (startParamY + (event.rawY - startRawY).toInt()).coerceIn(0, maxY)
                    try {
                        windowManager.updateViewLayout(this, barParams)
                    } catch (_: Exception) {}
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    saveOverlayPositions()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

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
    private var barContainerView: DraggableBarLayout? = null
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
    private var baseSpeechRate = 1.15f
    private var highContrastMode = true
    private var dualGenderMode = true
    private var cinemaMode = true
    private var uncensoredActionMode = true
    private var customEnginePkg = ""
    private var customMaleVoice = ""
    private var customFemaleVoice = ""

    private val enMaleVoices = mutableListOf<Voice>()
    private val enFemaleVoices = mutableListOf<Voice>()
    private val hiMaleVoices = mutableListOf<Voice>()
    private val hiFemaleVoices = mutableListOf<Voice>()

    private val characterProfiles = mutableMapOf<String, VoiceProfile>()
    private var lastTurnGender = Gender.FEMALE
    private var lastTurnTimestampMs = 0L
    private var lastTurnWasQuestion = false

    private val femaleNameHints = setOf(
        "KENDL", "CATALINA", "MARIA", "DENISE", "MILLIE", "BARBARA", "HELGA", "KATIE",
        "MICHELLE", "LISA", "SARAH", "ANNA", "EMMA", "SOPHIA", "MAYA", "PRIYA", "ANJALI",
        "NEHA", "POOJA", "RANI", "SITA", "RADHA", "KAVITA", "SUNITA", "RIYA", "SHREYA",
        "DIVYA", "NISHA", "AARTI", "MEERA", "GEETA", "REKHA", "SWATI", "KOMAL", "SNEHA",
        "WOMAN", "GIRL", "LADY", "MOM", "MOTHER", "SISTER", "QUEEN", "PRINCESS", "ACTRESS",
        "FEMALE", "SHE", "MA'AM", "MADAM", "AUNT", "DIDI", "BEHEN", "MAA", "MUMMY", "BHABHI"
    )

    private val maleNameHints = setOf(
        "CARL", "CJ", "SWEET", "RYDER", "SMOKE", "CESAR", "WOOZIE", "TENPENNY", "PULASKI",
        "TRUTH", "ZERO", "TORENO", "TOMMY", "LANCE", "SONNY", "MICHAEL", "FRANKLIN", "TREVOR",
        "ARTHUR", "JOHN", "DUTCH", "RAHUL", "AMIT", "RAJ", "VIJAY", "ARJUN", "VIKRAM",
        "ROHIT", "SUMIT", "ANKIT", "DEEPAK", "SURESH", "RAMESH", "RAJESH", "MANISH", "AJAY",
        "SANJAY", "ARUN", "VARUN", "KARAN", "NIKHIL", "ABHISHEK", "MAN", "BOY", "GUY",
        "DAD", "FATHER", "BROTHER", "KING", "PRINCE", "MALE", "HE", "SIR", "BOSS", "BHAI", "PAPA"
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
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            langCode = intent.getStringExtra(EXTRA_LANG) ?: "AUTO"
            baseSpeechRate = intent.getFloatExtra(EXTRA_SPEED, 1.15f)
            highContrastMode = intent.getBooleanExtra(EXTRA_CONTRAST, true)
            dualGenderMode = intent.getBooleanExtra(EXTRA_ACTING, true)
            cinemaMode = intent.getBooleanExtra(EXTRA_CINEMA_MODE, true)
            uncensoredActionMode = intent.getBooleanExtra(EXTRA_UNCENSORED, true)
            customEnginePkg = intent.getStringExtra(EXTRA_ENGINE_PKG) ?: ""
            customMaleVoice = intent.getStringExtra(EXTRA_MALE_VOICE) ?: ""
            customFemaleVoice = intent.getStringExtra(EXTRA_FEMALE_VOICE) ?: ""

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
        restoreOverlayPositions()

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
            try {
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
            } catch (_: Exception) {}
        } catch (e: Exception) {
            diagReason = "Resize Surface Error: ${e.message}"
        } finally {
            isReconfiguring = false
        }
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

        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                val targetLocale = if (langCode == "HI") Locale("hi", "IN") else Locale.US
                tts?.language = targetLocale
                categorizeOfflineVoices()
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

        tts = if (customEnginePkg.isNotEmpty()) {
            TextToSpeech(applicationContext, listener, customEnginePkg)
        } else {
            TextToSpeech(applicationContext, listener)
        }
    }

    private fun categorizeOfflineVoices() {
        try {
            val engine = tts ?: return
            val allOffline = engine.voices
                ?.filter { !it.isNetworkConnectionRequired }
                ?.sortedByDescending { it.quality }
                .orEmpty()

            enMaleVoices.clear(); enFemaleVoices.clear()
            hiMaleVoices.clear(); hiFemaleVoices.clear()

            for (v in allOffline) {
                val lang = v.locale.language
                val isFem = isFemaleVoiceName(v.name)
                if (lang == "en") {
                    if (isFem) enFemaleVoices.add(v) else enMaleVoices.add(v)
                } else if (lang == "hi") {
                    if (isFem) hiFemaleVoices.add(v) else hiMaleVoices.add(v)
                }
            }
        } catch (_: Exception) {}
    }

    // अनलॉक रहने पर हरा बॉक्स साफ़ दिखे और लॉक होने पर पारदर्शी हो जाए
    private fun applyBoxBorderStyle(locked: Boolean) {
        subtitleBoxView?.background = GradientDrawable().apply {
            if (locked) {
                setColor(Color.TRANSPARENT)
                setStroke(2, Color.parseColor("#4400E676"))
            } else {
                setColor(Color.parseColor("#2400E676"))
                setStroke(5, Color.parseColor("#00E676"))
            }
            cornerRadius = 14f
        }
    }

    private fun saveOverlayPositions() {
        val orientKey = if (screenWidth > screenHeight) "land" else "port"
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putInt("box_x_$orientKey", boxParams.x)
            putInt("box_y_$orientKey", boxParams.y)
            putInt("box_w_$orientKey", boxParams.width)
            putInt("box_h_$orientKey", boxParams.height)
            putInt("bar_x_$orientKey", barParams.x)
            putInt("bar_y_$orientKey", barParams.y)
            apply()
        }
    }

    private fun restoreOverlayPositions() {
        val orientKey = if (screenWidth > screenHeight) "land" else "port"
        val p = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)

        val defBoxW = (screenWidth * 0.80).toInt()
        val defBoxH = (screenHeight * 0.16).toInt().coerceAtLeast(120)
        val defBoxX = (screenWidth - defBoxW) / 2
        val defBoxY = (screenHeight * 0.74).toInt()

        boxParams.width = p.getInt("box_w_$orientKey", defBoxW).coerceIn(180, screenWidth)
        boxParams.height = p.getInt("box_h_$orientKey", defBoxH).coerceIn(75, (screenHeight * 0.65).toInt())
        boxParams.x = p.getInt("box_x_$orientKey", defBoxX).coerceIn(0, (screenWidth - boxParams.width).coerceAtLeast(0))
        boxParams.y = p.getInt("box_y_$orientKey", defBoxY).coerceIn(0, (screenHeight - boxParams.height).coerceAtLeast(0))

        val defBarX = (screenWidth * 0.14).toInt()
        val defBarY = 56
        barParams.x = p.getInt("bar_x_$orientKey", defBarX).coerceIn(0, (screenWidth - 140).coerceAtLeast(0))
        barParams.y = p.getInt("bar_y_$orientKey", defBarY).coerceIn(0, (screenHeight - 90).coerceAtLeast(0))

        subtitleBoxView?.let { try { windowManager.updateViewLayout(it, boxParams) } catch (_: Exception) {} }
        barContainerView?.let { try { windowManager.updateViewLayout(it, barParams) } catch (_: Exception) {} }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return

        subtitleBoxView = FrameLayout(this)
        applyBoxBorderStyle(false)

        // निचले-दाएँ कोने पर बड़ा और साफ़ रिसाइज़ हैंडल (48x48 px) ताकि उँगली से आसानी से पकड़ा जा सके
        val resizeHandle = TextView(this).apply {
            text = "↘"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#00E676"))
                cornerRadii = floatArrayOf(12f, 12f, 0f, 0f, 12f, 12f, 0f, 0f)
            }
        }
        subtitleBoxView?.addView(resizeHandle, FrameLayout.LayoutParams(52, 52, Gravity.BOTTOM or Gravity.END))

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        boxParams = WindowManager.LayoutParams(
            (screenWidth * 0.80).toInt(), (screenHeight * 0.16).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.10).toInt()
            y = (screenHeight * 0.74).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // हरे बॉक्स को एक ही टच में कहीं भी स्लाइड करने का लॉजिक
        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f
        subtitleBoxView?.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = boxParams.x; initY = boxParams.y
                    touchX = e.rawX; touchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (screenWidth - boxParams.width).coerceAtLeast(0)
                    val maxY = (screenHeight - boxParams.height).coerceAtLeast(0)
                    boxParams.x = (initX + (e.rawX - touchX).toInt()).coerceIn(0, maxX)
                    boxParams.y = (initY + (e.rawY - touchY).toInt()).coerceIn(0, maxY)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    lastSpokenText = ""
                    saveOverlayPositions()
                    true
                }
                else -> false
            }
        }

        var initW = 0; var initH = 0
        resizeHandle.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initW = boxParams.width; initH = boxParams.height
                    touchX = e.rawX; touchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = (screenWidth - boxParams.x).coerceAtLeast(180)
                    val maxH = (screenHeight - boxParams.y).coerceAtLeast(75)
                    boxParams.width = (initW + (e.rawX - touchX).toInt()).coerceIn(180, maxW)
                    boxParams.height = (initH + (e.rawY - touchY).toInt()).coerceIn(75, maxH)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    lastSpokenText = ""
                    saveOverlayPositions()
                    true
                }
                else -> false
            }
        }
        windowManager.addView(subtitleBoxView, boxParams)

        // पूरी तरह स्लाइड होने वाला फ्लोटिंग कंट्रोल बार
        barContainerView = DraggableBarLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6161616"))
                cornerRadius = 36f
                setStroke(3, Color.parseColor("#8800E676"))
            }
            setPadding(16, 10, 16, 10)
        }

        // बाईं ओर स्लाइड ग्रिप आइकन
        val dragGrip = TextView(this).apply {
            text = "⋮⋮"
            setTextColor(Color.parseColor("#00E676"))
            textSize = 16f
            setPadding(10, 6, 12, 6)
        }

        val btnToggle = TextView(this).apply {
            text = "⏸"
            setTextColor(Color.parseColor("#00E676"))
            textSize = 15f
            setPadding(14, 6, 14, 6)
            setOnClickListener {
                isReadingActive = !isReadingActive
                text = if (isReadingActive) "⏸" else "▶"
                if (!isReadingActive) {
                    tts?.stop(); isSpeakingNow = false; updateLiveTicker("⏸ Paused")
                } else {
                    lastSpokenText = ""; updateLiveTicker("👀 Scanning...")
                }
            }
        }

        val btnLock = TextView(this).apply {
            text = "🔓 Lock"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(12, 6, 12, 6)
            setOnClickListener {
                isBoxLocked = !isBoxLocked
                text = if (isBoxLocked) "🔒 Locked" else "🔓 Lock"
                resizeHandle.visibility = if (isBoxLocked) View.GONE else View.VISIBLE
                applyBoxBorderStyle(isBoxLocked)
                boxParams.flags = if (isBoxLocked) {
                    boxParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    boxParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                windowManager.updateViewLayout(subtitleBoxView, boxParams)
                saveOverlayPositions()
            }
        }

        val btnReset = TextView(this).apply {
            text = "↻"
            setTextColor(Color.parseColor("#FFD54F"))
            textSize = 16f
            setPadding(14, 6, 14, 6)
            setOnClickListener {
                lastSpokenText = ""; pendingCandidateText = ""; diagNullFrames = 0
                updateScreenMetrics(); swapImageReaderSurface()
                initTtsEngine(); updateLiveTicker("↻ Reset Done")
            }
        }

        val btnDiag = TextView(this).apply {
            text = "🩺"
            setTextColor(Color.parseColor("#40C4FF"))
            textSize = 15f
            setPadding(14, 6, 14, 6)
            setOnClickListener { generateAndCopyDiagnosticReport() }
        }

        // बार को छोटा (Collapse) या पूरा बड़ा (Expand) करने वाला प्लस/माइनस बटन
        val btnCollapse = TextView(this).apply {
            text = "➖"
            setTextColor(Color.parseColor("#B0BEC5"))
            textSize = 14f
            setPadding(12, 6, 12, 6)
            setOnClickListener {
                isBarCollapsed = !isBarCollapsed
                text = if (isBarCollapsed) "➕" else "➖"
                val vis = if (isBarCollapsed) View.GONE else View.VISIBLE
                btnLock.visibility = vis
                btnReset.visibility = vis
                btnDiag.visibility = vis
                liveTickerView?.visibility = vis
            }
        }

        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 15f
            setPadding(12, 6, 10, 6)
            setOnClickListener { stopSelf() }
        }

        controlBar.addView(dragGrip)
        controlBar.addView(btnToggle)
        controlBar.addView(btnLock)
        controlBar.addView(btnReset)
        controlBar.addView(btnDiag)
        controlBar.addView(btnCollapse)
        controlBar.addView(btnClose)

        liveTickerView = TextView(this).apply {
            text = "⋮⋮ स्लाइड करके बार व हरा बॉक्स सेट करें"
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = 700
            setTextColor(Color.parseColor("#E0F2F1"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC000000"))
                cornerRadius = 16f
            }
            setPadding(16, 4, 16, 4)
        }

        barContainerView?.addView(controlBar)
        barContainerView?.addView(liveTickerView)

        // Gravity.TOP or Gravity.START रखने से बार स्क्रीन पर कहीं भी फ्री होकर स्लाइड होता है
        barParams = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.14).toInt()
            y = 56
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(barContainerView, barParams)
        restoreOverlayPositions()
    }

    private fun generateAndCopyDiagnosticReport() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val hasCache = synchronized(frameLock) { cachedFullBitmap != null }
        val finalReason = when {
            vol == 0 -> "फ़ोन का Media Volume 0 (Mute) है"
            !isCaptureVisible -> "Android ने Capture पॉज़ किया — Start दबाकर 'Entire Screen' चुनें"
            totalFramesReceived == 0L -> "स्क्रीन से 0 फ्रेम मिले — Start दबाकर 'Entire Screen' चुनें"
            !hasCache -> "फ्रेम रीसेट हो रहा है — ↻ Reset दबाएँ"
            !isTtsReady -> "TTS वॉइस इंजन तैयार नहीं है"
            else -> diagReason
        }

        val report = """
            [GameSubVoice v6.3 Diagnostic]
            Reason: $finalReason
            Engine: ${customEnginePkg.ifEmpty { "Default" }} | CustomM: ${customMaleVoice.ifEmpty { "Auto" }} | CustomF: ${customFemaleVoice.ifEmpty { "Auto" }}
            Frames: $totalFramesReceived | EN(M:${enMaleVoices.size},F:${enFemaleVoices.size}) HI(M:${hiMaleVoices.size},F:${hiFemaleVoices.size})
            Screen: ${screenWidth}x${screenHeight} | Box: (${boxParams.x},${boxParams.y}) ${boxParams.width}x${boxParams.height}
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
            override fun onStop() {
                diagReason = "OS ने Screen Capture बंद कर दिया"
                stopSelf()
            }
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

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        attachImageListener(reader)
        imageReader = reader

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SubCaptureV63", screenWidth, screenHeight, screenDensity,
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

                            val hasIgnoredLine = rawText.lines().any { it.isNotBlank() && isIgnoredLine(it) }
                            val turns = parseConversationTurns(rawText)
                            val combinedClean = turns.joinToString(" ") { it.line }.trim()
                            diagRawOcr = combinedClean

                            if (combinedClean.isEmpty()) {
                                emptyScanCount++
                                if (emptyScanCount >= 4) lastSpokenText = ""
                                diagReason = when {
                                    hasIgnoredLine -> "कॉपीराइट / वॉटरमार्क टेक्स्ट फ़िल्टर किया गया"
                                    diagBrightness < 6 && diagContrast < 5 -> "काली स्क्रीन या सबटाइटल नहीं दिख रहे"
                                    diagBrightness > 195 -> "बैकग्राउंड बहुत सफ़ेद/चमकदार है"
                                    diagContrast < 25 -> "बॉक्स के अंदर कोई साफ़ सबटाइटल नहीं दिख रहा"
                                    else -> "इमेज दिख रही है पर OCR अक्षर नहीं पढ़ पाया"
                                }
                            } else if (!isValidSubtitle(combinedClean)) {
                                diagReason = "अस्पष्ट अक्षर या HUD सिंबल मिले: \"$combinedClean\""
                            } else if (!isNewDialogue(combinedClean, lastSpokenText)) {
                                emptyScanCount = 0
                                diagReason = "स्क्रीन पर वही सबटाइटल अभी भी चालू है ($diagSimilarityPct% मैच)"
                            } else {
                                emptyScanCount = 0
                                val readyNow = if (uncensoredActionMode) {
                                    combinedClean == pendingCandidateText || combinedClean.length >= 4
                                } else {
                                    combinedClean == pendingCandidateText || combinedClean.length > 15
                                }

                                if (readyNow) {
                                    lastSpokenText = combinedClean
                                    pendingCandidateText = ""
                                    diagReason = "सफलतापूर्वक पढ़ा और बोला गया"
                                    speakDialogueTurns(turns)

                                    val tickerText = if (turns.size > 1) {
                                        turns.joinToString(" | ") { t ->
                                            val icon = if (t.gender == Gender.FEMALE) "👩" else "👨"
                                            "$icon ${t.line}"
                                        }
                                    } else {
                                        val t = turns.first()
                                        val icon = if (t.gender == Gender.FEMALE) "👩" else "👨"
                                        val nameTag = if (t.speaker.isNotEmpty() && !t.speaker.startsWith("TURN_")) "${t.speaker}: " else ""
                                        "$icon $nameTag${t.line}"
                                    }
                                    updateLiveTicker(tickerText)
                                } else {
                                    pendingCandidateText = combinedClean
                                }
                            }
                        } else {
                            diagReason = "गेम/मूवी से फ्रेम प्रतीक्षित (Frames=$totalFramesReceived, Ticks=$diagNullFrames)"
                        }
                    }
                } catch (e: Exception) {
                    diagReason = "Loop Exception: ${e.javaClass.simpleName}"
                }
                delay(350L)
            }
        }
    }

    private fun parseConversationTurns(raw: String): List<DialogueTurn> {
        val validLines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isIgnoredLine(it) }

        if (validLines.isEmpty()) return emptyList()

        val segments = mutableListOf<String>()
        val hasDash = validLines.any { it.startsWith("-") || it.startsWith("—") || it.startsWith("–") }
        if (hasDash) {
            for (l in validLines) {
                val parts = l.split(Regex("\\s+[-—–]\\s+"))
                for (p in parts) {
                    val cleanPart = p.removePrefix("-").removePrefix("—").removePrefix("–").trim()
                    if (cleanPart.isNotEmpty()) segments.add(cleanPart)
                }
            }
        } else if (validLines.size >= 2) {
            val line0HasColon = validLines[0].contains(":")
            val line1HasColon = validLines[1].contains(":")
            val line0IsQuestionOrEnd = validLines[0].endsWith("?") || validLines[0].endsWith("!")
            if ((line0HasColon && line1HasColon) || line0IsQuestionOrEnd) {
                segments.addAll(validLines)
            } else {
                segments.add(validLines.joinToString(" "))
            }
        } else {
            segments.add(validLines.joinToString(" "))
        }

        val now = System.currentTimeMillis()
        val resultTurns = mutableListOf<DialogueTurn>()

        segments.forEachIndexed { idx, seg ->
            val turn = analyzeSingleTurn(seg, turnIndex = idx, totalInBox = segments.size, nowMs = now)
            if (turn.line.isNotEmpty()) {
                resultTurns.add(turn)
                lastTurnGender = turn.gender
                lastTurnTimestampMs = now
                lastTurnWasQuestion = turn.line.endsWith("?")
            }
        }
        return resultTurns
    }

    private fun analyzeSingleTurn(rawSeg: String, turnIndex: Int, totalInBox: Int, nowMs: Long): DialogueTurn {
        var text = rawSeg
        var speaker = ""
        var isWhisper = false
        var explicitGender: Gender? = null
        val actionCues = mutableListOf<String>()

        val cueRegex = Regex("\\(([^)]{2,25})\\)|\\[([^\\]]{2,25})\\]")
        for (match in cueRegex.findAll(text)) {
            val inner = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
            val up = inner.uppercase()
            if (up.contains("WHISPER") || up.contains("SOFT")) {
                isWhisper = true
            } else if (uncensoredActionMode && isDramaticActionCue(up)) {
                actionCues.add(inner.lowercase())
            } else {
                val g = detectGenderFromName(inner)
                if (g != null) {
                    explicitGender = g
                    speaker = inner
                } else if (speaker.isEmpty() && isLikelySpeakerTag(inner)) {
                    speaker = inner
                }
            }
        }

        text = text.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")
        if (uncensoredActionMode) {
            text = expandCensoredSlang(text)
        }

        text = text.replace(Regex("[|_~`^*<>]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (actionCues.isNotEmpty() && text.isEmpty()) {
            text = actionCues.joinToString(", ")
        }

        val colonMatch = Regex("^([A-Za-z\u0900-\u097F][A-Za-z0-9\u0900-\u097F .'-]{1,20})\\s*[:\\-]\\s+(.{2,})$").find(text)
        if (colonMatch != null) {
            val possibleName = colonMatch.groupValues[1].trim()
            if (isLikelySpeakerTag(possibleName)) {
                speaker = possibleName
                text = colonMatch.groupValues[2].trim()
                explicitGender = detectGenderFromName(possibleName) ?: explicitGender
            }
        }

        val grammarGender = detectGenderFromDialogueGrammar(text)

        val finalGender = when {
            explicitGender != null -> explicitGender!!
            grammarGender != null -> grammarGender
            totalInBox >= 2 && turnIndex > 0 -> {
                if (lastTurnGender == Gender.MALE) Gender.FEMALE else Gender.MALE
            }
            (nowMs - lastTurnTimestampMs) < 5500L && lastTurnWasQuestion -> {
                if (lastTurnGender == Gender.MALE) Gender.FEMALE else Gender.MALE
            }
            totalInBox >= 2 && turnIndex == 0 -> Gender.MALE
            else -> Gender.MALE
        }

        if (speaker.isEmpty() && totalInBox >= 2) {
            speaker = "TURN_$turnIndex"
        }

        return DialogueTurn(speaker = speaker, line = text, gender = finalGender, isWhisper = isWhisper)
    }

    private fun expandCensoredSlang(input: String): String {
        return input
            .replace(Regex("\\bm[\\*@#\\$]{3,7}f[\\*@#\\$]{2,6}(er|a)?\\b", RegexOption.IGNORE_CASE), "motherfucker")
            .replace(Regex("\\bf[\\*@#\\$]{2,4}(ing|in|ed|er|s)?\\b", RegexOption.IGNORE_CASE)) { m ->
                "fuck" + m.groupValues[1]
            }
            .replace(Regex("\\bs[\\*@#\\$]{2,4}(ty|ting|s)?\\b", RegexOption.IGNORE_CASE)) { m ->
                "shit" + m.groupValues[1]
            }
            .replace(Regex("\\bb[\\*@#\\$]{2,5}(es|ing|y)?\\b", RegexOption.IGNORE_CASE)) { m ->
                "bitch" + m.groupValues[1]
            }
            .replace(Regex("\\ba[\\*@#\\$]{2,3}hole(s)?\\b", RegexOption.IGNORE_CASE)) { m ->
                "asshole" + m.groupValues[1]
            }
            .replace(Regex("\\ba[\\*@#\\$]{2}\\b", RegexOption.IGNORE_CASE), "ass")
            .replace(Regex("\\bd[\\*@#\\$]{2}n\\b", RegexOption.IGNORE_CASE), "damn")
            .replace(Regex("\\bh[\\*@#\\$]{2}l\\b", RegexOption.IGNORE_CASE), "hell")
            .replace(Regex("\\bc[\\*@#\\$]{2}p\\b", RegexOption.IGNORE_CASE), "crap")
            .replace(Regex("\\bn[\\*@#\\$]{3,5}(s|a)?\\b", RegexOption.IGNORE_CASE), "nigga")
            .replace(Regex("[\\*@#\\$]{3,}"), " damn ")
    }

    private fun isDramaticActionCue(upperCue: String): Boolean {
        val cues = listOf("GUNSHOT", "GUNFIRE", "EXPLOSION", "SCREAM", "GROAN", "SIREN", "CRASH", "FIGHT", "PUNCH")
        return cues.any { upperCue.contains(it) }
    }

    private fun detectGenderFromName(name: String): Gender? {
        val tokens = name.uppercase().split(" ", "_", "-", ".")
        if (tokens.any { it in femaleNameHints }) return Gender.FEMALE
        if (tokens.any { it in maleNameHints }) return Gender.MALE
        return null
    }

    private fun detectGenderFromDialogueGrammar(text: String): Gender? {
        val femaleHindiClues = listOf(
            "रही हूँ", "रही हूं", "जाऊँगी", "जाउंगी", "करूँगी", "करुंगी", "आऊँगी", "आउंगी",
            "सकती हूँ", "सकती हूं", "चाहती हूँ", "चाहती हूं", "गई थी", "गयी थी", "अकेली",
            "मेरी जान", "मैं तुम्हारी", "मैं आपकी"
        )
        if (femaleHindiClues.any { text.contains(it) }) return Gender.FEMALE

        val maleHindiClues = listOf(
            "रहा हूँ", "रहा हूं", "जाऊँगा", "जाउंगा", "करूँगा", "करुंगा", "आऊँगा", "आउंगा",
            "सकता हूँ", "सकता हूं", "चाहता हूँ", "चाहता हूं", "गया था", "अकेला",
            "मैं तुम्हारा", "मैं आपका"
        )
        if (maleHindiClues.any { text.contains(it) }) return Gender.MALE

        return null
    }

    private fun isLikelySpeakerTag(tag: String): Boolean {
        val clean = tag.trim()
        if (clean.length !in 2..22) return false
        val words = clean.split(" ").filter { it.isNotBlank() }
        if (words.size > 3) return false
        val nonSpeakerWords = setOf("MUSIC", "LAUGHING", "APPLAUSE", "SIGHS")
        return words.none { it.uppercase() in nonSpeakerWords }
    }

    private fun getProfileForTurn(turn: DialogueTurn): VoiceProfile {
        val key = "${turn.gender.name}_${turn.speaker.uppercase()}"
        return characterProfiles.getOrPut(key) {
            if (turn.gender == Gender.FEMALE) {
                val idx = abs(key.hashCode()) % 3
                when (idx) {
                    0 -> VoiceProfile(0, 1.05f, 1.01f)
                    1 -> VoiceProfile(1, 1.08f, 1.03f)
                    else -> VoiceProfile(0, 1.03f, 0.99f)
                }
            } else {
                val idx = abs(key.hashCode()) % 3
                when (idx) {
                    0 -> VoiceProfile(0, 0.94f, 0.98f)
                    1 -> VoiceProfile(1, 0.97f, 1.00f)
                    else -> VoiceProfile(0, 0.92f, 0.96f)
                }
            }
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

    private fun speakDialogueTurns(turns: List<DialogueTurn>) {
        val engine = tts ?: return
        if (turns.isEmpty()) return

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
        var isFirstUtterance = true

        turns.forEachIndexed { tIdx, turn ->
            val fullLine = expandAbbreviations(turn.line)
            if (fullLine.isEmpty()) return@forEachIndexed

            val isHindiLine = if (langCode == "AUTO") {
                fullLine.any { it in '\u0900'..'\u097F' }
            } else {
                langCode == "HI"
            }
            val targetLocale = if (isHindiLine) Locale("hi", "IN") else Locale.US
            if (engine.language?.language != targetLocale.language) {
                engine.language = targetLocale
            }

            val hasRealName = turn.speaker.isNotEmpty() && !turn.speaker.startsWith("TURN_")
            if (!cinemaMode && dualGenderMode && hasRealName) {
                applyGenderVoiceModel(engine, isHindiLine, turn.gender, 0)
                engine.setPitch(if (turn.gender == Gender.FEMALE) 1.04f else 0.95f)
                engine.setSpeechRate((baseSpeechRate * 0.95f).coerceIn(0.8f, 1.8f))
                val mode = if (isFirstUtterance) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                engine.speak(turn.speaker, mode, null, "spk_${uid}_$tIdx")
                engine.playSilentUtterance(170L, TextToSpeech.QUEUE_ADD, "spkpause_${uid}_$tIdx")
                isFirstUtterance = false
            }

            if (dualGenderMode) {
                val profile = getProfileForTurn(turn)
                applyGenderVoiceModel(engine, isHindiLine, turn.gender, profile.voiceIndex)

                val isExcited = fullLine.contains("!")
                val isQuestion = fullLine.endsWith("?")

                val finalPitch = (profile.pitch + when {
                    turn.isWhisper -> -0.02f
                    isExcited -> 0.03f
                    isQuestion -> 0.02f
                    else -> 0f
                }).coerceIn(0.88f, 1.12f)

                val finalRate = (baseSpeechRate * profile.rateFactor * when {
                    turn.isWhisper -> 0.90f
                    isExcited -> 1.04f
                    fullLine.contains("...") -> 0.94f
                    else -> 1.0f
                }).coerceIn(0.75f, 2.0f)

                engine.setPitch(finalPitch)
                engine.setSpeechRate(finalRate)
            } else {
                engine.setPitch(1.0f)
                engine.setSpeechRate(baseSpeechRate)
            }

            val chunks = fullLine.split(Regex("(?<=[.!?,;])\\s+|\\.\\.\\.+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (chunks.isEmpty()) {
                val mode = if (isFirstUtterance) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                engine.speak(fullLine, mode, null, "line_${uid}_$tIdx")
                isFirstUtterance = false
            } else {
                chunks.forEachIndexed { cIdx, chunk ->
                    val mode = if (isFirstUtterance) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    engine.speak(chunk, mode, null, "chunk_${uid}_${tIdx}_$cIdx")
                    isFirstUtterance = false
                    if (cIdx < chunks.lastIndex) {
                        val pauseMs = if (chunk.endsWith(",") || chunk.endsWith(";")) 85L else 135L
                        engine.playSilentUtterance(pauseMs, TextToSpeech.QUEUE_ADD, "breath_${uid}_${tIdx}_$cIdx")
                    }
                }
            }

            if (tIdx < turns.lastIndex) {
                engine.playSilentUtterance(250L, TextToSpeech.QUEUE_ADD, "turnpause_${uid}_$tIdx")
            }
        }
    }

    private fun applyGenderVoiceModel(engine: TextToSpeech, isHindi: Boolean, gender: Gender, slot: Int) {
        try {
            val preferredName = if (gender == Gender.FEMALE) customFemaleVoice else customMaleVoice
            if (preferredName.isNotEmpty()) {
                val exact = engine.voices?.firstOrNull { it.name == preferredName }
                if (exact != null && (langCode != "AUTO" || exact.locale.language == if (isHindi) "hi" else "en")) {
                    engine.voice = exact
                    return
                }
            }

            val pool = when {
                isHindi && gender == Gender.FEMALE -> hiFemaleVoices
                isHindi && gender == Gender.MALE -> hiMaleVoices
                !isHindi && gender == Gender.FEMALE -> enFemaleVoices
                else -> enMaleVoices
            }
            if (pool.isNotEmpty()) {
                engine.voice = pool[slot % pool.size]
            }
        } catch (_: Exception) {}
    }

    private fun isIgnoredLine(line: String): Boolean {
        if (line.contains('©') || line.contains('®') || line.contains('™')) return true
        val low = line.lowercase().trim()
        val blockedPhrases = listOf(
            "स्लाइड करके बार", "सबटाइटल पर रखें", "कोने से साइज़", "dialogue actor",
            "movie & game dubber", "male & female dubber", "natural voice dubber",
            "subtitles का इंतज़ार", "locked", "reset", "copyright", "(c)", "(r)", "(tm)",
            "all rights reserved", "rights reserved", "trademark", "rockstar games",
            "rockstar north", "take-two", "take two", "interactive software", "licensed to",
            "unauthorized", "duplication", "ported by", "port by", "modded by", "mod by",
            "loading...", "saving...", "do not turn off", "press any key", "press start",
            "tap to continue"
        )
        if (blockedPhrases.any { low.contains(it) }) return true

        val hasYear = Regex("\\b(19|20)\\d{2}\\b").containsMatchIn(low)
        val hasLegalEntity = listOf("inc", "ltd", "llc", "corp", "studio", "interactive", "rights", "reserved", "ported")
            .any { low.contains(it) }
        return hasYear && hasLegalEntity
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

    private fun isValidSubtitle(text: String): Boolean {
        val minLen = if (uncensoredActionMode) 2 else 3
        val minRatio = if (uncensoredActionMode) 0.30f else 0.45f
        if (text.length < minLen) return false
        val letters = text.count { it.isLetter() }
        return letters >= 2 && (letters.toFloat() / text.length) >= minRatio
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
                NotificationChannel(CHANNEL_ID, "GameSub Voice v6.3", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("GameSub Voice v6.3 (Custom Overlay)")
            .setContentText("स्लाइड होने वाला बार और कस्टम सबटाइटल बॉक्स सक्रिय")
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
