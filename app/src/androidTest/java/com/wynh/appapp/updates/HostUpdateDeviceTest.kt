package com.wynh.appapp.updates

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.R
import com.wynh.appapp.SubappLibraryActivity
import com.wynh.appapp.updates.HostUpdateController.State
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** The App² update sheet with a fake GitHub; Android's installer is intercepted and never opens. */
@RunWith(AndroidJUnit4::class)
class HostUpdateDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val body = ByteArray(300_000) { it.toByte() }
    private val sha = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private val release = VersionUpdateChecker.Release("999.0", "https://example.invalid", tag = "v999.0", notes = "## Section\n- Item",
        apk = VersionUpdateChecker.Apk("https://github.com/javiercmh/appapp/releases/download/v999.0/AppApp-999.0.apk", body.size.toLong(), sha))

    private class Response(url: URL, private val stream: () -> InputStream) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = stream()
    }
    /** Serves half of the file, then waits for [gate]. */
    private fun gated(gate: CountDownLatch) = object : InputStream() {
        private val source = body.inputStream()
        private var served = 0
        override fun read() = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (served >= body.size / 2) gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return source.read(b, off, len).also { if (it > 0) served += it }
        }
    }
    private fun view(id: Int): View? {
        var found: View? = null
        instrumentation.runOnMainSync { found = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { it.findViewById(id) } }
        return found
    }
    private fun shown(id: Int) = view(id)?.isShown == true
    private fun click(id: Int) { val target = view(id)!!; instrumentation.runOnMainSync { target.performClick() } }
    private fun await(what: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 15_000
        while (!condition()) { check(SystemClock.uptimeMillis() < until) { "Timed out: $what" }; SystemClock.sleep(30) }
    }

    @Test fun downloadCanBeCancelledRetriedAndContinuesToTheInstaller() {
        val directory = File(instrumentation.targetContext.cacheDir, "host-update").apply { deleteRecursively() }
        val stream = AtomicReference<() -> InputStream> { throw java.io.IOException("offline") }
        val apkIntents = IntentFilter(Intent.ACTION_VIEW, "application/vnd.android.package-archive").apply { addDataScheme("content") }
        val installer = Instrumentation.ActivityMonitor(apkIntents, Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        instrumentation.addMonitor(installer)
        val scenario = ActivityScenario.launch(SubappLibraryActivity::class.java)
        try {
            lateinit var controller: HostUpdateController
            scenario.onActivity {
                controller = ViewModelProvider(it)[HostUpdateController::class.java]
                controller.downloader = HostUpdateDownloader(directory) { url -> Response(url) { stream.get()() } }
                controller.validate = { true }
                it.reviewHostUpdate(release)
            }
            await("sheet") { shown(R.id.host_update_action) }
            assertFalse(shown(R.id.host_update_progress_group))

            click(R.id.host_update_action)
            await("failure shown") { shown(R.id.host_update_error) }

            val cancelled = CountDownLatch(1)
            stream.set { gated(cancelled) }
            click(R.id.host_update_action)
            await("progress shown") { shown(R.id.host_update_progress_group) && (controller.state.value as? State.Downloading)?.bytes ?: 0 > 0 }
            assertFalse(shown(R.id.host_update_error))
            click(R.id.host_update_cancel)
            await("cancelled") { shown(R.id.host_update_action) && !shown(R.id.host_update_progress_group) }
            cancelled.countDown()
            await("nothing kept") { directory.list().orEmpty().isEmpty() }
            assertEquals(State.Idle, controller.state.value)

            // Closing the sheet does not stop a download, and does not open the installer by itself.
            val finishing = CountDownLatch(1)
            stream.set { gated(finishing) }
            click(R.id.host_update_action)
            await("downloading") { shown(R.id.host_update_progress_group) }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("sheet closed") { view(R.id.host_update_action) == null }
            finishing.countDown()
            await("ready") { controller.state.value is State.Ready }
            assertEquals(0, installer.hits)
            assertArrayEquals(body, (controller.state.value as State.Ready).apk.readBytes())

            scenario.onActivity { it.reviewHostUpdate(release) }
            await("sheet again") { shown(R.id.host_update_action) }
            click(R.id.host_update_action)
            await("installer opened") { installer.hits == 1 }

            // Finishing while the sheet is in front continues to the installer.
            directory.deleteRecursively()
            stream.set { body.inputStream() }
            click(R.id.host_update_action)
            await("installer opened after download") { installer.hits == 2 }
        } finally {
            instrumentation.removeMonitor(installer)
            scenario.close()
            directory.deleteRecursively()
        }
    }

    @Test fun aWrongFileIsNotOffered() {
        val directory = File(instrumentation.targetContext.cacheDir, "host-update").apply { deleteRecursively() }
        val scenario = ActivityScenario.launch(SubappLibraryActivity::class.java)
        try {
            lateinit var controller: HostUpdateController
            scenario.onActivity {
                controller = ViewModelProvider(it)[HostUpdateController::class.java]
                controller.downloader = HostUpdateDownloader(directory) { url -> Response(url) { body.inputStream() } }
                it.reviewHostUpdate(release)
                controller.download()
            }
            await("refused") { controller.state.value is State.Failed }
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally { scenario.close(); directory.deleteRecursively() }
    }
}
