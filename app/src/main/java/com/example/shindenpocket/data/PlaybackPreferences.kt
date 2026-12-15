package com.example.shindenpocket.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lokalny zapis uruchomionych odcinków, niezależny od potwierdzonego stanu obejrzenia.
 * Dane są rozdzielone według `userId` i nie zawierają sekretów ani pozycji odtwarzania.
 */
data class RecentPlayback(
    val animeId: Int,
    val episodeId: Int,
    val episodeNumber: String?,
    val service: String?
)

object PlaybackPreferences {
    private const val NAME = "shinden_pocket_playback_v1"
    private const val MAX_RECENT = 12

    // Wartości zapisywane w prefs; kolejność jest kolejnością w ustawieniach.
    internal val QUALITY_VALUES = listOf("auto", "highest", "1080", "720", "480", "any")

    // Etykiety językowe są dokładnie tymi z parsera źródeł.
    internal val LANGUAGE_VALUES = listOf(
        "Polski", "Polski AI", "Japoński", "Angielski", "Niemiecki",
        "Francuski", "Hiszpański", "Włoski", "Rosyjski"
    )

    private fun pref(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun recentKey(userId: Int) = "recent_v2_$userId"

    // Tryb wyboru źródła: dla anime, globalny albo pierwsze dostępne.
    fun sourceMode(context: Context, userId: Int): String =
        if (userId <= 0) "anime" else pref(context).getString("source_mode_$userId", "anime")
            ?.takeIf { it in setOf("anime", "global", "first") } ?: "anime"

    fun setSourceMode(context: Context, userId: Int, mode: String) {
        if (userId > 0 && mode in setOf("anime", "global", "first"))
            pref(context).edit().putString("source_mode_$userId", mode).apply()
    }

    /** Preferowana jakość: `auto`, `highest`, `1080`, `720`, `480` albo `any`. */
    fun qualityPreference(context: Context, userId: Int): String =
        if (userId <= 0) "auto" else pref(context).getString("source_quality_$userId", "auto")
            ?.takeIf { it in QUALITY_VALUES } ?: "auto"

    fun setQualityPreference(context: Context, userId: Int, value: String) {
        if (userId > 0 && value in QUALITY_VALUES)
            pref(context).edit().putString("source_quality_$userId", value).apply()
    }

    /** Preferowany język audio; `null` oznacza dowolny (brak wpisu). */
    fun preferredAudioLanguage(context: Context, userId: Int): String? =
        languagePreference(context, userId, "audio_language_$userId")

    fun setPreferredAudioLanguage(context: Context, userId: Int, language: String?) {
        setLanguagePreference(context, userId, "audio_language_$userId", language)
    }

    /** Preferowany język napisów; `null` oznacza dowolny (brak wpisu). */
    fun preferredSubtitleLanguage(context: Context, userId: Int): String? =
        languagePreference(context, userId, "subtitle_language_$userId")

    fun setPreferredSubtitleLanguage(context: Context, userId: Int, language: String?) {
        setLanguagePreference(context, userId, "subtitle_language_$userId", language)
    }

    private fun languagePreference(context: Context, userId: Int, key: String): String? =
        if (userId <= 0) null else pref(context).getString(key, null)
            ?.takeIf { it in LANGUAGE_VALUES }

    private fun setLanguagePreference(context: Context, userId: Int, key: String, language: String?) {
        if (userId <= 0) return
        if (language == null) {
            pref(context).edit().remove(key).apply()
        } else if (language in LANGUAGE_VALUES) {
            pref(context).edit().putString(key, language).apply()
        }
    }

    /** Potwierdzony serwis globalny — wyłącznie po dowodzie działającego odtwarzania. */
    fun verifiedService(context: Context, userId: Int): String? =
        if (userId <= 0) null else pref(context).getString("verified_service_$userId", null)
            ?.takeIf { it.isNotBlank() }

    fun verifiedService(context: Context, userId: Int, titleId: Int): String? =
        if (userId <= 0 || titleId <= 0) null else
            pref(context).getString("verified_service_${userId}_$titleId", null)
                ?.takeIf { it.isNotBlank() }

    private fun legacyService(context: Context, userId: Int): String? =
        pref(context).getString("service_$userId", null)?.takeIf { it.isNotBlank() }

    private fun legacyService(context: Context, userId: Int, titleId: Int): String? =
        pref(context).getString("service_${userId}_$titleId", null)?.takeIf { it.isNotBlank() }

    /**
     * Zapisuje serwis dopiero po potwierdzonym odtworzeniu. Nie dotyka dawnych
     * kluczy `service_*`, które pozostają wyłącznie etykietą preferencji.
     */
    fun confirmWorkingService(context: Context, userId: Int, titleId: Int, service: String) {
        val name = service.trim().take(80)
        if (userId <= 0 || titleId <= 0 || name.isEmpty()) return
        pref(context).edit()
            .putString("verified_service_$userId", name)
            .putString("verified_service_${userId}_$titleId", name)
            .apply()
    }

    /**
     * Kolejność indeksów do automatycznego wyboru źródła. Nieudane indeksy
     * trafiają na koniec, ale pozostają wybieralne ręcznie.
     */
    fun rankedIndices(
        context: Context,
        userId: Int,
        titleId: Int,
        sources: List<EpisodeSource>,
        failed: Set<Int> = emptySet()
    ): List<Int> {
        if (sources.isEmpty()) return emptyList()
        if (userId <= 0 || titleId <= 0) return sources.indices.toList()
        val mode = sourceMode(context, userId)
        // Ta sama reguła co etykieta: potwierdzony hosting, potem dawna preferencja.
        val host = preferredService(context, userId, titleId)
        return PlaybackSourceRanking.rank(
            sources = sources,
            mode = mode,
            confirmedService = host,
            failed = failed,
            quality = qualityPreference(context, userId),
            audioLanguage = preferredAudioLanguage(context, userId),
            subtitleLanguage = preferredSubtitleLanguage(context, userId)
        )
    }

    fun askOnNext(context: Context, userId: Int): Boolean =
        userId > 0 && pref(context).getBoolean("ask_next_$userId", true)

    fun setAskOnNext(context: Context, userId: Int, value: Boolean) {
        if (userId > 0) pref(context).edit().putBoolean("ask_next_$userId", value).apply()
    }

    fun askOnClose(context: Context, userId: Int): Boolean =
        userId > 0 && pref(context).getBoolean("ask_close_$userId", true)

    fun setAskOnClose(context: Context, userId: Int, value: Boolean) {
        if (userId > 0) pref(context).edit().putBoolean("ask_close_$userId", value).apply()
    }

    /** Globalna etykieta: potwierdzony hosting, potem dawna ręczna preferencja. */
    fun preferredService(context: Context, userId: Int): String? =
        if (userId <= 0) null else PlaybackSourceRanking.preferredHost(
            mode = "global",
            verifiedForTitle = null,
            legacyForTitle = null,
            verifiedGlobal = verifiedService(context, userId),
            legacyGlobal = legacyService(context, userId)
        )

    /** Etykieta anime z tą samą regułą, której używa ranking źródeł. */
    fun preferredService(context: Context, userId: Int, animeId: Int): String? =
        if (userId <= 0 || animeId <= 0) null else PlaybackSourceRanking.preferredHost(
            mode = sourceMode(context, userId),
            verifiedForTitle = verifiedService(context, userId, animeId),
            legacyForTitle = legacyService(context, userId, animeId),
            verifiedGlobal = verifiedService(context, userId),
            legacyGlobal = legacyService(context, userId)
        )

    /**
     * Miękka, ręczna preferencja w dawnych kluczach `service_*`. Ranking używa
     * jej dopiero, gdy brak potwierdzonego hostingu; nie jest dowodem działania.
     */
    fun saveService(context: Context, userId: Int, service: String) {
        if (userId > 0 && service.isNotBlank()) {
            pref(context).edit().putString("service_$userId", service).apply()
        }
    }

    /** Zapisuje źródło dla anime i jako bieżącą preferencję globalną. */
    fun saveService(context: Context, userId: Int, animeId: Int, service: String) {
        if (userId <= 0 || animeId <= 0 || service.isBlank()) return
        val current = recent(context, userId)
        val updated = current.map {
            if (it.animeId == animeId) it.copy(service = service) else it
        }
        pref(context).edit()
            .putString("service_$userId", service)
            .putString("service_${userId}_$animeId", service)
            .putString(recentKey(userId), encode(updated))
            .apply()
    }

    fun lastEpisode(context: Context, userId: Int, animeId: Int): Int? =
        if (userId <= 0 || animeId <= 0) null else
            pref(context).getInt("episode_${userId}_$animeId", -1).takeIf { it > 0 }

    fun lastAnime(context: Context, userId: Int): Int? =
        if (userId <= 0) null else
            pref(context).getInt("anime_$userId", -1).takeIf { it > 0 }

    /** Ostatnio otwarte anime, od najnowszego; uwzględnia także pojedynczy zapis bez listy. */
    fun recent(context: Context, userId: Int): List<RecentPlayback> {
        if (userId <= 0) return emptyList()
        val json = pref(context).getString(recentKey(userId), null)
        if (json.isNullOrBlank()) {
            val animeId = lastAnime(context, userId) ?: return emptyList()
            val episodeId = lastEpisode(context, userId, animeId) ?: return emptyList()
            return listOf(RecentPlayback(animeId, episodeId, null, preferredService(context, userId)))
        }
        return try {
            val array = JSONArray(json)
            val seen = HashSet<Int>()
            buildList {
                for (index in 0 until minOf(array.length(), 40)) {
                    val item = array.optJSONObject(index) ?: continue
                    val animeId = item.optInt("anime", -1)
                    val episodeId = item.optInt("episode", -1)
                    if (animeId <= 0 || episodeId <= 0 || !seen.add(animeId)) continue
                    add(RecentPlayback(
                        animeId = animeId,
                        episodeId = episodeId,
                        episodeNumber = item.optString("number").takeIf { it.isNotBlank() },
                        service = item.optString("service").takeIf { it.isNotBlank() }
                    ))
                    if (size >= MAX_RECENT) break
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Wywoływane dopiero po faktycznym otwarciu odtwarzacza. */
    fun saveOpened(
        context: Context,
        userId: Int,
        animeId: Int,
        episodeId: Int,
        episodeNumber: String? = null,
        service: String? = null
    ) {
        if (userId <= 0 || animeId <= 0 || episodeId <= 0) return
        val effectiveService = service?.takeIf { it.isNotBlank() }
            ?: preferredService(context, userId, animeId)
        val history = listOf(
            RecentPlayback(animeId, episodeId, episodeNumber, effectiveService)
        ) + recent(context, userId).filterNot { it.animeId == animeId }
        pref(context).edit()
            .putInt("episode_${userId}_$animeId", episodeId)
            .putInt("anime_$userId", animeId)
            .putString(recentKey(userId), encode(history.take(MAX_RECENT)))
            .apply()
    }

    private fun encode(items: List<RecentPlayback>): String {
        val array = JSONArray()
        items.take(MAX_RECENT).forEach { item ->
            array.put(JSONObject().apply {
                put("anime", item.animeId)
                put("episode", item.episodeId)
                item.episodeNumber?.let { put("number", it) }
                item.service?.let { put("service", it) }
            })
        }
        return array.toString()
    }
}
