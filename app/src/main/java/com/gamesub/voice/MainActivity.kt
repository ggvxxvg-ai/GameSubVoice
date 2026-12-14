package com.gamesub.voice

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("GameSubPrefs", Context.MODE_PRIVATE) }

    private var selectedLang = "AUTO"
    private var speechRate = 1.20f
    private var highContrastMode = true
    private var expressiveActing = true
    private var speakSpeakerName = true

    private var startIconText = "▶"
    private var pauseIconText = "⏸"
    private var iconColorHex = "#00E676"
    private var iconSizeSp = 16f
    private var barAlpha = 215
    private var compactMode = false

    private lateinit var previewBtn: TextView
    private lateinit var previewBox: LinearLayout

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            savePrefs()
            val serviceIntent = Intent(this, SubtitleVoiceService::class.java).apply {
                action = SubtitleVoiceService.ACTION_START
                putExtra(SubtitleVoiceService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleVoiceService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "तैयार है! Start/Pause आइकॉन को स्क्रीन पर कहीं भी खींच सकते हैं।", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "स्क्रीन कैप्चर की अनुमति आवश्यक है", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPrefs()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#121212")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 44, 44, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "GameSub Voice v4.4"
            textSize = 22f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, 6)
        }

        val desc = TextView(this).apply {
            text = "Movable Custom Start/Pause Icon & Dialogue Acting"
            textSize = 13f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 22)
        }

        // --- कस्टमाइज़ेशन कार्ड ---
        val customCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E1E1E"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#33FFFFFF"))
            }
            setPadding(28, 24, 28, 24)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 24 }
        }

        val customHeader = TextView(this).apply {
            text = "🎛️ Start/Pause आइकॉन कस्टमाइज़ेशन"
            textSize = 15f
            setTextColor(Color.parseColor("#80CBC4"))
            setPadding(0, 0, 0, 14)
        }

        // लाइव प्रीव्यू बार
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 16)
        }

        previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(22, 10, 22, 10)
        }

        val previewGrip = TextView(this).apply {
            text = "⠿ "
            textSize = 14f
            setTextColor(Color.parseColor("#99FFFFFF"))
        }

        previewBtn = TextView(this).apply {
            text = "$pauseIconText  /  $startIconText"
        }
        previewBox.addView(previewGrip)
        previewBox.addView(previewBtn)
        previewRow.addView(previewBox)

        // आइकॉन प्रीसेट बटन
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 12)
        }
        val presets = listOf("▶" to "⏸", "🔊" to "🔇", "🎙️" to "⏹️", "ON" to "OFF")
        val etStart = EditText(this).apply {
            setText(startIconText); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            hint = "Start"; gravity = Gravity.CENTER; textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val etPause = EditText(this).apply {
            setText(pauseIconText); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            hint = "Pause"; gravity = Gravity.CENTER; textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

        presets.forEach { (st, pa) ->
            val chip = Button(this).apply {
                text = "$st/$pa"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#2C2C2C"))
                setPadding(12, 6, 12, 6)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(6, 0, 6, 0) }
                setOnClickListener {
                    startIconText = st; pauseIconText = pa
                    etStart.setText(st); etPause.setText(pa)
                    refreshPreview()
                }
            }
            presetRow.addView(chip)
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 14)
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                startIconText = etStart.text.toString().ifBlank { "▶" }
                pauseIconText = etPause.text.toString().ifBlank { "⏸" }
                refreshPreview()
            }
        }
        etStart.addTextChangedListener(watcher)
        etPause.addTextChangedListener(watcher)
        inputRow.addView(etStart); inputRow.addView(etPause)

        // रंग चुनने के बटन
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 14)
        }
        val colors = listOf("#00E676", "#00E5FF", "#FFD54F", "#FF5252", "#FFFFFF")
        colors.forEach { hex ->
            val dot = Button(this).apply {
                text = "●"
                textSize = 16f
                setTextColor(Color.parseColor(hex))
                setBackgroundColor(Color.parseColor("#262626"))
                layoutParams = LinearLayout.LayoutParams(95, 85).apply { setMargins(8, 0, 8, 0) }
                setOnClickListener {
                    iconColorHex = hex
                    refreshPreview()
                }
            }
            colorRow.addView(dot)
        }

        // आइकॉन साइज़ SeekBar
        val sizeLabel = TextView(this).apply {
            text = "आइकॉन साइज़: ${iconSizeSp.toInt()}sp"
            setTextColor(Color.WHITE); textSize = 13f
        }
        val sizeSeek = SeekBar(this).apply {
            max = 16 // 12sp to 28sp
            progress = (iconSizeSp - 12f).toInt().coerceIn(0, 16)
            setPadding(0, 6, 0, 14)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    iconSizeSp = 12f + p
                    sizeLabel.text = "आइकॉन साइज़: ${iconSizeSp.toInt()}sp"
                    refreshPreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        // पारदर्शिता (Opacity) SeekBar
        val alphaLabel = TextView(this).apply {
            text = "बैकग्राउंड पारदर्शिता: ${(barAlpha * 100) / 255}%"
            setTextColor(Color.WHITE); textSize = 13f
        }
        val alphaSeek = SeekBar(this).apply {
            max = 195 // 60 to 255
            progress = (barAlpha - 60).coerceIn(0, 195)
            setPadding(0, 6, 0, 12)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    barAlpha = 60 + p
                    alphaLabel.text = "बैकग्राउंड पारदर्शिता: ${(barAlpha * 100) / 255}%"
                    refreshPreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val compactCheck = CheckBox(this).apply {
            text = "केवल छोटा Start/Pause आइकॉन दिखाएं (Compact Bubble)"
            setTextColor(Color.parseColor("#E0E0E0"))
            isChecked = compactMode
            setOnCheckedChangeListener { _, checked -> compactMode = checked }
        }

        customCard.addView(customHeader)
        customCard.addView(previewRow)
        customCard.addView(presetRow)
        customCard.addView(inputRow)
        customCard.addView(colorRow)
        customCard.addView(sizeLabel)
        customCard.addView(sizeSeek)
        customCard.addView(alphaLabel)
        customCard.addView(alphaSeek)
        customCard.addView(compactCheck)

        // --- भाषा और वॉइस सेटिंग्स ---
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 4, 0, 14)
        }
        val rbAuto = RadioButton(this).apply { text = "Auto (English + Hindi दोनों)"; setTextColor(Color.WHITE); id = 1 }
        val rbEn = RadioButton(this).apply { text = "Only English (GTA / PC गेम्स)"; setTextColor(Color.WHITE); id = 2 }
        val rbHi = RadioButton(this).apply { text = "Only Hindi (हिंदी सबटाइटल्स)"; setTextColor(Color.WHITE); id = 3 }
        radioGroup.addView(rbAuto); radioGroup.addView(rbEn); radioGroup.addView(rbHi)
        radioGroup.check(when (selectedLang) { "EN" -> 2; "HI" -> 3; else -> 1 })
        radioGroup.setOnCheckedChangeListener { _, id ->
            selectedLang = when (id) { 2 -> "EN"; 3 -> "HI"; else -> "AUTO" }
        }

        val actingCheck = CheckBox(this).apply {
            text = "🎭 Expressive Acting (हर किरदार की अलग आवाज़)"
            setTextColor(Color.parseColor("#80CBC4")); isChecked = expressiveActing
            setOnCheckedChangeListener { _, c -> expressiveActing = c }
        }
        val nameCheck = CheckBox(this).apply {
            text = "🗣️ नाम बोलकर पॉज़ लें ('Carl ... Let's go!')"
            setTextColor(Color.parseColor("#E0E0E0")); isChecked = speakSpeakerName
            setOnCheckedChangeListener { _, c -> speakSpeakerName = c }
        }
        val contrastCheck = CheckBox(this).apply {
            text = "✨ PC Port Boost (हल्के/रंगीन सबटाइटल साफ़ करें)"
            setTextColor(Color.parseColor("#E0E0E0")); isChecked = highContrastMode
            setOnCheckedChangeListener { _, c -> highContrastMode = c }
        }

        val speedText = TextView(this).apply {
            text = String.format("वॉइस स्पीड: %.1fx", speechRate)
            setTextColor(Color.WHITE); textSize = 14f; setPadding(0, 12, 0, 4)
        }
        val speedSeekBar = SeekBar(this).apply {
            max = 12
            progress = ((speechRate - 0.8f) * 10f).toInt().coerceIn(0, 12)
            setPadding(0, 6, 0, 26)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    speechRate = 0.8f + (p * 0.1f)
                    speedText.text = String.format("वॉइस स्पीड: %.1fx", speechRate)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val btnStart = Button(this).apply {
            text = "▶ Start / Apply Settings"
            setBackgroundColor(Color.parseColor("#00C853"))
            setTextColor(Color.BLACK); textSize = 16f
            setPadding(36, 22, 36, 22)
            setOnClickListener { checkOverlayAndStart() }
        }

        val btnStop = Button(this).apply {
            text = "■ Stop Service"
            setBackgroundColor(Color.parseColor("#D50000"))
            setTextColor(Color.WHITE); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = 16 }
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleVoiceService::class.java))
                Toast.makeText(this@MainActivity, "सर्विस बंद कर दी गई", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title); root.addView(desc); root.addView(customCard)
        root.addView(radioGroup); root.addView(actingCheck); root.addView(nameCheck)
        root.addView(contrastCheck); root.addView(speedText); root.addView(speedSeekBar)
        root.addView(btnStart); root.addView(btnStop)

        refreshPreview()
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun refreshPreview() {
        val c = try { Color.parseColor(iconColorHex) } catch (_: Exception) { Color.parseColor("#00E676") }
        previewBtn.text = "$pauseIconText  /  $startIconText"
        previewBtn.textSize = iconSizeSp
        previewBtn.setTextColor(c)
        previewBox.background = GradientDrawable().apply {
            setColor(Color.argb(barAlpha, 24, 24, 24))
            cornerRadius = 40f
            setStroke(2, c)
        }
    }

    private fun loadPrefs() {
        selectedLang = prefs.getString("lang_code", "AUTO") ?: "AUTO"
        speechRate = prefs.getFloat("speech_rate", 1.20f)
        highContrastMode = prefs.getBoolean("high_contrast", true)
        expressiveActing = prefs.getBoolean("expressive_acting", true)
        speakSpeakerName = prefs.getBoolean("speak_name", true)
        startIconText = prefs.getString("start_icon", "▶") ?: "▶"
        pauseIconText = prefs.getString("pause_icon", "⏸") ?: "⏸"
        iconColorHex = prefs.getString("icon_color", "#00E676") ?: "#00E676"
        iconSizeSp = prefs.getFloat("icon_size", 16f)
        barAlpha = prefs.getInt("bar_alpha", 215)
        compactMode = prefs.getBoolean("compact_mode", false)
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("lang_code", selectedLang)
            .putFloat("speech_rate", speechRate)
            .putBoolean("high_contrast", highContrastMode)
            .putBoolean("expressive_acting", expressiveActing)
            .putBoolean("speak_name", speakSpeakerName)
            .putString("start_icon", startIconText)
            .putString("pause_icon", pauseIconText)
            .putString("icon_color", iconColorHex)
            .putFloat("icon_size", iconSizeSp)
            .putInt("bar_alpha", barAlpha)
            .putBoolean("compact_mode", compactMode)
            .apply()
    }

    private fun checkOverlayAndStart() {
        savePrefs()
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
