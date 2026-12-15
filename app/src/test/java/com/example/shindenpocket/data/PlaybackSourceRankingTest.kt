package com.example.shindenpocket.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSourceRankingTest {

    private fun source(
        service: String,
        quality: String? = null,
        languages: List<String> = emptyList(),
        audio: List<String> = emptyList(),
        subtitles: List<String> = emptyList()
    ) = EpisodeSource(
        service = service,
        quality = quality,
        languages = languages,
        addedAt = null,
        playerId = null,
        audioLanguages = audio,
        subtitleLanguages = subtitles
    )

    @Test
    fun equalSourcesKeepOriginalOrderAndRankingIsDeterministic() {
        val sources = List(3) { source("Cda", "720p", listOf("Polski")) }

        val first = PlaybackSourceRanking.rank(sources, "anime", "Cda")

        assertEquals(listOf(0, 1, 2), first)
        assertEquals(first, PlaybackSourceRanking.rank(sources, "anime", "Cda"))
        assertEquals(emptyList<Int>(), PlaybackSourceRanking.rank(emptyList(), "anime", "Cda"))
    }

    @Test
    fun firstModeKeepsOriginalOrderAndMovesFailedToEnd() {
        val sources = listOf(
            source("A", "1080p"),
            source("B", "720p"),
            source("C", "480p")
        )

        assertEquals(listOf(0, 1, 2), PlaybackSourceRanking.rank(sources, "first", null))
        // W trybie „first” potwierdzony serwis nie zmienia kolejności.
        assertEquals(listOf(0, 2, 1), PlaybackSourceRanking.rank(sources, "first", "B", setOf(1)))
    }

    @Test
    fun explicitLanguagePreferencesBeatHostingAndResolution() {
        val sources = listOf(
            source("VK", "1080p", audio = listOf("Japoński")),
            source("Cda", "480p", audio = listOf("Polski"), subtitles = listOf("Polski")),
            source("Mega", "1080p", audio = listOf("Polski")),
            source("VK", "1080p", audio = listOf("Japoński"))
        )

        assertEquals(
            listOf(1, 2, 0, 3),
            PlaybackSourceRanking.rank(
                sources, "anime", "cda", quality = "auto", audioLanguage = "Polski"
            )
        )
        // Bez preferencji językowych auto stawia potwierdzony hosting przed jakością.
        assertEquals(
            listOf(1, 0, 2, 3),
            PlaybackSourceRanking.rank(sources, "anime", "cda", quality = "auto")
        )
    }

    @Test
    fun qualityModesDistinguishAutoHighestTargetAndAny() {
        val sources = listOf(
            source("A", "720p"),
            source("B", "1080p"),
            source("C", "480p"),
            source("D", null)
        )

        assertEquals(
            listOf(1, 0, 2, 3),
            PlaybackSourceRanking.rank(sources, "global", null, quality = "auto")
        )
        assertEquals(
            listOf(1, 0, 2, 3),
            PlaybackSourceRanking.rank(sources, "global", null, quality = "highest")
        )
        // 720p: dokładna wartość, potem niższe, potem powyżej limitu, brak jakości na końcu.
        assertEquals(
            listOf(0, 2, 1, 3),
            PlaybackSourceRanking.rank(sources, "global", null, quality = "720")
        )
        assertEquals(
            listOf(0, 1, 2, 3),
            PlaybackSourceRanking.rank(sources, "global", null, quality = "any")
        )
        assertEquals(0, PlaybackSourceRanking.qualityFit(720, "720p"))
        assertEquals(240, PlaybackSourceRanking.qualityFit(720, "480p"))
        assertEquals(1800, PlaybackSourceRanking.qualityFit(720, "1080p"))
        assertEquals(Int.MAX_VALUE, PlaybackSourceRanking.qualityFit(720, null))
    }

    @Test
    fun highestQualityBeatsConfirmedHostButAutoKeepsHostFirst() {
        val sources = listOf(
            source("Cda", "720p"),
            source("VK", "1080p")
        )

        assertEquals(
            listOf(0, 1),
            PlaybackSourceRanking.rank(sources, "global", "Cda", quality = "auto")
        )
        assertEquals(
            listOf(1, 0),
            PlaybackSourceRanking.rank(sources, "global", "Cda", quality = "highest")
        )
        assertEquals(
            listOf(0, 1),
            PlaybackSourceRanking.rank(sources, "global", "Cda", quality = "720")
        )
    }

    @Test
    fun failedIndicesGoLastEvenWhenTheirHostingIsConfirmed() {
        val sources = listOf(
            source("Cda", "1080p", audio = listOf("Polski")),
            source("VK", "720p", audio = listOf("Japoński")),
            source("Mega", "480p")
        )

        assertEquals(
            listOf(1, 2, 0),
            PlaybackSourceRanking.rank(sources, "global", "Cda", setOf(0))
        )
        // Nieistniejący indeks nie zmienia kolejności.
        assertEquals(
            listOf(0, 1),
            PlaybackSourceRanking.rank(sources.take(2), "global", "Cda", setOf(9))
        )
    }

    @Test
    fun languagePreferencesUseOnlyMetadataForTheRelevantRole() {
        val humanPolishAudio = source("A", "720p", audio = listOf("Polski"))
        val aiPolishAudio = source("B", "720p", audio = listOf("Polski AI"))
        val polishSubtitles = source("C", "720p", subtitles = listOf("Polski"))
        val legacyPolish = source("D", "720p", languages = listOf("Polski"))
        val noPolish = source("E", "720p", languages = listOf("Japoński"))

        assertEquals(1, PlaybackSourceRanking.audioMatchScore(humanPolishAudio, "Polski"))
        assertEquals(0, PlaybackSourceRanking.audioMatchScore(aiPolishAudio, "Polski"))
        assertEquals(1, PlaybackSourceRanking.subtitleMatchScore(polishSubtitles, "Polski"))
        assertEquals(0, PlaybackSourceRanking.audioMatchScore(legacyPolish, "Polski"))
        assertEquals(0, PlaybackSourceRanking.audioMatchScore(noPolish, "Polski"))
        // Brak wybranej preferencji nie oznacza domyślnego polskiego.
        assertEquals(0, PlaybackSourceRanking.audioMatchScore(humanPolishAudio, null))

        assertEquals(
            listOf(0, 1, 2, 3, 4),
            PlaybackSourceRanking.rank(
                listOf(humanPolishAudio, aiPolishAudio, polishSubtitles, legacyPolish, noPolish),
                "global", null, quality = "any", audioLanguage = "Polski"
            )
        )
    }

    @Test
    fun resolutionScoresAreNumericAndUnknownQualityDoesNotWin() {
        assertEquals(2160, PlaybackSourceRanking.resolutionScore("4K"))
        assertEquals(1080, PlaybackSourceRanking.resolutionScore("1080p"))
        assertEquals(720, PlaybackSourceRanking.resolutionScore("720p60"))
        assertEquals(0, PlaybackSourceRanking.resolutionScore("HD"))
        assertEquals(0, PlaybackSourceRanking.resolutionScore(null))

        val sources = listOf(
            source("A", "720p"),
            source("B", "4K"),
            source("C", null)
        )
        assertEquals(listOf(1, 0, 2), PlaybackSourceRanking.rank(sources, "global", null))
    }

    @Test
    fun preferredHostUsesVerifiedThenLegacyFallbackAndFirstModeIgnoresBoth() {
        assertEquals(
            "VerifiedTitle",
            PlaybackSourceRanking.preferredHost(
                mode = "anime",
                verifiedForTitle = "VerifiedTitle",
                legacyForTitle = "LegacyTitle",
                verifiedGlobal = "VerifiedGlobal",
                legacyGlobal = "LegacyGlobal"
            )
        )
        assertEquals(
            "LegacyTitle",
            PlaybackSourceRanking.preferredHost(
                mode = "anime",
                verifiedForTitle = " ",
                legacyForTitle = "LegacyTitle",
                verifiedGlobal = "VerifiedGlobal",
                legacyGlobal = "LegacyGlobal"
            )
        )
        assertEquals(
            "VerifiedGlobal",
            PlaybackSourceRanking.preferredHost(
                mode = "anime",
                verifiedForTitle = null,
                legacyForTitle = null,
                verifiedGlobal = "VerifiedGlobal",
                legacyGlobal = "LegacyGlobal"
            )
        )
        assertEquals(
            "LegacyGlobal",
            PlaybackSourceRanking.preferredHost(
                mode = "global",
                verifiedForTitle = "VerifiedTitle",
                legacyForTitle = "LegacyTitle",
                verifiedGlobal = null,
                legacyGlobal = "LegacyGlobal"
            )
        )
        assertEquals(
            null,
            PlaybackSourceRanking.preferredHost(
                mode = "first",
                verifiedForTitle = "VerifiedTitle",
                legacyForTitle = "LegacyTitle",
                verifiedGlobal = "VerifiedGlobal",
                legacyGlobal = "LegacyGlobal"
            )
        )
    }
}
