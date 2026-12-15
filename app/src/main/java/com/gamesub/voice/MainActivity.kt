package com.gamesub.voice

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var selectedLang = "AUTO"
    private var speechRate = 1.08f
    private var highContrastMode = true
    private var dualGenderMode = true
    private var cinemaMode = true
    private var uncensoredActionMode = true
    private var translateEnToHi = true
    private var smartNarratorMode = false

    private var studioManager: KokoroStudioManager? = null
    private var translatorPreview: SubtitleTranslator? = null
    private lateinit var packStatusText: TextView
    private lateinit var downloadBar: ProgressBar
    private lateinit var translatorStatusText: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            studioManager?.stop()
            savePreferences()
            val serviceIntent = Intent(this, SubtitleVoiceService::class.java).apply {
                action = SubtitleVoiceService.ACTION_START
                putExtra(SubtitleVoiceService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleVoiceService.EXTRA_RESULT_DATA, result.data)
                putExtra(SubtitleVoiceService.EXTRA_LANG, selectedLang)
                putExtra(SubtitleVoiceService.EXTRA_SPEED, speechRate)
                putExtra(SubtitleVoiceService.EXTRA_CONTRAST, highContrastMode)
                putExtra(SubtitleVoiceService.EXTRA_ACTING, dualGenderMode)
                putExtra(SubtitleVoiceService.EXTRA_CINEMA_MODE, cinemaMode)
                putExtra(SubtitleVoiceService.EXTRA_UNCENSORED, uncensoredActionMode)
                putExtra(SubtitleVoiceService.EXTRA_TRANSLATE_EN_TO_HI, translateEnToHi)
                putExtra(SubtitleVoiceService.EXTRA_NARRATOR_MODE, smartNarratorMode)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "GameSub Voice v9.0 तैयार है!", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "स्क्रीन कैप्चर की अनुमति आवश्यक है", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPreferences()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        studioManager = KokoroStudioManager(applicationContext)
        translatorPreview = SubtitleTranslator()

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#121212")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 36, 44, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v9.0"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 4)
        }

        val desc = TextView(this).apply {
            text = "320 MB Studio Voice Pack + Context Sentence & Hindi Dubbing"
            textSize = 13f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 14)
        }

        val studioCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1B2624"))
            setPadding(24, 18, 24, 18)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 14 }
        }

        val installed = studioManager?.is320MbPackInstalled() == true
        packStatusText = TextView(this).apply {
            text = if (installed) {
                "✅ Kokoro 320 MB Studio Voice Pack Installed (${studioManager?.installedSizeMb()} MB)"
            } else {
                "📦 320 MB Studio Voice Pack अभी डाउनलोड नहीं हुआ है (1 बार डाउनलोड करें)"
            }
            textSize = 12f
            setTextColor(Color.parseColor("#A5D6A7"))
            setPadding(0, 0, 0, 6)
        }

        downloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = if (installed) 100 else 0
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 }
        }

        val btnDownload320 = Button(this).apply {
            text = if (installed) "✅ 320 MB Studio Pack Ready" else "⬇️ Download 320 MB Studio Voice Pack"
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            textSize = 13f
            setOnClickListener { start320MbDownload(this) }
        }

        translatorStatusText = TextView(this).apply {
            text = translatorPreview?.statusMessage ?: "ऑफलाइन EN→HI डिक्शनरी जाँची जा रही है..."
            textSize = 12f
            setTextColor(Color.parseColor("#80DEEA"))
            setPadding(0, 10, 0, 6)
        }

        val translateCheck = CheckBox(this).apply {
            text = "🌐 Translate English Subtitles → Hindi Voice"
            setTextColor(Color.parseColor("#FFD54F"))
            isChecked = translateEnToHi
            setOnCheckedChangeListener { _, isChecked ->
                translateEnToHi = isChecked
                savePreferences()
                if (isChecked) {
                    translatorPreview?.checkAndDownloadModel { _, msg -> runOnUiThread { translatorStatusText.text = msg } }
                }
            }
        }

        // पुरानी सेटिंग्स के साथ जुड़ा नया स्मार्ट नरेटर स्विच बटन
        val narratorSwitch = Switch(this).apply {
            text = "🎭 Smart AI Narrator (पहले विश्लेषण व नरेट, फिर डायलॉग)"
            setTextColor(Color.parseColor("#CE93D8"))
            isChecked = smartNarratorMode
            setPadding(0, 8, 0, 6)
            setOnCheckedChangeListener { _, isChecked ->
                smartNarratorMode = isChecked
                savePreferences()
            }
        }

        val btnTestVoices = Button(this).apply {
            text = "🔊 Test Natural Male & Female Voice"
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 }
            setOnClickListener { runNaturalTest() }
        }

        studioCard.addView(packStatusText)
        studioCard.addView(downloadBar)
        studioCard.addView(btnDownload320)
        studioCard.addView(translatorStatusText)
        studioCard.addView(translateCheck)
        studioCard.addView(narratorSwitch)
        studioCard.addView(btnTestVoices)

        val langLabel = TextView(this).apply { text = "सबटाइटल भाषा मोड:"; setTextColor(Color.WHITE); textSize = 15f }
        val radioGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL; setPadding(0, 6, 0, 10) }
        val rbAuto = RadioButton(this).apply { text = "Auto (English + Hindi)"; setTextColor(Color.WHITE); isChecked = (selectedLang == "AUTO"); id = 1 }
        val rbEnglish = RadioButton(this).apply { text = "Only English"; setTextColor(Color.WHITE); isChecked = (selectedLang == "EN"); id = 2 }
        val rbHindi = RadioButton(this).apply { text = "Only Hindi"; setTextColor(Color.WHITE); isChecked = (selectedLang == "HI"); id = 3 }
        radioGroup.addView(rbAuto); radioGroup.addView(rbEnglish); radioGroup.addView(rbHindi)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedLang = when (checkedId) { 2 -> "EN"; 3 -> "HI"; else -> "AUTO" }
            savePreferences()
        }

        val dualGenderCheck = CheckBox(this).apply {
            text = "👨👩 Separate Male & Female Voices"
            setTextColor(Color.parseColor("#80CBC4")); isChecked = dualGenderMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> dualGenderMode = isChecked; savePreferences() }
        }

        val cinemaCheck = CheckBox(this).apply {
            text = "🎬 Cinema Dub Mode (बिना नाम बोले आवाज़ बदलें)"
            setTextColor(Color.parseColor("#E0E0E0")); isChecked = cinemaMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> cinemaMode = isChecked; savePreferences() }
        }

        val uncensoredCheck = CheckBox(this).apply {
            text = "🔥 Uncensored & Action Mode"
            setTextColor(Color.parseColor("#FF8A80")); isChecked = uncensoredActionMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> uncensoredActionMode = isChecked; savePreferences() }
        }

        val contrastCheck = CheckBox(this).apply {
            text = "✨ Subtitle Boost"
            setTextColor(Color.parseColor("#E0E0E0")); isChecked = highContrastMode; setPadding(0, 4, 0, 12)
            setOnCheckedChangeListener { _, isChecked -> highContrastMode = isChecked; savePreferences() }
        }

        val speedText = TextView(this).apply {
            text = String.format(Locale.US, "वॉइस स्पीड: %.2fx", speechRate)
            setTextColor(Color.WHITE); textSize = 15f
        }

        val speedSeekBar = SeekBar(this).apply {
            max = 12; progress = ((speechRate - 0.8f) / 0.1f).toInt().coerceIn(0, 12); setPadding(0, 8, 0, 16)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    speechRate = 0.8f + (progress * 0.1f)
                    speedText.text = String.format(Locale.US, "वॉइस स्पीड: %.2fx", speechRate)
                    savePreferences()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val btnStart = Button(this).apply {
            text = "▶ Start Movie & Game Reader"
            setBackgroundColor(Color.parseColor("#00C853")); setTextColor(Color.BLACK); textSize = 16f; setPadding(36, 22, 36, 22)
            setOnClickListener { checkOverlayAndStart() }
        }

        val btnStop = Button(this).apply {
            text = "■ Stop Service"
            setBackgroundColor(Color.parseColor("#D50000")); setTextColor(Color.WHITE); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = 14 }
            setOnClickListener { stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java)) }
        }

        root.addView(title); root.addView(desc); root.addView(studioCard); root.addView(langLabel); root.addView(radioGroup)
        root.addView(dualGenderCheck); root.addView(cinemaCheck); root.addView(uncensoredCheck); root.addView(contrastCheck)
        root.addView(speedText); root.addView(speedSeekBar); root.addView(btnStart); root.addView(btnStop)

        scroll.addView(root)
        setContentView(scroll)

        translatorPreview?.checkAndDownloadModel { _, msg -> runOnUiThread { translatorStatusText.text = msg } }
    }

    private fun start320MbDownload(btn: Button) {
        val mgr = studioManager ?: return
        if (mgr.is320MbPackInstalled()) {
            Toast.makeText(this, "320 MB Studio Pack पहले से तैयार है!", Toast.LENGTH_SHORT).show()
            return
        }
        btn.isEnabled = false
        CoroutineScope(Dispatchers.IO).launch {
            val ok = mgr.download320MbPackBlocking { pct, status ->
                runOnUiThread {
                    downloadBar.progress = pct
                    packStatusText.text = status
                }
            }
            withContext(Dispatchers.Main) {
                btn.isEnabled = true
                if (ok) {
                    btn.text = "✅ 320 MB Studio Pack Ready"
                    Toast.makeText(this@MainActivity, "320 MB Studio Voice Pack डाउनलोड पूरा!", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@MainActivity, "डाउनलोड अधूरा रहा — इंटरनेट जाँचकर दोबारा दबाएँ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun runNaturalTest() {
        val mgr = studioManager ?: return
        val tr = translatorPreview
        mgr.stop()

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            Toast.makeText(this, "⚠️ Media Volume 0 है! कृपया आवाज़ बढ़ाएँ", Toast.LENGTH_LONG).show()
        }

        CoroutineScope(Dispatchers.IO).launch {
            val useHindi = translateEnToHi || selectedLang == "HI"
            val sampleRaw = "Carl: Get in the car! We have to move right now!"
            val turns = SubtitleDialogueProcessor.parseConversationTurns(
                sampleRaw, uncensoredActionMode, smartNarratorMode, useHindi
            )
            val turn = turns.firstOrNull() ?: return@launch
            val spoken = if (translateEnToHi && tr != null) {
                SubtitleDialogueProcessor.naturalizeHindiDialogue(tr.translateEnToHi(turn.line))
            } else {
                turn.line
            }

            withContext(Dispatchers.Main) {
                translatorStatusText.text = if (smartNarratorMode) "🎭 ${turn.narration} | $spoken" else "🔊 $spoken"
            }

            if (smartNarratorMode && turn.narration.isNotEmpty()) {
                mgr.speakExpressiveBlocking(turn.narration, useHindi, isFemale = false, speed = speechRate)
                Thread.sleep(180L)
            }
            mgr.speakExpressiveBlocking(spoken, useHindi, isFemale = turn.gender == SubtitleDialogueProcessor.Gender.FEMALE, speed = speechRate, isQuestion = turn.isQuestion, isExcited = turn.isExcited)
        }
    }

    private fun savePreferences() {
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putString("lang", selectedLang); putFloat("speed", speechRate)
            putBoolean("contrast", highContrastMode); putBoolean("gender", dualGenderMode)
            putBoolean("cinema", cinemaMode); putBoolean("uncensored", uncensoredActionMode)
            putBoolean("translateEnToHi", translateEnToHi); putBoolean("narratorMode", smartNarratorMode); apply()
        }
    }

    private fun loadPreferences() {
        val p = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)
        selectedLang = p.getString("lang", "AUTO") ?: "AUTO"
        speechRate = p.getFloat("speed", 1.08f)
        highContrastMode = p.getBoolean("contrast", true)
        dualGenderMode = p.getBoolean("gender", true)
        cinemaMode = p.getBoolean("cinema", true)
        uncensoredActionMode = p.getBoolean("uncensored", true)
        translateEnToHi = p.getBoolean("translateEnToHi", true)
        smartNarratorMode = p.getBoolean("narratorMode", false)
    }

    private fun checkOverlayAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "पहले Display Over Other Apps की अनुमति दें", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            pm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            pm.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(captureIntent)
    }

    override fun onDestroy() {
        studioManager?.releaseAll()
        translatorPreview?.close()
        super.onDestroy()
    }
}
// === END OF FILE ===
