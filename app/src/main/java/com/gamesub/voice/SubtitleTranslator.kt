package com.gamesub.voice

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class SubtitleTranslator {

    private val translator: Translator
    private val cache = LruCache<String, String>(250)

    @Volatile var isModelReady = false
        private set

    @Volatile var statusMessage = "ऑफलाइन EN→HI डिक्शनरी जाँची जा रही है..."
        private set

    init {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.HINDI)
            .build()
        translator = Translation.getClient(options)
        checkAndDownloadModel()
    }

    fun checkAndDownloadModel(onUpdate: ((Boolean, String) -> Unit)? = null) {
        val hindiModel = TranslateRemoteModel.Builder(TranslateLanguage.HINDI).build()
        RemoteModelManager.getInstance().isModelDownloaded(hindiModel)
            .addOnSuccessListener { downloaded ->
                if (downloaded) {
                    isModelReady = true
                    statusMessage = "✅ Offline English → Hindi Translator तैयार है"
                    onUpdate?.invoke(true, statusMessage)
                } else {
                    statusMessage = "⬇️ Offline EN→HI डिक्शनरी (~30 MB) डाउनलोड हो रही है..."
                    onUpdate?.invoke(false, statusMessage)
                    val conditions = DownloadConditions.Builder().build()
                    translator.downloadModelIfNeeded(conditions)
                        .addOnSuccessListener {
                            isModelReady = true
                            statusMessage = "✅ Offline English → Hindi Translator तैयार है"
                            onUpdate?.invoke(true, statusMessage)
                        }
                        .addOnFailureListener { e ->
                            isModelReady = false
                            statusMessage = "⚠️ डिक्शनरी डाउनलोड के लिए एक बार इंटरनेट चालू करें (${e.localizedMessage ?: "Offline"})"
                            onUpdate?.invoke(false, statusMessage)
                        }
                }
            }
            .addOnFailureListener {
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener {
                        isModelReady = true
                        statusMessage = "✅ Offline English → Hindi Translator तैयार है"
                        onUpdate?.invoke(true, statusMessage)
                    }
            }
    }

    suspend fun translateEnToHi(englishText: String): String {
        val clean = englishText.trim()
        if (clean.isEmpty()) return ""

        // यदि पहले से हिंदी (देवनागरी) में है तो अनुवाद की ज़रूरत नहीं
        val devanagariChars = clean.count { it in '\u0900'..'\u097F' }
        val latinChars = clean.count { it in 'A'..'Z' || it in 'a'..'z' }
        if (devanagariChars > latinChars) return clean

        cache.get(clean)?.let { return it }

        if (!isModelReady) {
            return quickFallbackHindi(clean)
        }

        val normalized = normalizeGameEnglish(clean)
        val translated = withTimeoutOrNull(1600L) {
            suspendCancellableCoroutine { cont ->
                translator.translate(normalized)
                    .addOnSuccessListener { res ->
                        if (cont.isActive) cont.resume(res)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume("")
                    }
            }
        }.orEmpty().trim()

        return if (translated.isNotEmpty()) {
            cache.put(clean, translated)
            translated
        } else {
            quickFallbackHindi(clean)
        }
    }

    // गेम के स्लैंग/शॉर्ट-फ़ॉर्म सुधारना ताकि ML Kit सटीक हिंदी अनुवाद करे
    private fun normalizeGameEnglish(s: String): String {
        return s.replace(Regex("\\bI'm\\b", RegexOption.IGNORE_CASE), "I am")
            .replace(Regex("\\bdon't\\b", RegexOption.IGNORE_CASE), "do not")
            .replace(Regex("\\bdidn't\\b", RegexOption.IGNORE_CASE), "did not")
            .replace(Regex("\\bcan't\\b", RegexOption.IGNORE_CASE), "cannot")
            .replace(Regex("\\bwon't\\b", RegexOption.IGNORE_CASE), "will not")
            .replace(Regex("\\bgonna\\b", RegexOption.IGNORE_CASE), "going to")
            .replace(Regex("\\bwanna\\b", RegexOption.IGNORE_CASE), "want to")
            .replace(Regex("\\bgotta\\b", RegexOption.IGNORE_CASE), "got to")
            .replace(Regex("\\bain't\\b", RegexOption.IGNORE_CASE), "am not")
            .replace(Regex("\\by'all\\b", RegexOption.IGNORE_CASE), "you all")
            .replace(Regex("\\bc'mon\\b", RegexOption.IGNORE_CASE), "come on")
    }

    // यदि 30MB मॉडल अभी डाउनलोड नहीं हुआ है, तो आम गेम डायलॉग का तुरंत हिंदी बैकअप
    private fun quickFallbackHindi(text: String): String {
        return when (text.lowercase().trim().trimEnd('!', '.', '?')) {
            "get in", "get in the car" -> "गाड़ी में बैठो!"
            "get out" -> "बाहर निकलो!"
            "get down" -> "नीचे झुको!"
            "follow me" -> "मेरे पीछे आओ!"
            "follow that train" -> "उस ट्रेन का पीछा करो!"
            "watch out", "look out" -> "सावधान!"
            "stop", "stop right there" -> "वहीं रुक जाओ!"
            "let's go", "come on" -> "चलो चलते हैं!"
            "shoot", "shoot him" -> "गोली चलाओ!"
            "kill him" -> "उसे खत्म करो!"
            "help", "help me" -> "मेरी मदद करो!"
            "run" -> "भागो!"
            "wait" -> "रुको!"
            "yes", "yeah" -> "हाँ"
            "no", "nah" -> "नहीं"
            else -> text
        }
    }

    fun close() {
        try { translator.close() } catch (_: Exception) {}
    }
}
// === END OF FILE ===
