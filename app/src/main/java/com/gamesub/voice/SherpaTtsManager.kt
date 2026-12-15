package com.gamesub.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class SherpaTtsManager(private val context: Context) {

    enum class VoiceSlot(val onnxFile: String, val tokensFile: String, val label: String) {
        EN_MALE("en_male.onnx", "en_male_tokens.txt", "Ryan HD"),
        EN_FEMALE("en_female.onnx", "en_female_tokens.txt", "Lessac HD"),
        HI_MALE("hi_male.onnx", "hi_male_tokens.txt", "Pratham HD"),
        HI_FEMALE("hi_female.onnx", "hi_female_tokens.txt", "Priyamvada HD")
    }

    private val engines = ConcurrentHashMap<VoiceSlot, OfflineTts>()
    private val initLock = Any()

    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var stopRequested = false
    @Volatile var isAssetsReady = false
        private set
    @Volatile var lastError = "OK"
        private set

    fun hasBundledModels(): Boolean {
        return try {
            val list = context.assets.list("sherpa") ?: emptyArray()
            list.any { it.endsWith(".onnx") }
        } catch (_: Exception) {
            false
        }
    }

    fun prepareAssetsIfNeeded(): Boolean {
        if (isAssetsReady) return true
        synchronized(initLock) {
            if (isAssetsReady) return true
            return try {
                val baseDir = File(context.filesDir, "sherpa_v8_hd")
                val marker = File(baseDir, ".extracted_v81_ok")
                if (!marker.exists()) {
                    baseDir.mkdirs()
                    copyAssetFolder("sherpa", baseDir)
                    marker.createNewFile()
                }
                isAssetsReady = true
                true
            } catch (e: Exception) {
                lastError = "AssetErr: ${e.message}"
                false
            }
        }
    }

    private fun copyAssetFolder(assetPath: String, destDir: File) {
        val entries = context.assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output -> input.copyTo(output, 32768) }
            }
        } else {
            destDir.mkdirs()
            for (entry in entries) {
                copyAssetFolder("$assetPath/$entry", File(destDir, entry))
            }
        }
    }

    private fun getOrCreateEngine(slot: VoiceSlot): OfflineTts? {
        engines[slot]?.let { return it }
        if (!prepareAssetsIfNeeded()) return null

        synchronized(initLock) {
            engines[slot]?.let { return it }
            return try {
                val baseDir = File(context.filesDir, "sherpa_v8_hd")
                val modelFile = File(baseDir, slot.onnxFile)
                val tokensFile = File(baseDir, slot.tokensFile)
                val espeakDir = File(baseDir, "espeak-ng-data")

                if (!modelFile.exists() || !tokensFile.exists()) {
                    lastError = "Missing ${slot.onnxFile}"
                    return null
                }

                val vitsConfig = OfflineTtsVitsModelConfig(
                    model = modelFile.absolutePath,
                    tokens = tokensFile.absolutePath,
                    dataDir = if (espeakDir.exists()) espeakDir.absolutePath else ""
                )
                val modelConfig = OfflineTtsModelConfig(
                    vits = vitsConfig,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
                val tts = OfflineTts(config = OfflineTtsConfig(model = modelConfig))
                engines[slot] = tts
                lastError = "OK"
                tts
            } catch (e: Throwable) {
                lastError = "InitErr(${slot.name}): ${e.message}"
                null
            }
        }
    }

    fun speakBlocking(
        text: String,
        isHindi: Boolean,
        isFemale: Boolean,
        speed: Float = 1.15f,
        pitchFactor: Float = 1.0f
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true

        val slot = when {
            isHindi && isFemale -> VoiceSlot.HI_FEMALE
            isHindi && !isFemale -> VoiceSlot.HI_MALE
            !isHindi && isFemale -> VoiceSlot.EN_FEMALE
            else -> VoiceSlot.EN_MALE
        }

        val engine = getOrCreateEngine(slot) ?: return false
        stopRequested = false

        return try {
            val audio = engine.generate(text = clean, sid = 0, speed = speed.coerceIn(0.6f, 2.0f))
            if (stopRequested || audio.samples.isEmpty()) {
                lastError = "EmptyAudio"
                return false
            }
            playPcm16Blocking(audio.samples, audio.sampleRate, pitchFactor)
            true
        } catch (e: Throwable) {
            lastError = "GenErr: ${e.message}"
            false
        }
    }

    // 16-Bit PCM और USAGE_MEDIA पर पूरा वाक्य खत्म होने तक ऑडियो चलाना
    private fun playPcm16Blocking(samples: FloatArray, sampleRate: Int, pitchFactor: Float) {
        stopCurrentTrack()

        var maxAmp = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > maxAmp) maxAmp = a
        }
        val gain = if (maxAmp > 0.01f) (0.94f / maxAmp).coerceIn(1.0f, 1.40f) else 1.0f

        val pcm16 = ShortArray(samples.size) { i ->
            val v = (samples[i] * gain).coerceIn(-1.0f, 1.0f)
            (v * 32767f).toInt().toShort()
        }

        val adjustedRate = (sampleRate * pitchFactor.coerceIn(0.93f, 1.07f)).toInt()
        val minBuf = AudioTrack.getMinBufferSize(
            adjustedRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(adjustedRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            val startMs = SystemClock.elapsedRealtime()
            val totalDurationMs = (pcm16.size * 1000L) / adjustedRate
            track.play()

            var offset = 0
            val chunkSize = 2048
            while (offset < pcm16.size && !stopRequested) {
                val count = minOf(chunkSize, pcm16.size - offset)
                val written = track.write(pcm16, offset, count, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }

            // ऑडियो बफ़र के पूरी तरह बजने तक प्रतीक्षा करें ताकि अंत के शब्द न कटें
            while (!stopRequested) {
                val elapsed = SystemClock.elapsedRealtime() - startMs
                if (elapsed >= totalDurationMs + 160L) break
                Thread.sleep(40L)
            }
        } catch (e: Throwable) {
            lastError = "TrackErr: ${e.message}"
        } finally {
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {}
            if (activeTrack === track) activeTrack = null
        }
    }

    fun stop() {
        stopRequested = true
        stopCurrentTrack()
    }

    private fun stopCurrentTrack() {
        val t = activeTrack ?: return
        try {
            t.pause()
            t.flush()
            t.stop()
            t.release()
        } catch (_: Exception) {}
        activeTrack = null
    }

    fun releaseAll() {
        stop()
        for ((_, engine) in engines) {
            try { engine.release() } catch (_: Exception) {}
        }
        engines.clear()
    }
}
// === END OF FILE ===
