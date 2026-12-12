package com.wynh.appapp.workspace

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.SubappRuntimeActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** File calls through the real token-gated shim, in a disposable starter subapp. */
@RunWith(AndroidJUnit4::class)
class BridgeFilesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun js(web: android.webkit.WebView, source: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue("JavaScript evaluation timed out", latch.await(20, TimeUnit.SECONDS))
        return result
    }

    private fun await(description: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) { if (condition()) return; SystemClock.sleep(100) }
        throw AssertionError("Timed out: $description")
    }

    private fun withPage(block: (web: android.webkit.WebView, workspace: File) -> Unit) {
        val context = instrumentation.targetContext
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            File(record.workspaceDir, "index.html").writeText("<!doctype html><title>files</title><script>window.ready=true</script>")
            val intent = Intent(context, SubappRuntimeActivity::class.java).setData(Uri.parse("appapp://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: android.webkit.WebView
                scenario.onActivity { web = findWeb(it.findViewById(android.R.id.content))!! }
                await("page ready") { js(web, "window.ready === true && !!window.AndroidStorage") == "true" }
                block(web, record.workspaceDir)
            }
        } finally {
            repository.delete(record.id)
        }
    }

    /** The first script of a page reloaded after a replacement can run before onPageStarted is delivered. */
    @Test fun aReloadedPageReadsFilesFromItsFirstScriptAfterAReplacement() = withPage { web, workspace ->
        // The title reports the result: a JavaScript evaluation can lose its callback to the reload.
        File(workspace, "index.html").writeText("<!doctype html><script>var first=AndroidStorage.readFile('data/round.json');" +
            "document.title=performance.timeOrigin+'|'+first+'|'+AndroidStorage.writeFile('data/echo.json',first);</script>")
        fun title(): String { var value = ""; instrumentation.runOnMainSync { value = web.title.orEmpty() }; return value }
        val failures = (1..40).mapNotNull { round ->
            val before = title()
            WorkspaceOperations.run(workspace) { File(workspace, "data").mkdirs(); File(workspace, "data/round.json").writeText("round $round") }
            instrumentation.runOnMainSync { web.reload() }
            await("round $round") { title().let { it != before && it.count { c -> c == '|' } == 2 } }
            title().substringAfter('|').takeIf { it != "round $round|true" }?.let { "round $round: $it" }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun textCallsKeepTheirResultsCoercionAndErrors() = withPage { web, workspace ->
        val text = "{\"q\":\"\\\"quoted\\\" \\\\ back\",\"u\":\"é 😀 \\u2028\"}"
        assertEquals("true", js(web, "AndroidStorage.writeFile('data/a.json', ${org.json.JSONObject.quote(text)})"))
        assertEquals(text, File(workspace, "data/a.json").readText())
        assertEquals("true", js(web, "AndroidStorage.readFile('data/a.json') === ${org.json.JSONObject.quote(text)}"))
        assertEquals("true", js(web, "AndroidStorage.fileExists('data/a.json')"))
        // Numbers are still accepted as text, as before; null and objects still throw.
        assertEquals("true", js(web, "AndroidStorage.writeFile('data/n.json', 12)"))
        assertEquals("12", File(workspace, "data/n.json").readText())
        assertEquals("\"threw\"", js(web, "(function(){try{AndroidStorage.writeFile('data/x.json', null);return 'no'}catch(e){return 'threw'}})()"))
        assertEquals("\"threw\"", js(web, "(function(){try{AndroidStorage.readFile();return 'no'}catch(e){return 'threw'}})()"))
        assertEquals("\"\"", js(web, "AndroidStorage.readFile('data/missing.json')"))
        assertEquals("false", js(web, "AndroidStorage.writeFile('../escape.json', 'x')"))
        assertEquals("true", js(web, "JSON.parse(AndroidStorage.listFiles()).some(f => f.name === 'data/a.json')"))
    }

    @Test fun asynchronousWritesResolveAndStayOrderedWithSynchronousCalls() = withPage { web, workspace ->
        js(web, """window.out = null; (async () => {
            const big = 'x'.repeat(3000000);
            const p1 = AndroidStorage.writeFileAsync('data/order.json', big);
            const seen = AndroidStorage.readFile('data/order.json').length;   // waits for p1
            const p2 = AndroidStorage.writeFileAsync('data/order.json', 'second');
            AndroidStorage.writeFile('data/order.json', 'third');             // waits for p2
            const results = await Promise.all([p1, p2]);
            const bad = await AndroidStorage.writeFileAsync('../escape.json', 'x');
            window.out = JSON.stringify({ seen, results, bad, final: AndroidStorage.readFile('data/order.json') });
        })();""")
        await("async writes settled") { js(web, "window.out") != "null" }
        val out = org.json.JSONObject(org.json.JSONTokener(js(web, "window.out")).nextValue() as String)
        assertEquals(3_000_000, out.getInt("seen"))
        assertEquals("[true,true]", out.getJSONArray("results").toString())
        assertFalse(out.getBoolean("bad"))
        assertEquals("third", out.getString("final"))
        assertEquals("third", File(workspace, "data/order.json").readText())
    }

    @Test fun asynchronousWritesResolveInASameOriginFrame() = withPage { web, workspace ->
        File(workspace, "frame.html").writeText("""<!doctype html><script>
            AndroidStorage.writeFileAsync('data/frame.json', '{"from":"frame"}').then(ok => { parent.frameResult = ok; });
            </script>""")
        js(web, "window.frameResult = null; const f = document.createElement('iframe'); f.src = 'frame.html'; document.body.appendChild(f);")
        await("frame write resolved") { js(web, "window.frameResult") == "true" }
        assertEquals("{\"from\":\"frame\"}", File(workspace, "data/frame.json").readText())
    }

    @Test fun appendFileAddsBoundedLines() = withPage { web, workspace ->
        assertEquals("true", js(web, "AndroidStorage.appendFile('data/events.jsonl', '{\"t\":1}', 4096)"))
        assertEquals("true", js(web, "AndroidStorage.appendFile('data/events.jsonl', '{\"t\":2}', 4096)"))
        assertEquals("{\"t\":1}\n{\"t\":2}\n", File(workspace, "data/events.jsonl").readText())
        assertEquals("true", js(web, "(function(){for(let i=0;i<500;i++) if(!AndroidStorage.appendFile('data/events.jsonl', JSON.stringify({i, pad:'y'.repeat(30)}), 4096)) return false; return true})()"))
        val lines = File(workspace, "data/events.jsonl").readLines()
        assertTrue(File(workspace, "data/events.jsonl").length() <= 4096)
        assertEquals("{\"i\":499,\"pad\":\"${"y".repeat(30)}\"}", lines.last())
        lines.forEach { org.json.JSONObject(it) }
    }

    @Test fun refusalReasonsReachAppLogButRoutineWritesDoNot() = withPage { web, workspace ->
        assertEquals("true", js(web, "AndroidStorage.writeFile('data/ok.json', '{}')"))
        assertEquals("false", js(web, "AndroidStorage.writeFile('bad\\\\path.json', '{}')"))
        val log = File(workspace, "app.log")
        await("refusal logged") { log.isFile && log.readText().contains("[Storage Error] Refused write") }
        assertFalse(log.readText().contains("[Storage] Wrote"))
    }

    @Test fun aQueuedWriteFromBeforeAReplacementCannotLandAfterTheReload() = withPage { web, workspace ->
        val held = CountDownLatch(1)
        com.wynh.appapp.bridge.AsyncWriteQueue.forWorkspace(workspace).submit(1) { held.await(20, TimeUnit.SECONDS) }
        try {
            js(web, "void AndroidStorage.writeFileAsync('data/late.json', 'old page')")
            SystemClock.sleep(500) // the message is received and queued behind the held task
            WorkspaceOperations.run(workspace) { File(workspace, "index.html").writeText("<!doctype html><script>window.reloaded=true</script>") }
            instrumentation.runOnMainSync { web.reload() }
            await("page reloaded") { js(web, "window.reloaded === true") == "true" }
        } finally { held.countDown() }
        assertEquals("\"\"", js(web, "AndroidStorage.readFile('data/late.json')"))
        js(web, "window.ok = null; AndroidStorage.writeFileAsync('data/new.json', 'new page').then(v => window.ok = v); 0")
        await("the new page can write") { js(web, "window.ok") == "true" }
        assertFalse(File(workspace, "data/late.json").exists())
    }

    private fun findWeb(view: android.view.View): android.webkit.WebView? {
        if (view is android.webkit.WebView) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findWeb(view.getChildAt(i))?.let { return it }
        return null
    }
}
