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

    private inner class DraggableBarLayout(context: Context) : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var startRawX = 0f; private var startRawY = 0f
        private var startParamX = 0; private var startParamY = 0

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startRawX = ev.rawX; startRawY = ev.rawY; startParamX = barParams.x; startParamY = barParams.y }
                MotionEvent.ACTION_MOVE -> if (abs(ev.rawX - startRawX) > touchSlop || abs(ev.rawY - startRawY) > touchSlop) return true
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startRawX = event.rawX; startRawY = event.rawY; startParamX = barParams.x; startParamY = barParams.y; return true }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = (startParamX + (event.rawX - startRawX).toInt()).coerceIn(0, (screenWidth - width).coerceAtLeast(0))
                    barParams.y = (startParamY + (event.rawY - startRawY).toInt()).coerceIn(0, (screenHeight - height).coerceAtLeast(0))
                    try { windowManager.updateViewLayout(this, barParams) } catch (_: Exception) {}
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { saveOverlayPositions(); return true }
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

    @Volatile private var diagReason = "सबटाइटल का इंतज़ार"
    @Volatile private var diagRawOcr = ""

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

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scanJob: Job? = null
    private val debouncedResizeRunnable = Runnable { performSafeLandscapeResize() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) scheduleResize() }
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
                @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            langCode = intent.getStringExtra(EXTRA_LANG) ?: "AUTO"
            baseSpeechRate = intent.getFloatExtra(EXTRA_SPEED, 1.15f)
            highContrastMode = intent.getBooleanExtra(EXTRA_CONTRAST, true)
            dualGenderMode = intent.getBooleanExtra(EXTRA_ACTING, true)
            cinemaMode = intent.getBooleanExtra(EXTRA_CINEMA_MODE, true)
            uncensoredActionMode = intent.getBooleanExtra(EXTRA_UNCENSORED, true)
            useBuiltInSherpa = intent.getBooleanExtra(EXTRA_USE_SHERPA, true)
            translateEnToHi = intent.getBooleanExtra(EXTRA_TRANSLATE_EN_TO_HI, true)

            recognizer = if (langCode == "EN") TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            else TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())

            initFallbackTts()
            serviceScope.launch(Dispatchers.IO) { sherpaManager?.prepareAssetsIfNeeded() }
            setupOverlays()
            if (resultData != null && mediaProjection == null) startScreenCapture(resultCode, resultData)
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); scheduleResize() }
    private fun scheduleResize() { mainHandler.removeCallbacks(debouncedResizeRunnable); mainHandler.postDelayed(debouncedResizeRunnable, 300L) }

    private fun performSafeLandscapeResize() {
        val oldW = screenWidth; val oldH = screenHeight
        updateScreenMetrics()
        if (oldW == screenWidth && oldH == screenHeight) return
        swapImageReaderSurface(); restoreOverlayPositions(); lastSpokenText = ""
        updateLiveTicker("🔄 Screen (${screenWidth}x${screenHeight})")
    }

    private fun swapImageReaderSurface() {
        val vd = virtualDisplay ?: return
        isReconfiguring = true
        try {
            clearCachedFrame()
            val newReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            attachImageListener(newReader)
            vd.resize(screenWidth, screenHeight, screenDensity); vd.setSurface(newReader.surface)
            val old = imageReader; imageReader = newReader
            try { old?.setOnImageAvailableListener(null, null); old?.close() } catch (_: Exception) {}
        } catch (_: Exception) {} finally { isReconfiguring = false }
    }

    private fun clearCachedFrame() { synchronized(frameLock) { cachedFullBitmap?.recycle(); cachedFullBitmap = null } }

    private fun updateScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            screenWidth = b.width().coerceAtLeast(320); screenHeight = b.height().coerceAtLeast(320)
            screenDensity = resources.displayMetrics.densityDpi
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
            screenWidth = m.widthPixels.coerceAtLeast(320); screenHeight = m.heightPixels.coerceAtLeast(320)
            screenDensity = m.densityDpi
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
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) {}
                })
                isFallbackTtsReady = true
            }
        }
    }

    private fun applyBoxBorderStyle(locked: Boolean) {
        subtitleBoxView?.background = GradientDrawable().apply {
            setColor(if (locked) Color.TRANSPARENT else Color.parseColor("#2400E676"))
            setStroke(if (locked) 2 else 5, Color.parseColor(if (locked) "#4400E676" else "#00E676"))
            cornerRadius = 14f
        }
    }

    private fun saveOverlayPositions() {
        val k = if (screenWidth > screenHeight) "land" else "port"
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putInt("box_x_$k", boxParams.x); putInt("box_y_$k", boxParams.y)
            putInt("box_w_$k", boxParams.width); putInt("box_h_$k", boxParams.height)
            putInt("bar_x_$k", barParams.x); putInt("bar_y_$k", barParams.y); apply()
        }
    }

    private fun restoreOverlayPositions() {
        val k = if (screenWidth > screenHeight) "land" else "port"
        val p = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)
        boxParams.width = p.getInt("box_w_$k", (screenWidth * 0.80).toInt()).coerceIn(180, screenWidth)
        boxParams.height = p.getInt("box_h_$k", (screenHeight * 0.16).toInt().coerceAtLeast(120)).coerceIn(75, (screenHeight * 0.65).toInt())
        boxParams.x = p.getInt("box_x_$k", (screenWidth - boxParams.width) / 2).coerceIn(0, (screenWidth - boxParams.width).coerceAtLeast(0))
        boxParams.y = p.getInt("box_y_$k", (screenHeight * 0.74).toInt()).coerceIn(0, (screenHeight - boxParams.height).coerceAtLeast(0))
        barParams.x = p.getInt("bar_x_$k", (screenWidth * 0.10).toInt()).coerceIn(0, (screenWidth - 140).coerceAtLeast(0))
        barParams.y = p.getInt("bar_y_$k", 56).coerceIn(0, (screenHeight - 90).coerceAtLeast(0))
        subtitleBoxView?.let { try { windowManager.updateViewLayout(it, boxParams) } catch (_: Exception) {} }
        barContainerView?.let { try { windowManager.updateViewLayout(it, barParams) } catch (_: Exception) {} }
    }

    private fun setupOverlays() {
        if (subtitleBoxView != null) return
        subtitleBoxView = FrameLayout(this); applyBoxBorderStyle(false)
        val resizeHandle = TextView(this).apply {
            text = "↘"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.BLACK)
            background = GradientDrawable().apply { setColor(Color.parseColor("#00E676")); cornerRadius = 10f }
        }
        subtitleBoxView?.addView(resizeHandle, FrameLayout.LayoutParams(52, 52, Gravity.BOTTOM or Gravity.END))

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        boxParams = WindowManager.LayoutParams((screenWidth * 0.80).toInt(), (screenHeight * 0.16).toInt(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = (screenWidth * 0.10).toInt(); y = (screenHeight * 0.74).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f
        subtitleBoxView?.setOnTouchListener { _, e ->
            if (isBoxLocked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { initX = boxParams.x; initY = boxParams.y; touchX = e.rawX; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    boxParams.x = (initX + (e.rawX - touchX).toInt()).coerceIn(0, (screenWidth - boxParams.width).coerceAtLeast(0))
                    boxParams.y = (initY + (e.rawY - touchY).toInt()).coerceIn(0, (screenHeight - boxParams.height).coerceAtLeast(0))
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
                    boxParams.width = (initW + (e.rawX - touchX).toInt()).coerceIn(180, (screenWidth - boxParams.x).coerceAtLeast(180))
                    boxParams.height = (initH + (e.rawY - touchY).toInt()).coerceIn(75, (screenHeight - boxParams.y).coerceAtLeast(75))
                    windowManager.updateViewLayout(subtitleBoxView, boxParams); true
                }
                MotionEvent.ACTION_UP -> { lastSpokenText = ""; saveOverlayPositions(); true }
                else -> false
            }
        }
        windowManager.addView(subtitleBoxView, boxParams)

        barContainerView = DraggableBarLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(Color.parseColor("#E6161616")); cornerRadius = 36f; setStroke(3, Color.parseColor("#8800E676")) }
            setPadding(16, 10, 16, 10)
        }
        val dragGrip = TextView(this).apply { text = "⋮⋮"; setTextColor(Color.parseColor("#00E676")); textSize = 16f; setPadding(10, 6, 12, 6) }
        val btnToggle = TextView(this).apply {
            text = "⏸"; setTextColor(Color.parseColor("#00E676")); textSize = 15f; setPadding(14, 6, 14, 6)
            setOnClickListener {
                isReadingActive = !isReadingActive; text = if (isReadingActive) "⏸" else "▶"
                if (!isReadingActive) { sherpaManager?.stop(); fallbackTts?.stop(); updateLiveTicker("⏸ Paused") }
                else { lastSpokenText = ""; updateLiveTicker("👀 Scanning...") }
            }
        }
        val btnHindiDub = TextView(this).apply {
            text = if (translateEnToHi) "🌐HI" else "EN"
            setTextColor(if (translateEnToHi) Color.parseColor("#FFD54F") else Color.WHITE); textSize = 12f; setPadding(10, 6, 10, 6)
            setOnClickListener {
                translateEnToHi = !translateEnToHi; text = if (translateEnToHi) "🌐HI" else "EN"
                setTextColor(if (translateEnToHi) Color.parseColor("#FFD54F") else Color.WHITE); lastSpokenText = ""
                updateLiveTicker(if (translateEnToHi) "🌐 EN → HI Voice ON" else "🔤 Original Voice")
            }
        }
        val btnLock = TextView(this).apply {
            text = "🔓 Lock"; setTextColor(Color.WHITE); textSize = 13f; setPadding(10, 6, 10, 6)
            setOnClickListener {
                isBoxLocked = !isBoxLocked; text = if (isBoxLocked) "🔒 Locked" else "🔓 Lock"
                resizeHandle.visibility = if (isBoxLocked) View.GONE else View.VISIBLE; applyBoxBorderStyle(isBoxLocked)
                boxParams.flags = if (isBoxLocked) boxParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                else boxParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                windowManager.updateViewLayout(subtitleBoxView, boxParams); saveOverlayPositions()
            }
        }
        val btnReset = TextView(this).apply {
            text = "↻"; setTextColor(Color.parseColor("#FFD54F")); textSize = 16f; setPadding(12, 6, 12, 6)
            setOnClickListener { lastSpokenText = ""; pendingCandidateText = ""; sherpaManager?.stop(); updateScreenMetrics(); swapImageReaderSurface(); initFallbackTts(); updateLiveTicker("↻ Reset") }
        }
        val btnDiag = TextView(this).apply {
            text = "🩺"; setTextColor(Color.parseColor("#40C4FF")); textSize = 15f; setPadding(12, 6, 12, 6)
            setOnClickListener {
                val msg = "Frames:$totalFramesReceived | Model:${subtitleTranslator?.isModelReady} | $diagReason"
                updateLiveTicker("🩺 $msg"); Toast.makeText(this@SubtitleVoiceService, msg, Toast.LENGTH_LONG).show()
            }
        }
        val btnCollapse = TextView(this).apply {
            text = "➖"; setTextColor(Color.parseColor("#B0BEC5")); textSize = 14f; setPadding(10, 6, 10, 6)
            setOnClickListener {
                isBarCollapsed = !isBarCollapsed; text = if (isBarCollapsed) "➕" else "➖"
                val vis = if (isBarCollapsed) View.GONE else View.VISIBLE
                btnHindiDub.visibility = vis; btnLock.visibility = vis; btnReset.visibility = vis; btnDiag.visibility = vis; liveTickerView?.visibility = vis
            }
        }
        val btnClose = TextView(this).apply { text = "✕"; setTextColor(Color.parseColor("#FF5252")); textSize = 15f; setPadding(10, 6, 10, 6); setOnClickListener { stopSelf() } }

        controlBar.addView(dragGrip); controlBar.addView(btnToggle); controlBar.addView(btnHindiDub); controlBar.addView(btnLock)
        controlBar.addView(btnReset); controlBar.addView(btnDiag); controlBar.addView(btnCollapse); controlBar.addView(btnClose)

        liveTickerView = TextView(this).apply {
            text = if (translateEnToHi) "🌐 EN→HI HD Dubber तैयार है" else "🧠 HD Dubber तैयार है"
            textSize = 11f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = 720
            setTextColor(Color.parseColor("#E0F2F1")); background = GradientDrawable().apply { setColor(Color.parseColor("#CC000000")); cornerRadius = 16f }; setPadding(16, 4, 16, 4)
        }
        barContainerView?.addView(controlBar); barContainerView?.addView(liveTickerView)

        barParams = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = (screenWidth * 0.10).toInt(); y = 56
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        windowManager.addView(barContainerView, barParams); restoreOverlayPositions()
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        updateScreenMetrics()
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                isCaptureVisible = isVisible
                if (!isVisible) { clearCachedFrame(); lastSpokenText = ""; updateLiveTicker("⚠️ Entire Screen चुनें!") }
                else updateLiveTicker("👀 Scanning...")
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        attachImageListener(reader); imageReader = reader
        virtualDisplay = mediaProjection?.createVirtualDisplay("SubCaptureV80", screenWidth, screenHeight, screenDensity, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, captureHandler)
        startAutoScanLoop()
    }

    private fun attachImageListener(reader: ImageReader) {
        reader.setOnImageAvailableListener({ r ->
            if (isReconfiguring || !isCaptureVisible) { try { r.acquireLatestImage()?.close() } catch (_: Exception) {}; return@setOnImageAvailableListener }
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameCopyMs < 260L) { try { r.acquireLatestImage()?.close() } catch (_: Exception) {}; return@setOnImageAvailableListener }
            val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val totalW = screenWidth + (plane.rowStride - plane.pixelStride * screenWidth) / plane.pixelStride
                synchronized(frameLock) {
                    var target = cachedFullBitmap
                    if (target == null || target.isRecycled || target.width != totalW || target.height != screenHeight) {
                        target?.recycle(); target = Bitmap.createBitmap(totalW, screenHeight, Bitmap.Config.ARGB_8888); cachedFullBitmap = target
                    }
                    plane.buffer.rewind(); target.copyPixelsFromBuffer(plane.buffer); lastFrameCopyMs = now; totalFramesReceived++
                }
            } catch (_: Exception) {} finally { image.close() }
        }, captureHandler)
    }

    private fun startAutoScanLoop() {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (isReadingActive && !isReconfiguring && isCaptureVisible) {
                        val cropped = captureSubtitleBoxBitmap()
                        if (cropped != null) {
                            val processed = if (highContrastMode) SubtitleDialogueProcessor.enhanceBitmapForOcr(cropped) else cropped
                            val rawText = withTimeoutOrNull(1200L) { runOcr(processed) } ?: ""
                            if (processed !== cropped) processed.recycle()
                            cropped.recycle()

                            val turns = SubtitleDialogueProcessor.parseConversationTurns(rawText, uncensoredActionMode)
                            val combined = turns.joinToString(" ") { it.line }.trim()
                            diagRawOcr = combined

                            if (combined.isEmpty()) {
                                emptyScanCount++; if (emptyScanCount >= 4) lastSpokenText = ""
                            } else if (SubtitleDialogueProcessor.isValidSubtitle(combined, uncensoredActionMode) &&
                                SubtitleDialogueProcessor.similarityPct(combined, lastSpokenText) < 65
                            ) {
                                emptyScanCount = 0
                                val ready = if (uncensoredActionMode) (combined == pendingCandidateText || combined.length >= 4)
                                else (combined == pendingCandidateText || combined.length > 15)

                                if (ready) {
                                    lastSpokenText = combined; pendingCandidateText = ""
                                    val finalTurns = if (translateEnToHi && subtitleTranslator != null) {
                                        turns.map { t ->
                                            val exp = SubtitleDialogueProcessor.expandAbbreviations(t.line)
                                            val hi = subtitleTranslator!!.translateEnToHi(exp)
                                            t.copy(line = hi.ifEmpty { exp })
                                        }
                                    } else turns

                                    diagReason = "बोला गया"
                                    updateLiveTicker(finalTurns.joinToString(" | ") { "${if (it.gender == SubtitleDialogueProcessor.Gender.FEMALE) "👩" else "👨"} ${it.line}" })
                                    speakTurns(finalTurns)
                                } else {
                                    pendingCandidateText = combined
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
                delay(320L)
            }
        }
    }

    private suspend fun speakTurns(turns: List<SubtitleDialogueProcessor.DialogueTurn>) {
        if (turns.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            audioManager.requestAudioFocus(req)
        }
        val mgr = sherpaManager
        if (useBuiltInSherpa && mgr != null && mgr.hasBundledModels()) {
            withContext(Dispatchers.IO) {
                turns.forEachIndexed { idx, turn ->
                    if (!isReadingActive) return@forEachIndexed
                    val line = SubtitleDialogueProcessor.expandAbbreviations(turn.line)
                    if (line.isEmpty()) return@forEachIndexed
                    val isHindi = if (langCode == "AUTO") line.any { it in '\u0900'..'\u097F' } else (langCode == "HI")
                    val isFem = dualGenderMode && (turn.gender == SubtitleDialogueProcessor.Gender.FEMALE)
                    val hasName = turn.speaker.isNotEmpty() && !turn.speaker.startsWith("TURN_")
                    if (!cinemaMode && dualGenderMode && hasName) { mgr.speakBlocking(turn.speaker, isHindi, isFem, baseSpeechRate * 0.95f, 1.0f); delay(140L) }
                    val spd = if (turn.isWhisper) 0.88f else if (line.contains("!")) 1.05f else 1.0f
                    val pit = if (turn.isWhisper) 0.96f else if (line.contains("!")) 1.03f else 1.0f
                    mgr.speakBlocking(line, isHindi, isFem, baseSpeechRate * spd, pit)
                    if (idx < turns.lastIndex) delay(220L)
                }
            }
        } else if (isFallbackTtsReady) {
            val uid = System.currentTimeMillis()
            turns.forEachIndexed { idx, turn ->
                val line = SubtitleDialogueProcessor.expandAbbreviations(turn.line)
                val isHindi = if (langCode == "AUTO") line.any { it in '\u0900'..'\u097F' } else (langCode == "HI")
                fallbackTts?.language = if (isHindi) Locale("hi", "IN") else Locale.US
                fallbackTts?.setPitch(if (dualGenderMode && turn.gender == SubtitleDialogueProcessor.Gender.FEMALE) 1.06f else 0.95f)
                fallbackTts?.setSpeechRate(baseSpeechRate)
                fallbackTts?.speak(line, if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "fb_${uid}_$idx")
            }
        }
    }

    private fun captureSubtitleBoxBitmap(): Bitmap? {
        if (isReconfiguring || !isCaptureVisible) return null
        val box = subtitleBoxView ?: return null
        synchronized(frameLock) {
            val bmp = cachedFullBitmap ?: return null
            if (bmp.isRecycled) return null
            val loc = IntArray(2); box.getLocationOnScreen(loc)
            if (loc[0] >= bmp.width - 20 || loc[1] >= bmp.height - 20) return null
            val x = loc[0].coerceAtLeast(0); val y = loc[1].coerceAtLeast(0)
            val w = box.width.coerceAtMost(bmp.width - x); val h = box.height.coerceAtMost(bmp.height - y)
            return if (w > 20 && h > 20) try { Bitmap.createBitmap(bmp, x, y, w, h) } catch (_: Exception) { null } else null
        }
    }

    private suspend fun runOcr(bmp: Bitmap): String = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) }
            .addOnFailureListener { if (cont.isActive) cont.resume("") }
    }

    private fun updateLiveTicker(msg: String) { mainHandler.post { liveTickerView?.text = msg } }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL_ID, "GameSub Voice v8.0", NotificationManager.IMPORTANCE_LOW))
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("GameSub Voice v8.0 (HD + EN→HI Dub)").setContentText("हाई-क्वालिटी वॉइस और हिंदी डबिंग सक्रिय").setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(debouncedResizeRunnable); scanJob?.cancel(); serviceScope.cancel()
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        sherpaManager?.releaseAll(); subtitleTranslator?.close()
        try { fallbackTts?.stop(); fallbackTts?.shutdown() } catch (_: Exception) {}
        if (::recognizer.isInitialized) recognizer.close()
        clearCachedFrame(); virtualDisplay?.release(); imageReader?.close(); mediaProjection?.stop(); captureThread?.quitSafely()
        subtitleBoxView?.let { windowManager.removeView(it) }; barContainerView?.let { windowManager.removeView(it) }
        super.onDestroy()
    }
}
// === END OF FILE ===
