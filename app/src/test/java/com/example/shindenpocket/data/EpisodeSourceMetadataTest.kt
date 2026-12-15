package com.example.shindenpocket.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeSourceMetadataTest {

    @Test
    fun legacyConstructorKeepsFieldOrderAndNewMetadataDefaultsToEmpty() {
        val source = EpisodeSource(
            service = "Cda",
            quality = "1080p",
            languages = listOf("Polski", "Japoński"),
            addedAt = "wczoraj",
            playerId = "98765"
        )

        assertEquals("Cda", source.service)
        assertEquals("1080p", source.quality)
        assertEquals(listOf("Polski", "Japoński"), source.languages)
        assertEquals("wczoraj", source.addedAt)
        assertEquals("98765", source.playerId)
        assertEquals(emptyList<String>(), source.audioLanguages)
        assertEquals(emptyList<String>(), source.subtitleLanguages)
    }

    @Test
    fun embeddedPlayersSplitAudioAndSubtitlesAndKeepLegacyUnion() {
        val html = """
            <html><body>
            <script id="episode-players-data" type="application/json">
            {"episodeId":26,"players":[
              {"online_id":111,"player":"Cda","res":1080,"audio":"pl,jp","sub":"pl,iPL"},
              {"online_id":"222","player":"VK","res":720,"audio":"jp"},
              {"online_id":333,"player":"Mega","res":0}
            ]}
            </script>
            </body></html>
        """.trimIndent()

        val sources = EpisodeSourcesApi.parseEpisodeSources(
            html, titleId = 1, episodeId = 26, userId = 7
        )

        assertEquals(3, sources.size)
        assertEquals(listOf("Polski", "Japoński", "Polski AI"), sources[0].languages)
        assertEquals(listOf("Polski", "Japoński"), sources[0].audioLanguages)
        assertEquals(listOf("Polski", "Polski AI"), sources[0].subtitleLanguages)
        assertEquals("111", sources[0].playerId)

        // Brak pola `sub` nie jest uzupełniany domyślnymi napisami.
        assertEquals(listOf("Japoński"), sources[1].languages)
        assertEquals(listOf("Japoński"), sources[1].audioLanguages)
        assertEquals(emptyList<String>(), sources[1].subtitleLanguages)
        assertEquals("222", sources[1].playerId)

        assertNull(sources[2].quality)
        assertEquals(emptyList<String>(), sources[2].languages)
        assertEquals(emptyList<String>(), sources[2].audioLanguages)
        assertEquals(emptyList<String>(), sources[2].subtitleLanguages)
        assertEquals("333", sources[2].playerId)
    }

    @Test
    fun languageArraysAreAcceptedAndUnknownFieldsAreIgnored() {
        val html = """
            <html><body>
            <script id="episode-players-data" type="application/json">
            {"players":[
              {"online_id":1,"player":"Cda","res":720,"audio":["pl"],"sub":["iPL","en"],"extra":"de"}
            ]}
            </script>
            </body></html>
        """.trimIndent()

        val source = EpisodeSourcesApi.parseEpisodeSources(
            html, titleId = 1, episodeId = 26, userId = 7
        ).single()

        assertEquals(listOf("Polski"), source.audioLanguages)
        assertEquals(listOf("Polski AI", "Angielski"), source.subtitleLanguages)
        assertEquals(listOf("Polski", "Polski AI", "Angielski"), source.languages)
    }

    @Test
    fun duplicateLanguageCodesAreCollapsedWithoutReordering() {
        val html = """
            <html><body>
            <script id="episode-players-data" type="application/json">
            {"players":[
              {"online_id":1,"player":"Cda","res":720,"audio":"pl,pl,jp","sub":"pl,iPL,iPL"}
            ]}
            </script>
            </body></html>
        """.trimIndent()

        val source = EpisodeSourcesApi.parseEpisodeSources(
            html, titleId = 1, episodeId = 26, userId = 7
        ).single()

        assertEquals(listOf("Polski", "Japoński"), source.audioLanguages)
        assertEquals(listOf("Polski", "Polski AI"), source.subtitleLanguages)
        assertEquals(listOf("Polski", "Japoński", "Polski AI"), source.languages)
    }

    @Test
    fun tableLayoutKeepsMergedLanguagesWithoutInventingAudioOrSubtitles() {
        val html = """
            <html><body>
            <table>
              <tr><th>Serwis</th><th>Jakość</th><th>Dodano</th><th>Oglądaj</th></tr>
              <tr>
                <td>
                  <span class="flag-icon flag-icon-pl" title="Polski"></span>
                  <span class="flag-icon flag-icon-jp" title="Japoński"></span>
                  Cda
                </td>
                <td>1080p</td>
                <td>wczoraj</td>
                <td><button data-episode='{"online_id":"987"}'>▶</button></td>
              </tr>
            </table>
            </body></html>
        """.trimIndent()

        val source = EpisodeSourcesApi.parseEpisodeSources(
            html, titleId = 1, episodeId = 26, userId = 7
        ).single()

        assertEquals("Cda", source.service)
        assertEquals("1080p", source.quality)
        assertEquals("wczoraj", source.addedAt)
        assertEquals(listOf("Polski", "Japoński"), source.languages)
        // Stary układ nie rozdziela audio od napisów — nie zgadujemy.
        assertEquals(emptyList<String>(), source.audioLanguages)
        assertEquals(emptyList<String>(), source.subtitleLanguages)
        assertEquals("987", source.playerId)
    }

    @Test
    fun playerIdPrefersExactIdAndRejectsAmbiguousJsonMetadata() {
        val html = """
            <html><body>
            <table>
              <tr><th>Serwis</th><th>Jakość</th><th>Dodano</th><th>Oglądaj</th></tr>
              <tr><td>Raw</td><td>720p</td><td>-</td>
                  <td><button data-episode="555">▶</button></td></tr>
              <tr><td>Json</td><td>720p</td><td>-</td>
                  <td><button data-episode='{"online_id":"777"}'>▶</button></td></tr>
              <tr><td>Ambiguous</td><td>720p</td><td>-</td>
                  <td><button data-episode='{"online_id":"1"}'>▶</button>
                      <button data-episode='{"online_id":"2"}'>▶</button></td></tr>
              <tr><td>Bad</td><td>720p</td><td>-</td>
                  <td><button data-episode='{"online_id":"abc"}'>▶</button></td></tr>
              <tr><td>Generic</td><td>720p</td><td>-</td>
                  <td><button data-id="999">▶</button></td></tr>
            </table>
            </body></html>
        """.trimIndent()

        val sources = EpisodeSourcesApi.parseEpisodeSources(
            html, titleId = 1, episodeId = 26, userId = 7
        )

        // `data-id` nie jest udokumentowanym online_id, więc nie jest używane.
        assertEquals(
            listOf("555", "777", null, null, null),
            sources.map { it.playerId }
        )
    }
}
