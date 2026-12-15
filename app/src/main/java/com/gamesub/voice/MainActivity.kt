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
import android.speech.tts.TextToSpeech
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
    private var speechRate = 1.15f
    private var highContrastMode = true
    private var dualGenderMode = true
    private var cinemaMode = true
    private var uncensoredActionMode = true
    private var useBuiltInSherpa = true
    private var translateEnToHi = true

    private var sherpaPreview: SherpaTtsManager? = null
    private var translatorPreview: SubtitleTranslator? = null
    private var backupTts: TextToSpeech? = null
    private lateinit var translatorStatusText: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            sherpaPreview?.stop()
            backupTts?.stop()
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
                putExtra(SubtitleVoiceService.EXTRA_USE_SHERPA, useBuiltInSherpa)
                putExtra(SubtitleVoiceService.EXTRA_TRANSLATE_EN_TO_HI, translateEnToHi)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "HD Hindi & English Dubber तैयार है!", Toast.LENGTH_LONG).show()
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

        sherpaPreview = SherpaTtsManager(applicationContext)
        Thread { sherpaPreview?.prepareAssetsIfNeeded() }.start()
        translatorPreview = SubtitleTranslator()
        backupTts = TextToSpeech(applicationContext) { }

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#121212")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 36, 44, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v8.1"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 4)
        }

        val desc = TextView(this).apply {
            text = "HD Neural Voices + Live English → Hindi Voice Dubbing"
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

        val hasModels = sherpaPreview?.hasBundledModels() == true
        val voiceStatusLabel = TextView(this).apply {
            text = if (hasModels) {
                "✅ 4 HD Neural Voices Ready:\n👨 Ryan HD & Pratham HD  |  👩 Lessac HD & Priyamvada HD"
            } else {
                "⚠️ Sherpa मॉडल नहीं मिले (System TTS बैकअप सक्रिय)"
            }
            textSize = 12f
            setTextColor(Color.parseColor("#A5D6A7"))
            setPadding(0, 0, 0, 8)
        }

        translatorStatusText = TextView(this).apply {
            text = translatorPreview?.statusMessage ?: "ऑफलाइन EN→HI डिक्शनरी जाँची जा रही है..."
            textSize = 12f
            setTextColor(Color.parseColor("#80DEEA"))
            setPadding(0, 0, 0, 10)
        }

        val translateCheck = CheckBox(this).apply {
            text = "🌐 Translate English Subtitles → Hindi Voice (अंग्रेज़ी सबटाइटल को हिंदी में बोलें)"
            setTextColor(Color.parseColor("#FFD54F"))
            isChecked = translateEnToHi
            setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked ->
                translateEnToHi = isChecked
                savePreferences()
                if (isChecked) {
                    translatorPreview?.checkAndDownloadModel { _, msg ->
                        runOnUiThread { translatorStatusText.text = msg }
                    }
                }
            }
        }

        val sherpaCheck = CheckBox(this).apply {
            text = "🧠 Use Built-in HD Sherpa-ONNX Voices"
            setTextColor(Color.WHITE)
            isChecked = useBuiltInSherpa
            setOnCheckedChangeListener { _, isChecked -> useBuiltInSherpa = isChecked; savePreferences() }
        }

        val btnTestVoices = Button(this).apply {
            text = "🔊 Test HD Male & Female + EN→HI Dub"
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 }
            setOnClickListener { runHdDubbingTest() }
        }

        studioCard.addView(voiceStatusLabel)
        studioCard.addView(translatorStatusText)
        studioCard.addView(translateCheck)
        studioCard.addView(sherpaCheck)
        studioCard.addView(btnTestVoices)

        val langLabel = TextView(this).apply {
            text = "सबटाइटल भाषा मोड:"
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 6, 0, 10)
        }

        val rbAuto = RadioButton(this).apply { text = "Auto (English + Hindi दोनों एक साथ)"; setTextColor(Color.WHITE); isChecked = (selectedLang == "AUTO"); id = 1 }
        val rbEnglish = RadioButton(this).apply { text = "Only English (Movies / GTA / PC गेम्स)"; setTextColor(Color.WHITE); isChecked = (selectedLang == "EN"); id = 2 }
        val rbHindi = RadioButton(this).apply { text = "Only Hindi (हिंदी मूवी व गेम सबटाइटल्स)"; setTextColor(Color.WHITE); isChecked = (selectedLang == "HI"); id = 3 }

        radioGroup.addView(rbAuto); radioGroup.addView(rbEnglish); radioGroup.addView(rbHindi)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedLang = when (checkedId) { 2 -> "EN"; 3 -> "HI"; else -> "AUTO" }
            savePreferences()
        }

        val dualGenderCheck = CheckBox(this).apply {
            text = "👨👩 Separate Male & Female Voices (बातचीत को बाँटकर बोलें)"
            setTextColor(Color.parseColor("#80CBC4")); isChecked = dualGenderMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> dualGenderMode = isChecked; savePreferences() }
        }

        val cinemaCheck = CheckBox(this).apply {
            text = "🎬 Cinema Dub Mode (मूवी में नाम बोले बिना आवाज़ बदलें)"
            setTextColor(Color.parseColor("#E0E0E0")); isChecked = cinemaMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> cinemaMode = isChecked; savePreferences() }
        }

        val uncensoredCheck = CheckBox(this).apply {
            text = "🔥 Uncensored & Action Mode (GTA/मूवी के स्लैंग व तेज़ लाइनें पढ़ें)"
            setTextColor(Color.parseColor("#FF8A80")); isChecked = uncensoredActionMode; setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> uncensoredActionMode = isChecked; savePreferences() }
        }

        val contrastCheck = CheckBox(this).apply {
            text = "✨ Subtitle Boost (हल्के व रंगीन सबटाइटल साफ़ करें)"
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
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java))
                Toast.makeText(this@MainActivity, "सर्विस बंद कर दी गई", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title); root.addView(desc); root.addView(studioCard); root.addView(langLabel); root.addView(radioGroup)
        root.addView(dualGenderCheck); root.addView(cinemaCheck); root.addView(uncensoredCheck); root.addView(contrastCheck)
        root.addView(speedText); root.addView(speedSeekBar); root.addView(btnStart); root.addView(btnStop)

        scroll.addView(root)
        setContentView(scroll)

        translatorPreview?.checkAndDownloadModel { _, msg -> runOnUiThread { translatorStatusText.text = msg } }
    }

    private fun runHdDubbingTest() {
        val mgr = sherpaPreview ?: return
        val tr = translatorPreview
        mgr.stop()
        backupTts?.stop()

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (vol == 0) {
            Toast.makeText(this, "⚠️ फ़ोन का Media Volume 0 है! कृपया आवाज़ बढ़ाएँ", Toast.LENGTH_LONG).show()
        }

        CoroutineScope(Dispatchers.IO).launch {
            val useHindi = translateEnToHi || selectedLang == "HI"
            val lineMale = if (translateEnToHi && tr != null) {
                tr.translateEnToHi("Carl, get in the car right now!")
            } else if (selectedLang == "HI") {
                "कार्ल, अभी गाड़ी में बैठो!"
            } else {
                "Hey Carl, this is Ryan speaking in high definition neural voice."
            }

            val lineFemale = if (translateEnToHi && tr != null) {
                tr.translateEnToHi("Where are we going? Be careful!")
            } else if (selectedLang == "HI") {
                "हम कहाँ जा रहे हैं? सावधान रहना!"
            } else {
                "And I am Lessac, speaking in a clear studio female voice!"
            }

            withContext(Dispatchers.Main) {
                translatorStatusText.text = "⏳ आवाज़ तैयार हो रही है: $lineMale"
            }

            val ok1 = if (useBuiltInSherpa) mgr.speakBlocking(lineMale, useHindi, isFemale = false, speed = speechRate) else false
            if (ok1) {
                Thread.sleep(220L)
                mgr.speakBlocking(lineFemale, useHindi, isFemale = true, speed = speechRate)
                withContext(Dispatchers.Main) {
                    translatorStatusText.text = "🔊 बोला गया: $lineMale | $lineFemale"
                }
            } else {
                // यदि किसी कारणवश Sherpa में एरर आए, तो उसका कारण दिखाएँ और बैकअप आवाज़ चलाएँ
                val err = mgr.lastError
                withContext(Dispatchers.Main) {
                    translatorStatusText.text = "⚠️ Sherpa ($err) — Backup Voice चल रही है"
                    backupTts?.language = if (useHindi) Locale("hi", "IN") else Locale.US
                    backupTts?.setPitch(0.95f)
                    backupTts?.setSpeechRate(speechRate)
                    backupTts?.speak(lineMale, TextToSpeech.QUEUE_FLUSH, null, "b1")
                }
            }
        }
    }

    private fun savePreferences() {
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putString("lang", selectedLang); putFloat("speed", speechRate)
            putBoolean("contrast", highContrastMode); putBoolean("gender", dualGenderMode)
            putBoolean("cinema", cinemaMode); putBoolean("uncensored", uncensoredActionMode)
            putBoolean("useSherpa", useBuiltInSherpa); putBoolean("translateEnToHi", translateEnToHi)
            apply()
        }
    }

    private fun loadPreferences() {
        val p = getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE)
        selectedLang = p.getString("lang", "AUTO") ?: "AUTO"
        speechRate = p.getFloat("speed", 1.15f)
        highContrastMode = p.getBoolean("contrast", true)
        dualGenderMode = p.getBoolean("gender", true)
        cinemaMode = p.getBoolean("cinema", true)
        uncensoredActionMode = p.getBoolean("uncensored", true)
        useBuiltInSherpa = p.getBoolean("useSherpa", true)
        translateEnToHi = p.getBoolean("translateEnToHi", true)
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
        sherpaPreview?.releaseAll()
        translatorPreview?.close()
        try { backupTts?.stop(); backupTts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}
// === END OF FILE ===
