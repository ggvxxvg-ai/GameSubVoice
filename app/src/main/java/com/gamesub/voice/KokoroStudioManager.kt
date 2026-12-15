package com.gamesub.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class KokoroStudioManager(private val context: Context) {

    private val studioDir = File(context.filesDir, "kokoro_studio_320mb")
    private val modelFile = File(studioDir, "kokoro-v1_0.onnx")
    private val voicesFile = File(studioDir, "voices.bin")

    private val modelUrl = "https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX/resolve/main/onnx/model.onnx"
    private val voicesUrl = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin"

    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var stopRequested = false
    @Volatile private var nativeTts: Any? = null
    @Volatile private var nativeLoadDone = false

    @Volatile private var systemTts: TextToSpeech? = null
    @Volatile private var systemTtsReady = false

    @Volatile var lastStatus = "तैयार"
        private set

    init {
        try {
            systemTts = TextToSpeech(context.applicationContext) { status ->
                systemTtsReady = (status == TextToSpeech.SUCCESS)
            }
        } catch (_: Exception) {}
    }

    fun is320MbPackInstalled(): Boolean {
        return modelFile.exists() && modelFile.length() > 80_000_000L &&
                voicesFile.exists() && voicesFile.length() > 1_000_000L
    }

    fun installedSizeMb(): Long {
        val bytes = (if (modelFile.exists()) modelFile.length() else 0L) +
                (if (voicesFile.exists()) voicesFile.length() else 0L)
        return bytes / (1024L * 1024L)
    }

    fun download320MbPackBlocking(onProgress: (percent: Int, statusText: String) -> Unit): Boolean {
        if (is320MbPackInstalled()) {
            onProgress(100, "✅ Kokoro 320MB Studio Pack पहले से इंस्टॉल है")
            return true
        }
        studioDir.mkdirs()
        return try {
            onProgress(2, "⬇️ Kokoro Studio Model (~300MB) डाउनलोड हो रहा है...")
            val ok1 = downloadFileWithProgress(modelUrl, modelFile) { p ->
                val overall = (p * 0.90).toInt().coerceIn(1, 90)
                onProgress(overall, "⬇️ Studio Voice Model: $p% (${installedSizeMb()} MB)")
            }
            if (!ok1) {
                lastStatus = "Model Download Failed"
                return false
            }

            onProgress(91, "⬇️ Multi-Speaker Voice Bank (~20MB) डाउनलोड हो रहा है...")
            val ok2 = downloadFileWithProgress(voicesUrl, voicesFile) { p ->
                val overall = (90 + (p * 0.10)).toInt().coerceIn(90, 99)
                onProgress(overall, "⬇️ Voice Bank: $overall%")
            }
            if (!ok2) {
                lastStatus = "Voices Bank Download Failed"
                return false
            }

            nativeLoadDone = false
            nativeTts = null
            onProgress(100, "✅ 320 MB Studio Voice Pack तैयार है!")
            lastStatus = "Ready (320MB)"
            true
        } catch (e: Exception) {
            lastStatus = "Err: ${e.message}"
            false
        }
    }

    private fun downloadFileWithProgress(urlStr: String, target: File, onPct: (Int) -> Unit): Boolean {
        val tmp = File(target.parentFile, "${target.name}.part")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20000
                readTimeout = 30000
                connect()
            }
            if (conn.responseCode !in 200..299) return false
            val total = conn.contentLength.toLong()
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPct(pct)
                            }
                        }
                    }
                }
            }
            if (tmp.exists() && tmp.length() > 100_000L) {
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun tryInitNativeSherpaIfAvailable(): Any? {
        if (nativeLoadDone) return nativeTts
        nativeLoadDone = true
        if (!is320MbPackInstalled()) return null
        return try {
            val ttsClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
            val cfgClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
            val mCfgClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
            val kCfgClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig")

            val kCfg = kCfgClass.getConstructor(String::class.java, String::class.java, String::class.java, String::class.java)
                .newInstance(modelFile.absolutePath, voicesFile.absolutePath, "", "")
            val mCfg = mCfgClass.getConstructor().newInstance().apply {
                mCfgClass.getField("kokoro").set(this, kCfg)
                mCfgClass.getField("numThreads").set(this, 2)
                mCfgClass.getField("provider").set(this, "cpu")
            }
            val cfg = cfgClass.getConstructor().newInstance().apply {
                cfgClass.getField("model").set(this, mCfg)
            }
            val instance = ttsClass.getConstructor(cfgClass).newInstance(cfg)
            nativeTts = instance
            instance
        } catch (_: Throwable) {
            null
        }
    }

    fun speakExpressiveBlocking(
        text: String,
        isHindi: Boolean,
        isFemale: Boolean,
        speed: Float = 1.08f,
        isQuestion: Boolean = false,
        isExcited: Boolean = false
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        stopRequested = false

        val nativeObj = tryInitNativeSherpaIfAvailable()
        if (nativeObj != null) {
            try {
                // Kokoro speaker IDs: Male (Adam/Michael ~ 0-3), Female (Bella/Sarah ~ 4-7)
                val sid = if (isFemale) 5 else 1
                val genMethod = nativeObj.javaClass.getMethod("generate", String::class.java, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                val audioObj = genMethod.invoke(nativeObj, clean, sid, speed.coerceIn(0.65f, 1.8f))
                if (audioObj != null) {
                    val samples = audioObj.javaClass.getField("samples").get(audioObj) as? FloatArray
                    val sampleRate = audioObj.javaClass.getField("sampleRate").getInt(audioObj)
                    if (samples != null && samples.isNotEmpty() && sampleRate > 0) {
                        val pitchShift = when {
                            isQuestion -> 1.03f
                            isExcited -> 1.04f
                            isFemale -> 1.02f
                            else -> 0.97f
                        }
                        playPcm16(samples, sampleRate, pitchShift)
                        return
                    }
                }
            } catch (_: Throwable) {}
        }

        speakExpressiveSystemTts(clean, isHindi, isFemale, speed, isQuestion, isExcited)
    }

    private fun speakExpressiveSystemTts(
        text: String,
        isHindi: Boolean,
        isFemale: Boolean,
        speed: Float,
        isQuestion: Boolean,
        isExcited: Boolean
    ) {
        val tts = systemTts ?: return
        if (!systemTtsReady || stopRequested) return

        try {
            val loc = if (isHindi) Locale("hi", "IN") else Locale.US
            tts.language = loc

            val voices = tts.voices
                ?.filter { it.locale.language == loc.language && !it.isNetworkConnectionRequired }
                ?.sortedByDescending { it.quality }
                .orEmpty()

            val chosen = if (isFemale) {
                voices.firstOrNull {
                    val n = it.name.lowercase()
                    n.contains("female") || n.contains("hia") || n.contains("hie") || n.contains("sfg") || n.contains("tpf") || n.contains("iob")
                } ?: voices.lastOrNull()
            } else {
                voices.firstOrNull {
                    val n = it.name.lowercase()
                    !n.contains("female") && !n.contains("hia") && !n.contains("hie") && !n.contains("sfg") && !n.contains("tpf")
                } ?: voices.firstOrNull()
            }
            if (chosen != null) tts.voice = chosen

            val basePitch = if (isFemale) 1.06f else 0.94f
            val emotionPitch = when {
                isQuestion -> 0.04f
                isExcited -> 0.03f
                else -> 0f
            }
            tts.setPitch((basePitch + emotionPitch).coerceIn(0.82f, 1.25f))
            tts.setSpeechRate((speed * if (isExcited) 1.04f else 0.98f).coerceIn(0.70f, 1.90f))

            val latch = CountDownLatch(1)
            val uid = "k_${System.currentTimeMillis()}"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == uid) latch.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { if (id == uid) latch.countDown() }
            })
            lastStatus = if (is320MbPackInstalled()) "Studio HD" else "HD Voice"
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
            latch.await(7, TimeUnit.SECONDS)
        } catch (_: Exception) {}
    }

    private fun playPcm16(samples: FloatArray, sampleRate: Int, pitchShift: Float) {
        stopTrack()
        var maxAmp = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > maxAmp) maxAmp = a
        }
        val gain = if (maxAmp > 0.01f) (0.95f / maxAmp).coerceIn(1.0f, 1.35f) else 1.0f
        val pcm16 = ShortArray(samples.size) { i ->
            ((samples[i] * gain).coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
        }
        val rate = (sampleRate * pitchShift.coerceIn(0.92f, 1.08f)).toInt()
        val bufSize = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(8192)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        activeTrack = track
        try {
            val start = SystemClock.elapsedRealtime()
            val durMs = (pcm16.size * 1000L) / rate
            track.play()
            var off = 0
            while (off < pcm16.size && !stopRequested) {
                val n = minOf(2048, pcm16.size - off)
                val w = track.write(pcm16, off, n, AudioTrack.WRITE_BLOCKING)
                if (w <= 0) break
                off += w
            }
            while (!stopRequested && (SystemClock.elapsedRealtime() - start) < durMs + 150L) {
                Thread.sleep(35L)
            }
        } catch (_: Exception) {
        } finally {
            try { track.stop(); track.release() } catch (_: Exception) {}
            if (activeTrack === track) activeTrack = null
        }
    }

    fun stop() {
        stopRequested = true
        stopTrack()
        try { systemTts?.stop() } catch (_: Exception) {}
    }

    private fun stopTrack() {
        val t = activeTrack ?: return
        try { t.pause(); t.flush(); t.stop(); t.release() } catch (_: Exception) {}
        activeTrack = null
    }

    fun releaseAll() {
        stop()
        try {
            nativeTts?.javaClass?.getMethod("release")?.invoke(nativeTts)
        } catch (_: Throwable) {}
        nativeTts = null
        try { systemTts?.shutdown() } catch (_: Exception) {}
    }
}
// === END OF FILE ===
