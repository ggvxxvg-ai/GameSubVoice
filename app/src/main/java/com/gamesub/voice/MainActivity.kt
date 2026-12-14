package com.gamesub.voice

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var selectedLang = "AUTO"
    private var speechRate = 1.15f
    private var highContrastMode = true
    private var dualGenderMode = true
    private var cinemaMode = true
    private var uncensoredActionMode = true

    private var selectedEnginePkg = ""
    private var selectedMaleVoice = ""
    private var selectedFemaleVoice = ""

    private var previewTts: TextToSpeech? = null
    private lateinit var btnEnginePicker: Button
    private lateinit var btnMalePicker: Button
    private lateinit var btnFemalePicker: Button

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            previewTts?.stop()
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
                putExtra(SubtitleVoiceService.EXTRA_ENGINE_PKG, selectedEnginePkg)
                putExtra(SubtitleVoiceService.EXTRA_MALE_VOICE, selectedMaleVoice)
                putExtra(SubtitleVoiceService.EXTRA_FEMALE_VOICE, selectedFemaleVoice)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "Natural Voice Dubber तैयार है!", Toast.LENGTH_LONG).show()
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

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 38, 44, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v6.2"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 4)
        }

        val desc = TextView(this).apply {
            text = "Natural Human-Like Voices • Custom TTS Engine & Voice Studio"
            textSize = 13f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 18)
        }

        val studioBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            setPadding(24, 20, 24, 20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 18 }
        }

        val studioTitle = TextView(this).apply {
            text = "🎙️ Voice Studio (डाउनलोड की गई आवाज़ें चुनें)"
            textSize = 14f
            setTextColor(Color.parseColor("#40C4FF"))
            setPadding(0, 0, 0, 10)
        }

        btnEnginePicker = Button(this).apply {
            text = if (selectedEnginePkg.isEmpty()) "⚙️ Voice Engine: System Default" else "⚙️ Engine: $selectedEnginePkg"
            setBackgroundColor(Color.parseColor("#2C2C2C"))
            setTextColor(Color.WHITE)
            textSize = 13f
            setOnClickListener { showEnginePickerDialog() }
        }

        btnMalePicker = Button(this).apply {
            text = if (selectedMaleVoice.isEmpty()) "👨 Male Voice: Auto Best" else "👨 Male: ${selectedMaleVoice.takeLast(16)}"
            setBackgroundColor(Color.parseColor("#263238"))
            setTextColor(Color.parseColor("#80CBC4"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 }
            setOnClickListener { showVoicePickerDialog(isFemaleTarget = false) }
        }

        btnFemalePicker = Button(this).apply {
            text = if (selectedFemaleVoice.isEmpty()) "👩 Female Voice: Auto Best" else "👩 Female: ${selectedFemaleVoice.takeLast(16)}"
            setBackgroundColor(Color.parseColor("#311B29"))
            setTextColor(Color.parseColor("#F48FB1"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 }
            setOnClickListener { showVoicePickerDialog(isFemaleTarget = true) }
        }

        val btnDownloadMore = Button(this).apply {
            text = "⬇️ Download More HD Offline Voices"
            setBackgroundColor(Color.parseColor("#1B3B2B"))
            setTextColor(Color.parseColor("#A5D6A7"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 }
            setOnClickListener { openTtsDownloadSettings() }
        }

        studioBox.addView(studioTitle)
        studioBox.addView(btnEnginePicker)
        studioBox.addView(btnMalePicker)
        studioBox.addView(btnFemalePicker)
        studioBox.addView(btnDownloadMore)

        val langLabel = TextView(this).apply {
            text = "सबटाइटल भाषा मोड:"
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 6, 0, 12)
        }

        val rbAuto = RadioButton(this).apply {
            text = "Auto (English + Hindi दोनों एक साथ)"
            setTextColor(Color.WHITE)
            isChecked = (selectedLang == "AUTO")
            id = 1
        }

        val rbEnglish = RadioButton(this).apply {
            text = "Only English (Movies / GTA / PC गेम्स)"
            setTextColor(Color.WHITE)
            isChecked = (selectedLang == "EN")
            id = 2
        }

        val rbHindi = RadioButton(this).apply {
            text = "Only Hindi (हिंदी मूवी व गेम सबटाइटल्स)"
            setTextColor(Color.WHITE)
            isChecked = (selectedLang == "HI")
            id = 3
        }

        radioGroup.addView(rbAuto)
        radioGroup.addView(rbEnglish)
        radioGroup.addView(rbHindi)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedLang = when (checkedId) {
                2 -> "EN"
                3 -> "HI"
                else -> "AUTO"
            }
            savePreferences()
        }

        val dualGenderCheck = CheckBox(this).apply {
            text = "👨👩 Separate Male & Female Voices (बातचीत को बाँटकर बोलें)"
            setTextColor(Color.parseColor("#80CBC4"))
            isChecked = dualGenderMode
            setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> dualGenderMode = isChecked; savePreferences() }
        }

        val cinemaCheck = CheckBox(this).apply {
            text = "🎬 Cinema Dub Mode (मूवी में नाम बोले बिना आवाज़ बदलें)"
            setTextColor(Color.parseColor("#FFD54F"))
            isChecked = cinemaMode
            setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> cinemaMode = isChecked; savePreferences() }
        }

        val uncensoredCheck = CheckBox(this).apply {
            text = "🔥 Uncensored & Action Mode (GTA/मूवी के स्लैंग व तेज़ लाइनें पढ़ें)"
            setTextColor(Color.parseColor("#FF8A80"))
            isChecked = uncensoredActionMode
            setPadding(0, 4, 0, 6)
            setOnCheckedChangeListener { _, isChecked -> uncensoredActionMode = isChecked; savePreferences() }
        }

        val contrastCheck = CheckBox(this).apply {
            text = "✨ Subtitle Boost (हल्के व रंगीन सबटाइटल साफ़ करें)"
            setTextColor(Color.parseColor("#E0E0E0"))
            isChecked = highContrastMode
            setPadding(0, 4, 0, 14)
            setOnCheckedChangeListener { _, isChecked -> highContrastMode = isChecked; savePreferences() }
        }

        val speedText = TextView(this).apply {
            text = String.format(Locale.US, "वॉइस स्पीड: %.2fx", speechRate)
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val speedSeekBar = SeekBar(this).apply {
            max = 12
            progress = ((speechRate - 0.8f) / 0.1f).toInt().coerceIn(0, 12)
            setPadding(0, 8, 0, 18)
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

        val btnTestVoices = Button(this).apply {
            text = "🔊 Test Natural Male & Female Voice"
            setBackgroundColor(Color.parseColor("#263238"))
            setTextColor(Color.parseColor("#40C4FF"))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = 16 }
            setOnClickListener { runVoicePreviewTest() }
        }

        val btnStart = Button(this).apply {
            text = "▶ Start Movie & Game Reader"
            setBackgroundColor(Color.parseColor("#00C853"))
            setTextColor(Color.BLACK)
            textSize = 16f
            setPadding(36, 22, 36, 22)
            setOnClickListener { checkOverlayAndStart() }
        }

        val btnStop = Button(this).apply {
            text = "■ Stop Service"
            setBackgroundColor(Color.parseColor("#D50000"))
            setTextColor(Color.WHITE)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = 14 }
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java))
                Toast.makeText(this@MainActivity, "सर्विस बंद कर दी गई", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(desc)
        root.addView(studioBox)
        root.addView(langLabel)
        root.addView(radioGroup)
        root.addView(dualGenderCheck)
        root.addView(cinemaCheck)
        root.addView(uncensoredCheck)
        root.addView(contrastCheck)
        root.addView(speedText)
        root.addView(speedSeekBar)
        root.addView(btnTestVoices)
        root.addView(btnStart)
        root.addView(btnStop)

        scroll.addView(root)
        setContentView(scroll)

        reinitPreviewTts(selectedEnginePkg)
    }

    private fun reinitPreviewTts(enginePkg: String) {
        try { previewTts?.stop(); previewTts?.shutdown() } catch (_: Exception) {}
        previewTts = if (enginePkg.isEmpty()) {
            TextToSpeech(applicationContext) { }
        } else {
            TextToSpeech(applicationContext, { }, enginePkg)
        }
    }

    private fun showEnginePickerDialog() {
        val engine = previewTts ?: return
        val installed = engine.engines ?: emptyList()
        if (installed.isEmpty()) {
            Toast.makeText(this, "कोई अतिरिक्त TTS इंजन नहीं मिला", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = Array(installed.size + 1) { idx ->
            if (idx == 0) "System Default TTS Engine"
            else "${installed[idx - 1].label} (${installed[idx - 1].name})"
        }

        AlertDialog.Builder(this)
            .setTitle("Voice Engine चुनें (Google / Sherpa-ONNX आदि)")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    selectedEnginePkg = ""
                    btnEnginePicker.text = "⚙️ Voice Engine: System Default"
                } else {
                    val chosen = installed[which - 1]
                    selectedEnginePkg = chosen.name
                    btnEnginePicker.text = "⚙️ Engine: ${chosen.label}"
                }
                selectedMaleVoice = ""
                selectedFemaleVoice = ""
                btnMalePicker.text = "👨 Male Voice: Auto Best"
                btnFemalePicker.text = "👩 Female Voice: Auto Best"
                savePreferences()
                reinitPreviewTts(selectedEnginePkg)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showVoicePickerDialog(isFemaleTarget: Boolean) {
        val engine = previewTts ?: return
        val offlineVoices = engine.voices
            ?.filter { !it.isNetworkConnectionRequired }
            ?.sortedWith(compareBy({ it.locale.language }, { -it.quality }, { it.name }))
            .orEmpty()

        if (offlineVoices.isEmpty()) {
            Toast.makeText(this, "कोई ऑफलाइन वॉइस पैक नहीं मिला — पहले Download बटन दबाएँ", Toast.LENGTH_LONG).show()
            return
        }

        val labels = Array(offlineVoices.size + 1) { idx ->
            if (idx == 0) "Auto Best (स्वचालित)"
            else {
                val v = offlineVoices[idx - 1]
                val gTag = if (SubtitleVoiceService.isFemaleVoiceName(v.name)) "👩" else "👨"
                val qTag = if (v.quality >= Voice.QUALITY_HIGH) "HD" else "Std"
                "$gTag ${v.locale.displayLanguage} (${v.locale.country}) • $qTag • ${v.name.takeLast(14)}"
            }
        }

        AlertDialog.Builder(this)
            .setTitle(if (isFemaleTarget) "👩 Female Voice चुनें (टैप पर सैंपल बजेगा)" else "👨 Male Voice चुनें (टैप पर सैंपल बजेगा)")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    if (isFemaleTarget) {
                        selectedFemaleVoice = ""
                        btnFemalePicker.text = "👩 Female Voice: Auto Best"
                    } else {
                        selectedMaleVoice = ""
                        btnMalePicker.text = "👨 Male Voice: Auto Best"
                    }
                } else {
                    val v = offlineVoices[which - 1]
                    if (isFemaleTarget) {
                        selectedFemaleVoice = v.name
                        btnFemalePicker.text = "👩 Female: ${v.name.takeLast(16)}"
                    } else {
                        selectedMaleVoice = v.name
                        btnMalePicker.text = "👨 Male: ${v.name.takeLast(16)}"
                    }
                    engine.voice = v
                    engine.setPitch(if (isFemaleTarget) 1.05f else 0.95f)
                    engine.setSpeechRate(speechRate)
                    val sample = if (v.locale.language == "hi") "नमस्ते, यह मेरी आवाज़ का सैंपल है।" else "Hello, this is how my voice sounds."
                    engine.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "sample_pick")
                }
                savePreferences()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openTtsDownloadSettings() {
        try {
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "फ़ोन की Settings → Accessibility → Text-to-speech खोलें", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun runVoicePreviewTest() {
        val engine = previewTts ?: return
        val isHindi = selectedLang == "HI"
        val loc = if (isHindi) Locale("hi", "IN") else Locale.US
        engine.language = loc

        val voices = engine.voices
            ?.filter { it.locale.language == loc.language && !it.isNetworkConnectionRequired }
            .orEmpty()

        val maleVoice = voices.firstOrNull { it.name == selectedMaleVoice }
            ?: voices.firstOrNull { !SubtitleVoiceService.isFemaleVoiceName(it.name) }
        val femaleVoice = voices.firstOrNull { it.name == selectedFemaleVoice }
            ?: voices.firstOrNull { SubtitleVoiceService.isFemaleVoiceName(it.name) }

        if (maleVoice != null) engine.voice = maleVoice
        engine.setPitch(0.95f)
        engine.setSpeechRate(speechRate)
        val line1 = if (isHindi) "नमस्ते, अब मेरी आवाज़ पहले से ज़्यादा प्राकृतिक है।" else "Hey there, my voice sounds much more natural now."
        engine.speak(line1, TextToSpeech.QUEUE_FLUSH, null, "test_m")

        engine.playSilentUtterance(280L, TextToSpeech.QUEUE_ADD, "test_p")

        if (femaleVoice != null) engine.voice = femaleVoice
        engine.setPitch(1.05f)
        engine.setSpeechRate((speechRate * 1.02f).coerceIn(0.8f, 2.0f))
        val line2 = if (isHindi) "और मैं फीमेल कैरेक्टर की असली आवाज़ में बोल रही हूँ!" else "And I am speaking in a smooth, natural female voice!"
        engine.speak(line2, TextToSpeech.QUEUE_ADD, null, "test_f")
    }

    private fun savePreferences() {
        getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE).edit().apply {
            putString("lang", selectedLang)
            putFloat("speed", speechRate)
            putBoolean("contrast", highContrastMode)
            putBoolean("gender", dualGenderMode)
            putBoolean("cinema", cinemaMode)
            putBoolean("uncensored", uncensoredActionMode)
            putString("engine", selectedEnginePkg)
            putString("maleVoice", selectedMaleVoice)
            putString("femaleVoice", selectedFemaleVoice)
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
        selectedEnginePkg = p.getString("engine", "") ?: ""
        selectedMaleVoice = p.getString("maleVoice", "") ?: ""
        selectedFemaleVoice = p.getString("femaleVoice", "") ?: ""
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
        try { previewTts?.stop(); previewTts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}
// === END OF FILE ===
