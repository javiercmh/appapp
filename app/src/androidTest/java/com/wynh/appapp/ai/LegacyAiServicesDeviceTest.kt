package com.wynh.appapp.ai

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.ai.auth.EncryptedApiKeyStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Shared AI services from before 1.17.0 move once into one subapp's own storage. */
@RunWith(AndroidJUnit4::class)
class LegacyAiServicesDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = "legacy-move-test"
    private val manager get() = (context.applicationContext as AppAiApplication).ai

    private fun legacyKey() = EncryptedApiKeyStore(context)
    private fun targetKey(appId: String = id) = EncryptedApiKeyStore(
        context, "appapp.ai.$appId.openrouter.v1", "ai/$appId/openrouter-key.enc", "OpenRouter key",
        "AppApp OpenRouter key v1:$appId".toByteArray(Charsets.UTF_8)
    )

    @After fun cleanUp() {
        legacyKey().reset()
        context.deleteSharedPreferences("appapp_ai")
        manager.deleteApp(id)
        manager.deleteApp("$id-2")
    }

    @Test fun sharedServicesMoveIntoTheAppAndLeaveNoSharedCopy() {
        legacyKey().write("sk-or-legacy")
        context.getSharedPreferences("appapp_ai", Context.MODE_PRIVATE).edit()
            .putString("exposure", "openrouter").putBoolean("openrouter_allow_paid", true).commit()
        assertTrue(LegacyAiServices.present(context))

        assertTrue(LegacyAiServices.moveTo(context, id))

        assertEquals("sk-or-legacy", targetKey().read())
        val prefs = context.getSharedPreferences("appapp_ai_$id", Context.MODE_PRIVATE)
        assertEquals("openrouter", prefs.getString("exposure", null))
        assertTrue(prefs.getBoolean("openrouter_allow_paid", false))
        assertNull(legacyKey().read())
        assertFalse(LegacyAiServices.present(context))
    }

    @Test fun anAppWithItsOwnServicesKeepsThemAndTheSharedCopyStays() {
        targetKey("$id-2").write("sk-or-own")
        legacyKey().write("sk-or-legacy")

        assertFalse(LegacyAiServices.moveTo(context, "$id-2"))

        assertEquals("sk-or-own", targetKey("$id-2").read())
        assertEquals("sk-or-legacy", legacyKey().read())
    }
}
