package com.gamesub.voice

import android.Manifest
import android.app.Activity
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
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var selectedLang = "AUTO"
    private var speechRate = 1.20f
    private var highContrastMode = true
    private var dualGenderMode = true
    private var cinemaMode = true
    private var previewTts: TextToSpeech? = null

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            previewTts?.stop()
            val serviceIntent = Intent(this, SubtitleVoiceService::class.java).apply {
                action = SubtitleVoiceService.ACTION_START
                putExtra(SubtitleVoiceService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleVoiceService.EXTRA_RESULT_DATA, result.data)
                putExtra(SubtitleVoiceService.EXTRA_LANG, selectedLang)
                putExtra(SubtitleVoiceService.EXTRA_SPEED, speechRate)
                putExtra(SubtitleVoiceService.EXTRA_CONTRAST, highContrastMode)
                putExtra(SubtitleVoiceService.EXTRA_ACTING, dualGenderMode)
                putExtra(SubtitleVoiceService.EXTRA_CINEMA_MODE, cinemaMode)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "Male & Female Voice Dubber तैयार है!", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "स्क्रीन कैप्चर की अनुमति आवश्यक है", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        previewTts = TextToSpeech(applicationContext) { }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 44, 48, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v6.0"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 6)
        }

        val desc = TextView(this).apply {
            text = "Dual Male & Female Character Voices • Movie & Game Dubber"
            textSize = 13f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 22)
        }

        val langLabel = TextView(this).apply {
            text = "सबटाइटल भाषा मोड:"
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 6, 0, 16)
        }

        val rbAuto = RadioButton(this).apply {
            text = "Auto (English + Hindi दोनों एक साथ)"
            setTextColor(Color.WHITE)
            isChecked = true
            id = 1
        }

        val rbEnglish = RadioButton(this).apply {
            text = "Only English (Movies / GTA / PC गेम्स)"
            setTextColor(Color.WHITE)
            id = 2
        }

        val rbHindi = RadioButton(this).apply {
            text = "Only Hindi (हिंदी मूवी व गेम सबटाइटल्स)"
            setTextColor(Color.WHITE)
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
        }

        val dualGenderCheck = CheckBox(this).apply {
            text = "👨👩 Separate Male & Female Voices (बातचीत को बाँटकर अलग आवाज़ में बोलें)"
            setTextColor(Color.parseColor("#80CBC4"))
            isChecked = true
            setPadding(0, 6, 0, 8)
            setOnCheckedChangeListener { _, isChecked -> dualGenderMode = isChecked }
        }

        val cinemaCheck = CheckBox(this).apply {
            text = "🎬 Cinema Dub Mode (मूवी में नाम बोले बिना सीधे किरदार की आवाज़ बदलें)"
            setTextColor(Color.parseColor("#FFD54F"))
            isChecked = true
            setPadding(0, 6, 0, 8)
            setOnCheckedChangeListener { _, isChecked -> cinemaMode = isChecked }
        }

        val contrastCheck = CheckBox(this).apply {
            text = "✨ Subtitle Boost (हल्के व रंगीन सबटाइटल साफ़ करें)"
            setTextColor(Color.parseColor("#E0E0E0"))
            isChecked = true
            setPadding(0, 6, 0, 18)
            setOnCheckedChangeListener { _, isChecked -> highContrastMode = isChecked }
        }

        val speedText = TextView(this).apply {
            text = "वॉइस स्पीड: 1.2x"
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val speedSeekBar = SeekBar(this).apply {
            max = 12
            progress = 4
            setPadding(0, 10, 0, 22)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    speechRate = 0.8f + (progress * 0.1f)
                    speedText.text = String.format("वॉइस स्पीड: %.1fx", speechRate)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        // दोनों आवाज़ों को टेस्ट करने का बटन
        val btnTestVoices = Button(this).apply {
            text = "🔊 Test Male & Female Voice"
            setBackgroundColor(Color.parseColor("#263238"))
            setTextColor(Color.parseColor("#40C4FF"))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = 20 }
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
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = 16 }
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java))
                Toast.makeText(this@MainActivity, "सर्विस बंद कर दी गई", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(desc)
        root.addView(langLabel)
        root.addView(radioGroup)
        root.addView(dualGenderCheck)
        root.addView(cinemaCheck)
        root.addView(contrastCheck)
        root.addView(speedText)
        root.addView(speedSeekBar)
        root.addView(btnTestVoices)
        root.addView(btnStart)
        root.addView(btnStop)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun runVoicePreviewTest() {
        val engine = previewTts ?: return
        val isHindi = selectedLang == "HI"
        val loc = if (isHindi) Locale("hi", "IN") else Locale.US
        engine.language = loc

        val voices = engine.voices
            ?.filter { it.locale.language == loc.language && !it.isNetworkConnectionRequired }
            .orEmpty()

        val femaleVoice = voices.firstOrNull { SubtitleVoiceService.isFemaleVoiceName(it.name) }
        val maleVoice = voices.firstOrNull { !SubtitleVoiceService.isFemaleVoiceName(it.name) }

        if (maleVoice != null) engine.voice = maleVoice
        engine.setPitch(0.85f)
        engine.setSpeechRate(speechRate)
        val line1 = if (isHindi) "नमस्ते, मैं मेल कैरेक्टर की आवाज़ हूँ।" else "Hey there, this is the male character voice."
        engine.speak(line1, TextToSpeech.QUEUE_FLUSH, null, "test_m")

        engine.playSilentUtterance(320L, TextToSpeech.QUEUE_ADD, "test_p")

        if (femaleVoice != null) engine.voice = femaleVoice
        engine.setPitch(1.16f)
        engine.setSpeechRate((speechRate * 1.03f).coerceIn(0.8f, 2.0f))
        val line2 = if (isHindi) "और मैं फीमेल कैरेक्टर की आवाज़ हूँ!" else "And I am speaking in the female character voice!"
        engine.speak(line2, TextToSpeech.QUEUE_ADD, null, "test_f")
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
