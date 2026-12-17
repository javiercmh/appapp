package com.wynh.chimera

import org.junit.Assert.assertEquals
import org.junit.Test

class ChimeraConfigTest {
    private fun entry(value: String?) = ChimeraConfig.parse(
        """{"appId":"a","subappUuid":"u","name":"n","version":"1","commit":"c"${value?.let { ""","settingsEntry":"$it"""" } ?: ""}}"""
    ).settingsEntry

    @Test fun oldGearValuesMeanThePageDrawsSettings() {
        for (value in listOf(null, "integrated", "menu", "button")) assertEquals("integrated", entry(value))
        assertEquals("none", entry("none"))
    }
}
