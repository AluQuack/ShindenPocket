package com.example.shindenpocket.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackControlsTest {
    @Test
    fun sourceStatusCanShowSelectionPreferenceAndFailureTogether() {
        assertEquals(
            "Aktywne · Preferowane · Błąd: Brak odpowiedzi",
            playbackSourceAnnotation(active = true, preferred = true, error = "Brak odpowiedzi")
        )
    }

    @Test
    fun ordinarySourceDoesNotShowEmptyFailureLabel() {
        assertEquals("", playbackSourceAnnotation(active = false, preferred = false, error = " "))
    }
}
