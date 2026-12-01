package com.shilapi.xcertplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NwdSubwooferTest {
    private fun bytes(text: String) = text.toByteArray(Charsets.US_ASCII)
    private fun NwdSubwooferLines.feed(text: String) = feed(bytes(text), text.length)

    @Test fun commandMatchesTheDspAppsSubSlider() {
        // Captured on the car: Sub slider down, up and back sent F0 06 0D 08 00 00 01 {00, 0F, 07}.
        assertArrayEquals(byteArrayOf(0, 1, 0), NwdSubwooferLines.command(0, 0))
        assertArrayEquals(byteArrayOf(0, 1, 15), NwdSubwooferLines.command(0, 15))
        assertArrayEquals(byteArrayOf(0, 1, 7), NwdSubwooferLines.command(0, 7))
        assertArrayEquals(byteArrayOf(2, 1, 15), NwdSubwooferLines.command(2, 99))
    }

    @Test fun onlySubLinesInRangeCount() {
        assertEquals(7, NwdSubwooferLines.parse("@SUB 7"))
        assertEquals(15, NwdSubwooferLines.parse("  @SUB 15 "))
        assertEquals(0, NwdSubwooferLines.parse("@SUB 0"))
        assertNull(NwdSubwooferLines.parse("@SUB 16"))
        assertNull(NwdSubwooferLines.parse("@SUB -1"))
        assertNull(NwdSubwooferLines.parse("@SUB"))
        assertNull(NwdSubwooferLines.parse("@SUBX 3"))
        assertNull(NwdSubwooferLines.parse("  12345 [eq] slc=1 peak=-20.0dB"))
    }

    @Test fun linesSplitAcrossReadsAmongLogOutput() {
        val lines = NwdSubwooferLines()
        assertEquals(emptyList<Int>(), lines.feed("  1050 [eq] slc=1 bands: 1 2 3\r\n@SU"))
        assertEquals(listOf(3), lines.feed("B 3\r\n"))
        assertEquals(listOf(12, 0), lines.feed("@SUB 12\n  2100 [uhv] event 9\n@SUB 0\n@SUB 5"))
        assertEquals(listOf(5), lines.feed("\n"))
    }

    @Test fun onlyTheGivenLengthIsRead() {
        val lines = NwdSubwooferLines()
        val buffer = bytes("@SUB 4\n@SUB 9\n")
        assertEquals(listOf(4), lines.feed(buffer, 7))
    }

    @Test fun anOverlongLineIsDroppedUpToItsEnd() {
        val lines = NwdSubwooferLines()
        val noise = "x".repeat(400) + "@SUB 6\n@SUB 8\n"
        assertEquals(listOf(8), lines.feed(noise))
    }
}
