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
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var selectedLang = "AUTO"
    private var speechRate = 1.20f
    private var highContrastMode = true
    private var expressiveActing = true
    private var speakSpeakerName = true

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, SubtitleVoiceService::class.java).apply {
                action = SubtitleVoiceService.ACTION_START
                putExtra(SubtitleVoiceService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleVoiceService.EXTRA_RESULT_DATA, result.data)
                putExtra(SubtitleVoiceService.EXTRA_LANG, selectedLang)
                putExtra(SubtitleVoiceService.EXTRA_SPEED, speechRate)
                putExtra(SubtitleVoiceService.EXTRA_CONTRAST, highContrastMode)
                putExtra(SubtitleVoiceService.EXTRA_ACTING, expressiveActing)
                putExtra(SubtitleVoiceService.EXTRA_SPEAK_NAME, speakSpeakerName)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "Dialogue Actor तैयार है! अब अपना गेम खोलें।", Toast.LENGTH_LONG).show()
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

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v4.0"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 8)
        }

        val desc = TextView(this).apply {
            text = "Expressive Character Dialogue Acting & Live Subtitle Reader"
            textSize = 13f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 28)
        }

        val langLabel = TextView(this).apply {
            text = "सबटाइटल भाषा मोड:"
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 8, 0, 20)
        }

        val rbAuto = RadioButton(this).apply {
            text = "Auto (English + Hindi दोनों एक साथ)"
            setTextColor(Color.WHITE)
            isChecked = true
            id = 1
        }

        val rbEnglish = RadioButton(this).apply {
            text = "Only English (GTA / PC गेम्स के लिए)"
            setTextColor(Color.WHITE)
            id = 2
        }

        val rbHindi = RadioButton(this).apply {
            text = "Only Hindi (हिंदी सबटाइटल्स)"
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

        val actingCheck = CheckBox(this).apply {
            text = "🎭 Expressive Acting (हर किरदार की अलग आवाज़ + इमोशन)"
            setTextColor(Color.parseColor("#80CBC4"))
            isChecked = true
            setPadding(0, 6, 0, 10)
            setOnCheckedChangeListener { _, isChecked -> expressiveActing = isChecked }
        }

        val nameCheck = CheckBox(this).apply {
            text = "🗣️ नाम बोलकर पॉज़ लें (जैसे: 'Carl ... [pause] Let's go!')"
            setTextColor(Color.parseColor("#E0E0E0"))
            isChecked = true
            setPadding(0, 6, 0, 10)
            setOnCheckedChangeListener { _, isChecked -> speakSpeakerName = isChecked }
        }

        val contrastCheck = CheckBox(this).apply {
            text = "✨ PC Port Boost (रंगीन व हल्के सबटाइटल साफ़ करें)"
            setTextColor(Color.parseColor("#E0E0E0"))
            isChecked = true
            setPadding(0, 6, 0, 24)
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
            setPadding(0, 12, 0, 32)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    speechRate = 0.8f + (progress * 0.1f)
                    speedText.text = String.format("वॉइस स्पीड: %.1fx", speechRate)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val btnStart = Button(this).apply {
            text = "▶ Start Dialogue Reader"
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
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = 18 }
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java))
                Toast.makeText(this@MainActivity, "सर्विस बंद कर दी गई", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(desc)
        root.addView(langLabel)
        root.addView(radioGroup)
        root.addView(actingCheck)
        root.addView(nameCheck)
        root.addView(contrastCheck)
        root.addView(speedText)
        root.addView(speedSeekBar)
        root.addView(btnStart)
        root.addView(btnStop)

        scroll.addView(root)
        setContentView(scroll)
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
}
// === END OF FILE ===
