package com.gamesub.voice

import android.graphics.*

object SubtitleDialogueProcessor {

    enum class Gender { MALE, FEMALE }

    data class DialogueTurn(
        val speaker: String,
        val line: String,
        val gender: Gender,
        val narration: String = "",
        val isQuestion: Boolean = false,
        val isExcited: Boolean = false
    )

    private var lastTurnGender = Gender.FEMALE
    private var lastTurnTimestampMs = 0L
    private var lastTurnWasQuestion = false

    private val femaleNames = setOf(
        "KENDL", "CATALINA", "MARIA", "DENISE", "MILLIE", "BARBARA", "HELGA", "KATIE",
        "MICHELLE", "LISA", "SARAH", "ANNA", "EMMA", "SOPHIA", "MAYA", "PRIYA", "ANJALI",
        "NEHA", "POOJA", "RANI", "SITA", "RADHA", "WOMAN", "GIRL", "LADY", "MOM", "MOTHER",
        "SISTER", "QUEEN", "PRINCESS", "FEMALE", "SHE", "MA'AM", "MADAM", "DIDI", "MAA"
    )

    private val maleNames = setOf(
        "CARL", "CJ", "SWEET", "RYDER", "SMOKE", "CESAR", "WOOZIE", "TENPENNY", "PULASKI",
        "TRUTH", "ZERO", "TORENO", "TOMMY", "LANCE", "SONNY", "MICHAEL", "FRANKLIN", "TREVOR",
        "ARTHUR", "JOHN", "DUTCH", "RAHUL", "AMIT", "RAJ", "VIJAY", "ARJUN", "VIKRAM",
        "MAN", "BOY", "GUY", "DAD", "FATHER", "BROTHER", "KING", "MALE", "HE", "SIR", "BOSS", "BHAI"
    )

    fun parseConversationTurns(
        raw: String,
        uncensoredActionMode: Boolean,
        narratorMode: Boolean = false,
        preferHindiNarration: Boolean = true
    ): List<DialogueTurn> {
        val validLines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !isIgnoredLine(it) }
        if (validLines.isEmpty()) return emptyList()

        val segments = mutableListOf<String>()
        val hasDialogueDash = validLines.any { it.startsWith("-") || it.startsWith("—") || it.startsWith("–") }

        if (hasDialogueDash) {
            for (l in validLines) {
                for (p in l.split(Regex("\\s+[-—–]\\s+"))) {
                    val cp = p.removePrefix("-").removePrefix("—").removePrefix("–").trim()
                    if (cp.isNotEmpty()) segments.add(cp)
                }
            }
        } else if (validLines.size >= 2 && validLines[0].contains(":") && validLines[1].contains(":")) {
            segments.addAll(validLines)
        } else {
            val joined = validLines.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            segments.add(joined)
        }

        val now = System.currentTimeMillis()
        val out = mutableListOf<DialogueTurn>()
        segments.forEachIndexed { idx, seg ->
            val t = analyzeSingleTurn(seg, idx, segments.size, now, uncensoredActionMode, narratorMode, preferHindiNarration)
            if (t.line.isNotEmpty()) {
                out.add(t)
                lastTurnGender = t.gender
                lastTurnTimestampMs = now
                lastTurnWasQuestion = t.isQuestion
            }
        }
        return out
    }

    private fun analyzeSingleTurn(
        rawSeg: String,
        turnIndex: Int,
        totalInBox: Int,
        nowMs: Long,
        uncensored: Boolean,
        narratorMode: Boolean,
        preferHindiNarration: Boolean
    ): DialogueTurn {
        var text = rawSeg
        var speaker = ""
        var explicitGender: Gender? = null

        val cueRegex = Regex("\\(([^)]{2,25})\\)|\\[([^\\]]{2,25})\\]")
        for (m in cueRegex.findAll(text)) {
            val inner = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
            val g = detectGenderFromName(inner)
            if (g != null) {
                explicitGender = g
                speaker = inner
            } else if (speaker.isEmpty() && isLikelySpeakerTag(inner)) {
                speaker = inner
            }
        }

        text = text.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")
        if (uncensored) text = expandCensoredSlang(text)
        text = text.replace(Regex("[|_~`^*<>]+"), " ").replace(Regex("\\s+"), " ").trim()

        val colonMatch = Regex("^([A-Za-z\u0900-\u097F][A-Za-z0-9\u0900-\u097F .'-]{1,20})\\s*[:\\-]\\s+(.{2,})$").find(text)
        if (colonMatch != null && isLikelySpeakerTag(colonMatch.groupValues[1])) {
            speaker = colonMatch.groupValues[1].trim()
            text = colonMatch.groupValues[2].trim()
            explicitGender = detectGenderFromName(speaker) ?: explicitGender
        }

        val isQuestion = text.endsWith("?")
        val isExcited = text.endsWith("!") || (text.uppercase() == text && text.length >= 6)

        val grammarGender = detectGenderFromDialogueGrammar(text)
        val finalGender = when {
            explicitGender != null -> explicitGender!!
            grammarGender != null -> grammarGender
            totalInBox >= 2 && turnIndex > 0 -> if (lastTurnGender == Gender.MALE) Gender.FEMALE else Gender.MALE
            (nowMs - lastTurnTimestampMs) < 5500L && lastTurnWasQuestion -> if (lastTurnGender == Gender.MALE) Gender.FEMALE else Gender.MALE
            else -> Gender.MALE
        }
        if (speaker.isEmpty() && totalInBox >= 2) speaker = "TURN_$turnIndex"

        val narration = if (narratorMode) {
            buildNarratorLead(speaker, text, finalGender, isQuestion, isExcited, preferHindiNarration)
        } else {
            ""
        }

        return DialogueTurn(speaker, text, finalGender, narration, isQuestion, isExcited)
    }

    private fun buildNarratorLead(
        speaker: String,
        line: String,
        gender: Gender,
        isQuestion: Boolean,
        isExcited: Boolean,
        preferHindi: Boolean
    ): String {
        val low = line.lowercase()
        val hasActorName = speaker.isNotEmpty() && !speaker.startsWith("TURN_")
        val actorLabel = if (hasActorName) speaker else if (preferHindi) {
            if (gender == Gender.FEMALE) "महिला किरदार" else "पुरुष किरदार"
        } else {
            if (gender == Gender.FEMALE) "Female character" else "Male character"
        }

        val hasLaughter = low.contains("haha") || low.contains("lol") || low.contains("ha ha") || line.contains("हँस")
        val hasThreatOrAction = low.contains("kill") || low.contains("shoot") || low.contains("run") ||
                low.contains("watch out") || low.contains("follow") || low.contains("stop") ||
                low.contains("gun") || low.contains("car") || low.contains("पुलिस") || low.contains("भाग")

        return if (preferHindi) {
            when {
                hasLaughter -> "$actorLabel मज़ाकिया अंदाज़ में कह रहा है कि शायद आगे कोई मज़ेदार मोड़ आ सकता है:"
                hasThreatOrAction || isExcited -> "$actorLabel तनाव या तेज़ कदम उठाने के संकेत के साथ कह रहा है, जिससे आगे टकराव या पीछा शुरू हो सकता है:"
                isQuestion -> "$actorLabel स्थिति साफ़ करने के लिए सवाल पूछ रहा है:"
                else -> "$actorLabel अपनी बात आगे बढ़ाते हुए कह रहा है:"
            }
        } else {
            when {
                hasLaughter -> "$actorLabel speaks with a laugh, hinting at a lighter or teasing turn ahead:"
                hasThreatOrAction || isExcited -> "$actorLabel signals urgency or action, pointing toward rising tension or movement:"
                isQuestion -> "$actorLabel asks a key question to probe what happens next:"
                else -> "$actorLabel sets up the next beat of the scene:"
            }
        }
    }

    fun naturalizeHindiDialogue(hindiText: String): String {
        return hindiText.trim()
            .replace("क्या ऊपर है", "क्या हाल है")
            .replace("मैं जा रहा हूँ", "मैं चल रहा हूँ")
            .replace("मुझे जाने दो", "मुझे जाने दे")
            .replace("तुम क्या कर रहे हो", "क्या कर रहा है तू")
            .replace("बकवास मत करो", "फालतू बात मत कर")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun expandCensoredSlang(input: String): String {
        return input
            .replace(Regex("\\bm[\\*@#\\$]{3,7}f[\\*@#\\$]{2,6}(er|a)?\\b", RegexOption.IGNORE_CASE), "motherfucker")
            .replace(Regex("\\bf[\\*@#\\$]{2,4}(ing|in|ed|er|s)?\\b", RegexOption.IGNORE_CASE)) { "fuck" + it.groupValues[1] }
            .replace(Regex("\\bs[\\*@#\\$]{2,4}(ty|ting|s)?\\b", RegexOption.IGNORE_CASE)) { "shit" + it.groupValues[1] }
            .replace(Regex("\\bb[\\*@#\\$]{2,5}(es|ing|y)?\\b", RegexOption.IGNORE_CASE)) { "bitch" + it.groupValues[1] }
            .replace(Regex("\\ba[\\*@#\\$]{2,3}hole(s)?\\b", RegexOption.IGNORE_CASE)) { "asshole" + it.groupValues[1] }
            .replace(Regex("\\bd[\\*@#\\$]{2}n\\b", RegexOption.IGNORE_CASE), "damn")
            .replace(Regex("\\bh[\\*@#\\$]{2}l\\b", RegexOption.IGNORE_CASE), "hell")
    }

    private fun detectGenderFromName(name: String): Gender? {
        val tokens = name.uppercase().split(" ", "_", "-", ".")
        if (tokens.any { it in femaleNames }) return Gender.FEMALE
        if (tokens.any { it in maleNames }) return Gender.MALE
        return null
    }

    private fun detectGenderFromDialogueGrammar(text: String): Gender? {
        if (listOf("रही हूँ", "रही हूं", "जाऊँगी", "करूँगी", "सकती हूँ", "चाहती हूँ", "गई थी").any { text.contains(it) }) return Gender.FEMALE
        if (listOf("रहा हूँ", "रहा हूं", "जाऊँगा", "करूँगा", "सकता हूँ", "चाहता हूँ", "गया था").any { text.contains(it) }) return Gender.MALE
        return null
    }

    private fun isLikelySpeakerTag(tag: String): Boolean {
        val clean = tag.trim()
        if (clean.length !in 2..22) return false
        val words = clean.split(" ").filter { it.isNotBlank() }
        return words.size <= 3 && words.none { it.uppercase() in setOf("MUSIC", "LAUGHING", "APPLAUSE", "SIGHS") }
    }

    fun expandAbbreviations(s: String): String {
        return s.replace(Regex("\\bMr\\."), "Mister").replace(Regex("\\bMrs\\."), "Missus")
            .replace(Regex("\\bDr\\."), "Doctor").replace(Regex("\\bSgt\\."), "Sergeant")
    }

    fun isIgnoredLine(line: String): Boolean {
        if (line.contains('©') || line.contains('®') || line.contains('™')) return true
        val low = line.lowercase().trim()
        val blocked = listOf(
            "स्लाइड करके बार", "सबटाइटल पर रखें", "studio dubber", "locked", "reset", "copyright",
            "all rights reserved", "trademark", "rockstar games", "rockstar north", "take-two",
            "interactive software", "ported by", "modded by", "loading...", "saving..."
        )
        if (blocked.any { low.contains(it) }) return true
        val hasYear = Regex("\\b(19|20)\\d{2}\\b").containsMatchIn(low)
        val hasEntity = listOf("inc", "ltd", "llc", "corp", "studio", "rights", "reserved").any { low.contains(it) }
        return hasYear && hasEntity
    }

    fun isValidSubtitle(text: String, uncensored: Boolean): Boolean {
        val minLen = if (uncensored) 2 else 3
        val minRatio = if (uncensored) 0.30f else 0.45f
        if (text.length < minLen) return false
        val letters = text.count { it.isLetter() }
        return letters >= 2 && (letters.toFloat() / text.length) >= minRatio
    }

    fun similarityPct(curr: String, prev: String): Int {
        if (prev.isEmpty()) return 0
        val a = curr.lowercase().trim()
        val b = prev.lowercase().trim()
        if (a == b) return 100
        val wa = a.split(" ").filter { it.isNotBlank() }.toSet()
        val wb = b.split(" ").filter { it.isNotBlank() }.toSet()
        if (wa.isEmpty()) return 0
        return ((wa.intersect(wb).size.toFloat() / maxOf(wa.size, wb.size)) * 100).toInt()
    }

    fun enhanceBitmapForOcr(src: Bitmap): Bitmap {
        val sc = if (src.height < 140) 1.5f else 1.0f
        val out = Bitmap.createBitmap((src.width * sc).toInt(), (src.height * sc).toInt(), Bitmap.Config.ARGB_8888)
        val c = 1.55f
        val t = (-0.5f * c + 0.5f) * 255f
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        }
        Canvas(out).drawBitmap(src, null, Rect(0, 0, out.width, out.height), paint)
        return out
    }
}
// === END OF FILE ===
