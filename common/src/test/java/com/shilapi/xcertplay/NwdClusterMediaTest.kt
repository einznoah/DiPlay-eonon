package com.shilapi.xcertplay

import com.shilapi.xcertplay.media.CarPlayNowPlaying
import org.junit.Assert.assertEquals
import org.junit.Test

class NwdClusterMediaTest {
    private val song = CarPlayNowPlaying(title = "One", artist = "A", elapsedMillis = 0, playing = true)

    @Test fun framesMatchTheOnesTheClusterShowed() {
        // Sent by hand on the car: the cluster showed IPOD, then track 3 at 2:45.
        assertEquals("2EC002061027", NwdClusterMediaState.frame(0xC0, 0x06, 0x10))
        assertEquals("2EC30601030000022D03", NwdClusterMediaState.frame(0xC3, 1, 3, 0, 0, 2, 45))
    }

    @Test fun playingMusicAnnouncesTheSourceThenTrackAndTime() {
        val state = NwdClusterMediaState()
        assertEquals(listOf("2EC002061027", NwdClusterMediaState.frame(0xC3, 1, 1, 0, 0, 1, 23)),
            state.update(song, 83_000, 0))
        assertEquals("the same second is not repeated", emptyList<String>(), state.update(song, 83_400, 400))
        assertEquals(listOf(NwdClusterMediaState.frame(0xC3, 1, 1, 0, 0, 1, 24)), state.update(song, 84_000, 1_000))
    }

    @Test fun eachNewSongCountsOneTrackUp() {
        val state = NwdClusterMediaState()
        state.update(song, 0, 0)
        assertEquals(listOf(NwdClusterMediaState.frame(0xC3, 1, 2, 0, 0, 0, 0)),
            state.update(song.copy(title = "Two"), 0, 1_000))
    }

    @Test fun sourceIsRepeatedBecauseTheHeadUnitOverwritesIt() {
        val state = NwdClusterMediaState()
        state.update(song, 0, 0)
        assertEquals(listOf("2EC002061027", NwdClusterMediaState.frame(0xC3, 1, 1, 0, 0, 0, 10)),
            state.update(song, 10_000, 10_000))
    }

    @Test fun pausedIphoneSendsNothing() {
        val state = NwdClusterMediaState()
        assertEquals(emptyList<String>(), state.update(song.copy(playing = false), 5_000, 0))
        assertEquals("nothing was shown, so nothing is taken back", emptyList<String>(), state.clear())
    }

    @Test fun sessionEndGivesTheSourceLabelBack() {
        val state = NwdClusterMediaState()
        state.update(song, 0, 0)
        assertEquals(listOf("2EC0020C3001"), state.clear())
        assertEquals(emptyList<String>(), state.clear())
    }
}
