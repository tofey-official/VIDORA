package com.tensei.ytxtube.mirnahplayer

import java.text.Normalizer
import java.util.Locale

/**
 * Track matching and human-friendly naming shared by ExoEngine and VlcEngine.
 */
object TrackChoice {
    data class Candidate(val language: String?, val label: String?)

    private val undetermined = setOf("und", "zxx", "mis", "mul", "qaa", "")

    private val bibliographic = mapOf(
        "fre" to "fr", "ger" to "de", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el",
        "rum" to "ro", "slo" to "sk", "per" to "fa", "ice" to "is", "mac" to "mk", "may" to "ms",
        "wel" to "cy", "arm" to "hy", "baq" to "eu", "geo" to "ka", "alb" to "sq",
    )

    private val iso3to1: Map<String, String> by lazy {
        buildMap { for (c in Locale.getISOLanguages()) runCatching { put(Locale(c).isO3Language.lowercase(), c) } }
    }

    private val nameToCode: Map<String, String> by lazy {
        buildMap {
            for (c in Locale.getISOLanguages()) {
                val l = Locale(c)
                listOf(
                    l.getDisplayLanguage(Locale.ENGLISH),
                    l.getDisplayLanguage(l),
                    l.getDisplayLanguage(Locale.FRENCH),
                ).map { fold(it) }.filter { it.length > 3 && it != c }.forEach { putIfAbsent(it, c) }
            }
            for (w in listOf("vf", "vff", "vfq", "vfi", "vf2", "truefrench", "francais")) put(w, "fr")
            put("anglais", "en"); put("arabe", "ar"); put("arabic", "ar"); put("عربي", "ar"); put("العربية", "ar")
            put("espagnol", "es"); put("allemand", "de"); put("italien", "it"); put("portugais", "pt")
            put("turc", "tr"); put("turkish", "tr")
        }
    }

    private fun fold(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    fun normalizeLanguage(raw: String?): String? {
        val tag = raw?.trim()?.lowercase()?.replace('_', '-')?.substringBefore('-').orEmpty()
        if (tag in undetermined) return null
        return when {
            tag.length == 2 -> tag
            tag.length == 3 -> bibliographic[tag] ?: iso3to1[tag] ?: tag
            else -> nameToCode[fold(tag)]
        }
    }

    fun languageFromLabel(label: String?): String? {
        if (label.isNullOrBlank()) return null
        val words = fold(label).split(Regex("[^\\p{L}0-9]+")).filter { it.isNotEmpty() }
        words.forEach { nameToCode[it]?.let { c -> return c } }
        Regex("\\[([A-Za-z-]{2,3})]").find(label)?.groupValues?.get(1)?.let { normalizeLanguage(it) }
            ?.takeIf { it.length == 2 }?.let { return it }
        return words.singleOrNull()?.takeIf { it.length in 2..3 }?.let { normalizeLanguage(it) }
            ?.takeIf { it.length == 2 && it in Locale.getISOLanguages() }
    }

    fun effectivePreferred(setting: List<String>, remembered: String?, uiLanguage: String): List<String> {
        val base = setting.mapNotNull { normalizeLanguage(it) }.ifEmpty { listOfNotNull(normalizeLanguage(uiLanguage)) }
        return (listOfNotNull(normalizeLanguage(remembered)) + base).distinct()
    }

    fun bestIndex(candidates: List<Candidate>, preferred: List<String>): Int? {
        for (p in preferred.mapNotNull { normalizeLanguage(it) }) {
            candidates.indexOfFirst { normalizeLanguage(it.language) == p }.takeIf { it >= 0 }?.let { return it }
            candidates.indexOfFirst { normalizeLanguage(it.language) == null && languageFromLabel(it.label) == p }
                .takeIf { it >= 0 }?.let { return it }
        }
        return null
    }

    private val generic = Regex("^(track|piste|audio|subtitle|sous-titre|sous-titres|text|spu|#)\\s*#?\\d*$", RegexOption.IGNORE_CASE)

    fun channelsLabel(n: Int): String? = when {
        n <= 0 -> null
        n == 1 -> "1.0"
        n == 2 -> "2.0"
        n == 6 -> "5.1"
        n == 8 -> "7.1"
        else -> "${n}ch"
    }

    fun codecLabel(mime: String?): String? {
        val m = mime?.lowercase() ?: return null
        return when {
            m.endsWith("eac3") || m.endsWith("eac3-joc") -> "E-AC3"
            m.endsWith("ac3") -> "AC3"
            m.endsWith("mp4a-latm") || m.endsWith("aac") -> "AAC"
            m.contains("true-hd") || m.contains("truehd") -> "TrueHD"
            m.contains("dts") -> "DTS"
            m.endsWith("opus") -> "Opus"
            m.endsWith("mpeg") || m.endsWith("mp3") -> "MP3"
            m.endsWith("flac") -> "FLAC"
            m.startsWith("text/") || m.contains("subrip") || m.contains("x-ssa") || m.contains("vtt") ||
                m.contains("ttml") || m.contains("pgs") || m.contains("dvb") || m.contains("vobsub") -> null
            else -> m.substringAfter('/').uppercase().takeIf { it.isNotBlank() }
        }
    }

    fun humanLabel(
        language: String?,
        label: String?,
        codec: String?,
        channels: Int,
        forced: Boolean,
        index: Int,
        ui: Locale,
    ): String {
        val code = normalizeLanguage(language) ?: languageFromLabel(label)
        val langName = code?.let { Locale(it).getDisplayLanguage(ui).replaceFirstChar { c -> c.uppercase() } }
            ?.takeIf { it.isNotBlank() && it.lowercase() != code }
        val cleaned = label
            ?.replace(Regex("^(Track|Piste)\\s*\\d+\\s*-\\s*", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("^\\[(.*)]$"), "$1")
            ?.trim()
            .orEmpty()
        val name = langName ?: cleaned.takeIf { it.isNotBlank() && !generic.matches(it) } ?: "#$index"
        val extra = cleaned.takeIf {
            langName != null && it.isNotBlank() && !generic.matches(it) &&
                languageFromLabel(it) == null && normalizeLanguage(it) == null && !it.equals(langName, true)
        }
        val tech = listOfNotNull(codec, channelsLabel(channels)).joinToString(" ")
        val flags = buildList {
            if (tech.isNotBlank()) add(tech)
            if (forced) add(
                when (ui.language) {
                    "ar" -> "إجباري"
                    "fr" -> "forcés"
                    else -> "forced"
                }
            )
        }.joinToString(", ")
        return buildString {
            append(name)
            if (extra != null) append(" – ").append(extra)
            if (flags.isNotBlank()) append(" (").append(flags).append(')')
        }
    }
}
