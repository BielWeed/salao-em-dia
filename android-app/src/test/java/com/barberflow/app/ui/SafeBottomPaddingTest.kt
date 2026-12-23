package com.barberflow.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SafeBottomPaddingTest {
    @Test
    fun `dialog window reaching the screen bottom gets the navigation bar height as padding`() {
        // Owner's phone: dialog drawn down to the screen bottom (2400 px), gesture bar 63 px.
        assertEquals(63, bottomOverlapPx(barBottomOnScreen = 2400, hostBottomOnScreen = 2400, hostNavigationInset = 63))
    }

    @Test
    fun `dialog window that already stops above the navigation bar gets no extra padding`() {
        // Emulator: the dialog window ends where the gesture bar starts.
        assertEquals(0, bottomOverlapPx(barBottomOnScreen = 2094, hostBottomOnScreen = 2220, hostNavigationInset = 126))
    }

    @Test
    fun `bar above the safe area never produces negative padding`() {
        assertEquals(0, bottomOverlapPx(barBottomOnScreen = 1500, hostBottomOnScreen = 2220, hostNavigationInset = 126))
    }

    @Test
    fun `overlap never exceeds the host navigation bar height`() {
        assertEquals(63, bottomOverlapPx(barBottomOnScreen = 2600, hostBottomOnScreen = 2400, hostNavigationInset = 63))
    }
}
