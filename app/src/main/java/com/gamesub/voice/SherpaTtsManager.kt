package com.gamesub.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class SherpaTtsManager(private val context: Context) {

    enum class VoiceSlot(val onnxFile: String, val tokensFile: String, val label: String) {
        EN_MALE("en_male.onnx", "en_male_tokens.txt", "Ryan HD (EN Male)"),
        EN_FEMALE("en_female.onnx", "en_female_tokens.txt", "Lessac HD (EN Female)"),
        HI_MALE("hi_male.onnx", "hi_male_tokens.txt", "Pratham HD (HI Male)"),
        HI_FEMALE("hi_female.onnx", "hi_female_tokens.txt", "Priyamvada HD (HI Female)")
    }

    private val engines = ConcurrentHashMap<VoiceSlot, OfflineTts>()
    private val initLock = Any()

    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var stopRequested = false
    @Volatile var isAssetsReady = false
        private set
    @Volatile var lastError = "None"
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
                val marker = File(baseDir, ".extracted_v8_ok")
                if (!marker.exists()) {
                    baseDir.mkdirs()
                    copyAssetFolder("sherpa", baseDir)
                    marker.createNewFile()
                }
                isAssetsReady = true
                true
            } catch (e: Exception) {
                lastError = "AssetExtract: ${e.message}"
                false
            }
        }
    }

    private fun copyAssetFolder(assetPath: String, destDir: File) {
        val entries = context.assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output ->
                    input.copyTo(output, bufferSize = 32768)
                }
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
                    lastError = "Missing model: ${slot.onnxFile}"
                    return null
                }

                // HD वॉइस क्लैरिटी के लिए संतुलित VITS ट्यूनिंग
                val vitsConfig = OfflineTtsVitsModelConfig(
                    model = modelFile.absolutePath,
                    tokens = tokensFile.absolutePath,
                    dataDir = if (espeakDir.exists()) espeakDir.absolutePath else ""
                ).apply {
                    noiseScale = 0.55f
                    noiseScaleW = 0.72f
                }

                val modelConfig = OfflineTtsModelConfig(
                    vits = vitsConfig,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
                val config = OfflineTtsConfig(model = modelConfig)
                val tts = OfflineTts(config = config)
                engines[slot] = tts
                tts
            } catch (e: Throwable) {
                lastError = "EngineInit(${slot.name}): ${e.message}"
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
            if (stopRequested || audio.samples.isEmpty()) return true
            val enhancedSamples = enhanceStudioClarity(audio.samples)
            playFloatSamplesBlocking(enhancedSamples, audio.sampleRate, pitchFactor)
            true
        } catch (e: Throwable) {
            lastError = "SpeakErr: ${e.message}"
            false
        }
    }

    // गेम के बैकग्राउंड शोर के ऊपर आवाज़ को साफ़ और दमदार बनाने के लिए सॉफ्ट गेन बूस्ट
    private fun enhanceStudioClarity(samples: FloatArray): FloatArray {
        var maxAmp = 0f
        for (s in samples) {
            val a = kotlin.math.abs(s)
            if (a > maxAmp) maxAmp = a
        }
        if (maxAmp <= 0.01f) return samples
        val gain = (0.92f / maxAmp).coerceIn(1.0f, 1.35f)
        if (gain <= 1.02f) return samples

        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            out[i] = (samples[i] * gain).coerceIn(-0.98f, 0.98f)
        }
        return out
    }

    private fun playFloatSamplesBlocking(samples: FloatArray, sampleRate: Int, pitchFactor: Float) {
        stopCurrentTrack()
        val adjustedRate = (sampleRate * pitchFactor.coerceIn(0.93f, 1.07f)).toInt()
        val minBuf = AudioTrack.getMinBufferSize(
            adjustedRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(16384)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(adjustedRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            track.play()
            var offset = 0
            val chunkSize = 4096
            while (offset < samples.size && !stopRequested) {
                val count = minOf(chunkSize, samples.size - offset)
                val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            if (!stopRequested) {
                Thread.sleep(100L)
            }
        } catch (_: Exception) {
        } finally {
            try {
                track.pause()
                track.flush()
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
