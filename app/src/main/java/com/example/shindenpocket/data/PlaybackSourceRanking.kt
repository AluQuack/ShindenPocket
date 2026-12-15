package com.example.shindenpocket.data

import java.text.Normalizer
import java.util.Locale

/**
 * Deterministyczna kolejność źródeł odcinka. Czysta funkcja bez Androida,
 * więc reguły wyboru są testowalne. Nieudane źródła zawsze idą na koniec.
 *
 * Priorytet ustawień użytkownika:
 * - jakość „highest” lub konkretna (1080/720/480) przed językami i hostingiem,
 * - języki (audio przed napisami) przed hostingiem,
 * - hosting przed jakością tylko w trybie „auto”,
 * - „any” pomija jakość całkowicie.
 * Tryb źródła „first” zachowuje pierwotną kolejność (poza nieudanymi).
 */
internal object PlaybackSourceRanking {
    private val RESOLUTION = Regex("(\\d{3,4})")
    private val MARKS = Regex("\\p{M}+")
    private val SPACES = Regex("\\s+")

    fun rank(
        sources: List<EpisodeSource>,
        mode: String,
        confirmedService: String?,
        failed: Set<Int> = emptySet(),
        quality: String = "auto",
        audioLanguage: String? = null,
        subtitleLanguage: String? = null
    ): List<Int> {
        val indices = sources.indices.toList()
        // Tryb „first” zachowuje dotychczasowe znaczenie: pierwsze dostępne źródło.
        if (mode == "first") {
            return indices.sortedWith(
                compareBy<Int>({ if (it in failed) 1 else 0 }, { it })
            )
        }

        val confirmed = confirmedService?.trim()?.takeIf { it.isNotEmpty() }
        val failedKey = { index: Int -> if (index in failed) 1 else 0 }
        val hostKey = { index: Int ->
            confirmed != null && sources[index].service.equals(confirmed, ignoreCase = true)
        }
        val audioKeys = indices.map { audioMatchScore(sources[it], audioLanguage) }
        val subtitleKeys = indices.map { subtitleMatchScore(sources[it], subtitleLanguage) }
        val resolutionKeys = indices.map { resolutionScore(sources[it].quality) }

        val comparator = when (quality) {
            "highest" -> compareBy<Int>(failedKey)
                .thenByDescending { resolutionKeys[it] }
                .thenByDescending { audioKeys[it] }
                .thenByDescending { subtitleKeys[it] }
                .thenByDescending { hostKey(it) }
                .thenBy { it }
            "1080", "720", "480" -> {
                val target = qualityTarget(quality) ?: 0
                val fitKeys = indices.map { qualityFit(target, sources[it].quality) }
                compareBy<Int>(failedKey)
                    .thenBy { fitKeys[it] }
                    .thenByDescending { audioKeys[it] }
                    .thenByDescending { subtitleKeys[it] }
                    .thenByDescending { hostKey(it) }
                    .thenBy { it }
            }
            "any" -> compareBy<Int>(failedKey)
                .thenByDescending { audioKeys[it] }
                .thenByDescending { subtitleKeys[it] }
                .thenByDescending { hostKey(it) }
                .thenBy { it }
            else -> compareBy<Int>(failedKey)
                .thenByDescending { audioKeys[it] }
                .thenByDescending { subtitleKeys[it] }
                .thenByDescending { hostKey(it) }
                .thenByDescending { resolutionKeys[it] }
                .thenBy { it }
        }
        return indices.sortedWith(comparator)
    }

    /**
     * Wspólne źródło prawdy dla etykiety i rankingu: potwierdzony hosting ma
     * pierwszeństwo, dawna ręczna preferencja jest fallbackiem. Tryb „first”
     * nie preferuje żadnego serwisu.
     */
    internal fun preferredHost(
        mode: String,
        verifiedForTitle: String?,
        legacyForTitle: String?,
        verifiedGlobal: String?,
        legacyGlobal: String?
    ): String? = when (mode) {
        "first" -> null
        "global" -> verifiedGlobal.nonBlank() ?: legacyGlobal.nonBlank()
        else -> verifiedForTitle.nonBlank()
            ?: legacyForTitle.nonBlank()
            ?: verifiedGlobal.nonBlank()
            ?: legacyGlobal.nonBlank()
    }

    private fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    /** Jakość liczbowa; „HD” i brak danych nie są zgadywane jako konkretna rozdzielczość. */
    internal fun resolutionScore(quality: String?): Int {
        val text = quality?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (text.isEmpty()) return 0
        if (text.contains("8k")) return 4320
        if (text.contains("4k")) return 2160
        return RESOLUTION.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    internal fun qualityTarget(preference: String): Int? = when (preference) {
        "1080" -> 1080
        "720" -> 720
        "480" -> 480
        else -> null
    }

    /**
     * Dopasowanie do limitu jakości: najpierw dokładna wartość, potem kolejno
     * niższe rozdzielczości, a gdy ich brak — najniższa powyżej limitu.
     * Nieznana jakość nie wygrywa.
     */
    internal fun qualityFit(target: Int, quality: String?): Int {
        val resolution = resolutionScore(quality)
        return when {
            resolution <= 0 -> Int.MAX_VALUE
            resolution <= target -> target - resolution
            else -> target + resolution
        }
    }

    internal fun audioMatchScore(source: EpisodeSource, preferred: String?): Int =
        matchScore(preferred, source.audioLanguages)

    internal fun subtitleMatchScore(source: EpisodeSource, preferred: String?): Int =
        matchScore(preferred, source.subtitleLanguages)

    private fun matchScore(
        preferred: String?,
        roleLanguages: List<String>
    ): Int {
        val wanted = preferred?.let(::normalize)?.takeIf { it.isNotEmpty() } ?: return 0
        return if (roleLanguages.any { normalize(it) == wanted }) 1 else 0
    }

    private fun normalize(language: String): String =
        Normalizer.normalize(language, Normalizer.Form.NFD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
            .replace(SPACES, " ")
            .trim()
}
