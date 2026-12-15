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
        const val EXTRA_USE_SHERPA = "EXTRA_USE_SHERPA"
        const val EXTRA_TRANSLATE_EN_TO_HI = "EXTRA_TRANSLATE_EN_TO_HI"
        private const val CHANNEL_ID = "game_sub_voice_v80"
        private const val NOTIFICATION_ID = 780
    }

    private enum class Gender { MALE, FEMALE }

    private data class DialogueTurn(
        val speaker: String,
        val line: String,
        val gender: Gender,
        val isWhisper: Boolean = false
    )

    private inner class DraggableBarLayout(context: Context) : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var startRawX = 0f
        private var startRawY = 0f
        private var startParamX = 0
        private var startParamY = 0

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX; startRawY = ev.rawY
                    startParamX = barParams.x; startParamY = barParams.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.rawX - startRawX) > touchSlop || abs(ev.rawY - startRawY) > touchSlop) {
                        return true
                    }
                }
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX; startRawY = event.rawY
                    startParamX = barParams.x; startParamY = barParams.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (screenWidth - width).coerceAtLeast(0)
                    val maxY = (screenHeight - height).coerceAtLeast(0)
                    barParams.x = (startParamX + (event.rawX - startRawX).toInt()).coerceIn(0, maxX)
                    barParams.y = (startParamY + (event.rawY - startRawY).toInt()).coerceIn(0, maxY)
                    try { windowManager.updateViewLayout(this, barParams) } catch (_: Exception) {}
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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

    private var sherpaManager: SherpaTtsManager? = null
    private var subtitleTranslator: SubtitleTranslator? = null
    @Volatile private var fallbackTts: TextToSpeech? = null
    @Volatile private var isFallbackTtsReady = false
    @Volatile private var isReadingActive = true
    @Volatile private var isReconfiguring = false
    @Volatile private var isCaptureVisible = true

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
    private var useBuiltInSherpa = true
    private var translateEnToHi = true

    private var lastTurnGender = Gender.FEMALE
    private var lastTurnTimestampMs = 0L
    private var lastTurnWasQuestion = false

    private val femaleNameHints = setOf(
        "KENDL", "CATALINA", "MARIA", "DENISE", "MILLIE", "BARBARA", "HELGA", "KATIE",
        "MICHELLE", "LISA", "SARAH", "ANNA", "EMMA", "SOPHIA", "MAYA", "PRIYA", "ANJALI",
        "NEHA", "POOJA", "RANI", "SITA", "RADHA", "WOMAN", "GIRL", "LADY", "MOM", "MOTHER",
        "SISTER", "QUEEN", "PRINCESS", "FEMALE", "SHE", "MA'AM", "MADAM", "DIDI", "MAA"
    )

    private val maleNameHints = setOf(
        "CARL", "CJ", "SWEET", "RYDER", "SMOKE", "CESAR", "WOOZIE", "TENPENNY", "PULASKI",
        "TRUTH", "ZERO", "TORENO", "TOMMY", "LANCE", "SONNY", "MICHAEL", "FRANKLIN", "TREVOR",
        "ARTHUR", "JOHN", "DUTCH", "RAHUL", "AMIT", "RAJ", "VIJAY", "ARJUN", "VIKRAM",
        "MAN", "BOY", "GUY", "DAD", "FATHER", "BROTHER", "KING", "MALE", "HE", "SIR", "BOSS", "BHAI"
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
        sherpaManager = SherpaTtsManager(applicationContext)
        subtitleTranslator = SubtitleTranslator()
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
            useBuiltInSherpa = intent.getBooleanExtra(EXTRA_USE_SHERPA, true)
            translateEnToHi = intent.getBooleanExtra(EXTRA_TRANSLATE_EN_TO_HI, true)

            setupRecognizer()
            initFallbackTts()
            serviceScope.launch(Dispatchers.IO) { sherpaManager?.prepareAssetsIfNeeded() }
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
        val oldW = screenWidth; val oldH = screenHeight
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

    private fun initFallbackTts() {
        isFallbackTtsReady = false
        try { fallbackTts?.stop(); fallbackTts?.shutdown() } catch (_: Exception) {}
        fallbackTts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                fallbackTts?.language = if (translateEnToHi || langCode == "HI") Locale("hi", "IN") else Locale.US
                fallbackTts?.setSpeechRate(baseSpeechRate)
                fallbackTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {}
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {}
                })
                isFallbackTtsReady = true
            }
        }
    }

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
        val k = if (screenWidth > screenHeight) "land" else "port"
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putInt("box_x_$k", boxParams.x); putInt("box_y_$k", boxParams.y)
            putInt("box_w_$k", boxParams.width); putInt("box_h_$k", boxParams.height)
            putInt("bar_x_$k", barParams.x); putInt("bar_y_$k", barParams.y)
            apply()
        }
    }

    private fun restoreOverlayPositions() {
        val k = if (screenWidth > screenHeight) "land" else "port"
        val p = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)
        val defW = (screenWidth * 0.80).toInt()
        val defH = (screenHeight * 0.16).toInt().coerceAtLeast(120)
        boxParams.width = p.getInt("box_w_$k", defW).coerceIn(180, screenWidth)
        boxParams.height = p.getInt("box_h_$k", defH).coerceIn(75, (screenHeight * 0.65).toInt())
        boxParams.x = p.getInt("box_x_$k", (screenWidth - boxParams.width) / 2).coerceIn(0, (screenWidth - boxParams.width).coerceAtLeast(0))
        boxParams.y = p.getInt("box_y_$k", (screenHeight * 0.74).toInt()).coerceIn(0, (screenHeight - boxParams.height).coerceAtLeast(0))
        barParams.x = p.getInt("bar_x_$k", (screenWidth * 0.10).toInt()).coerceIn(0, (screenWidth - 140).coerceAtLeast(0))
        barParams.y = p.getInt("bar_y_$k", 56).coerceIn(0, (screenHeight - 90).coerceAtLeast(0))
        subtitleBoxView?.let { try { windowManager.updateViewLayout(it, boxParams) } catch (_: Exception) {} }
        barContainerView?.let { try { windowManager.updateViewLayout(it, barParams) } catch (_: Exception) {} }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return
        subtitleBoxView = FrameLayout(this)
        applyBoxBorderStyle(false)

        val resizeHandle = TextView(this).apply {
            text = "↘"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.BLACK)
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
            x = (screenWidth * 0.10).toInt(); y = (screenHeight * 0.74).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f
        subtitleBoxView?.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { initX = boxParams.x; initY = boxParams.y; touchX = e.rawX; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (screenWidth - boxParams.width).coerceAtLeast(0)
                    val maxY = (screenHeight - boxParams.height).coerceAtLeast(0)
                    boxParams.x = (initX + (e.rawX - touchX).toInt()).coerceIn(0, maxX)
                    boxParams.y = (initY + (e.rawY - touchY).toInt()).coerceIn(0, maxY)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams); true
                }
                MotionEvent.ACTION_UP -> { lastSpokenText = ""; saveOverlayPositions(); true }
                else -> false
            }
        }

        var initW = 0; var initH = 0
        resizeHandle.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { initW = boxParams.width; initH = boxParams.height; touchX = e.rawX; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = (screenWidth - boxParams.x).coerceAtLeast(180)
                    val maxH = (screenHeight - boxParams.y).coerceAtLeast(75)
                    boxParams.width = (initW + (e.rawX - touchX).toInt()).coerceIn(180, maxW)
                    boxParams.height = (initH + (e.rawY - touchY).toInt()).coerceIn(75, maxH)
                    windowManager.updateViewLayout(subtitleBoxView, boxParams); true
                }
                MotionEvent.ACTION_UP -> { lastSpokenText = ""; saveOverlayPositions(); true }
                else -> false
            }
        }
        windowManager.addView(subtitleBoxView, boxParams)

        barContainerView = DraggableBarLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }

        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6161616")); cornerRadius = 36f; setStroke(3, Color.parseColor("#8800E676"))
            }
            setPadding(16, 10, 16, 10)
        }

        val dragGrip = 
