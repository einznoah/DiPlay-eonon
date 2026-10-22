package com.shilapi.xcertplay

import com.shilapi.xcertplay.NwdCarPlayLink.WIRED
import com.shilapi.xcertplay.NwdCarPlayLink.WIRELESS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NwdCarPlayHandoffTest {
    @Test fun aWirelessSessionReportsCarPlayConnectedOnce() {
        assertEquals(NwdCarPlaySignal(connected = true, link = WIRELESS), nwdCarPlaySignal(true, WIRELESS, null))
        assertNull("the head unit already knows", nwdCarPlaySignal(true, WIRELESS, WIRELESS))
    }

    @Test fun theEndOfTheSessionGivesBluetoothBack() {
        val signal = nwdCarPlaySignal(true, null, WIRELESS)
        assertEquals(NwdCarPlaySignal(connected = false, link = WIRELESS), signal)
        assertEquals("DISCONNECT", signal!!.status)
    }

    @Test fun withoutTheSettingNothingIsSentAndAnEarlierReportIsUndone() {
        assertNull(nwdCarPlaySignal(false, WIRELESS, null))
        assertEquals(NwdCarPlaySignal(connected = false, link = WIRED), nwdCarPlaySignal(false, WIRED, WIRED))
    }

    @Test fun aChangedTransportIsReportedWithItsOwnMode() {
        val signal = nwdCarPlaySignal(true, WIRED, WIRELESS)
        assertEquals(NwdCarPlaySignal(connected = true, link = WIRED), signal)
        assertEquals("carplay_wired", signal!!.link.phoneMode)
    }

    @Test fun storedKeysRoundTrip() {
        NwdCarPlayLink.entries.forEach { assertEquals(it, NwdCarPlayLink.fromKey(it.key)) }
        assertNull(NwdCarPlayLink.fromKey(null))
        assertNull(NwdCarPlayLink.fromKey("bluetooth"))
    }
}
