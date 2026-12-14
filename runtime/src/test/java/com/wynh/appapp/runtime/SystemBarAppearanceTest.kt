package com.wynh.appapp.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemBarAppearanceTest {
    @Test fun `parseMessage accepts only light and dark`() {
        assertEquals(true, SystemBarAppearance.parseMessage("light"))
        assertEquals(false, SystemBarAppearance.parseMessage("dark"))
        assertNull(SystemBarAppearance.parseMessage(""))
        assertNull(SystemBarAppearance.parseMessage("LIGHT"))
        assertNull(SystemBarAppearance.parseMessage("system"))
        assertNull(SystemBarAppearance.parseMessage(null))
    }

    @Test fun `observerScript hides the internal channel global and checks top frame`() {
        val script = SystemBarAppearance.observerScript()
        assertTrue(script.contains("window!==window.top"))
        assertTrue(script.contains("delete window.${SystemBarAppearance.CHANNEL_NAME}"))
        assertTrue(script.contains("meta[name=\"theme-color\" i]"))
        assertTrue(script.contains("colorScheme"))
    }
}
