package com.wynh.appapp.parity

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.workspace.SubappRepository
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StarterParityDeviceTest : StarterRuntimeParity() {
    override val supportsUpdates = true

    override fun withStarter(block: (WebView) -> Unit) {
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            val intent = checkNotNull(context.runtimeHost).subappIntent(context, record.id)
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = checkNotNull(findWeb(it.findViewById(android.R.id.content))) }
                block(web)
            }
        } finally {
            repository.delete(record.id)
        }
    }

    private fun findWeb(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWeb(view.getChildAt(it)) }
        else -> null
    }
}
