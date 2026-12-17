package com.wynh.chimera.parity

import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wynh.appapp.parity.StarterRuntimeParity
import com.wynh.chimera.BuildConfig
import com.wynh.chimera.ChimeraMainActivity
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StarterParityDeviceTest : StarterRuntimeParity() {
    override val supportsUpdates = BuildConfig.FLAVOR == "github"

    override fun withStarter(block: (WebView) -> Unit) {
        ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { web = checkNotNull(it.webView) }
            block(web)
        }
    }
}
