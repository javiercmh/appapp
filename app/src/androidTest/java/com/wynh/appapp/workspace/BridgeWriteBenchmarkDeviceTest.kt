package com.wynh.appapp.workspace

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.SubappRuntimeActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Opt-in measurement of bridge file writes; does nothing unless run with `-e bench true`:
 * `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.wynh.appapp.workspace.BridgeWriteBenchmarkDeviceTest -Pandroid.testInstrumentationRunnerArguments.bench=true`
 * Results are logged under the `BridgeBench` tag.
 */
@RunWith(AndroidJUnit4::class)
class BridgeWriteBenchmarkDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun report(line: String) { Log.i("BridgeBench", line) }

    private fun js(web: android.webkit.WebView, source: String, timeoutSeconds: Long = 10): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue("JavaScript evaluation timed out", latch.await(timeoutSeconds, TimeUnit.SECONDS))
        return result
    }

    private fun await(web: android.webkit.WebView, expression: String, timeoutMs: Long = 300_000): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val value = runCatching { js(web, expression, 60) }.getOrDefault("null")
            if (value != "null" && value != "false") return value
            SystemClock.sleep(250)
        }
        throw AssertionError("Timed out waiting for: $expression")
    }

    @Test fun measureBridgeWrites() {
        // The connected-test report counts an assumption failure as a failure, so an ordinary run returns here.
        if (InstrumentationRegistry.getArguments().getString("bench") != "true") { report("skipped: pass bench=true to measure"); return }
        val context = instrumentation.targetContext
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            File(record.workspaceDir, "index.html").writeText(PAGE)
            val intent = Intent(context, SubappRuntimeActivity::class.java).setData(Uri.parse("appapp://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: android.webkit.WebView
                scenario.onActivity { web = findWeb(it.findViewById(android.R.id.content))!! }
                await(web, "window.benchReady === true", 20_000)

                js(web, "window.benchResult = null; runIdle()")
                report("idle ${await(web, "window.benchResult")}")

                // Native steps of one write, without the JavaScript side.
                for (mb in listOf(1, 5, 15)) {
                    val text = "{\"v\":\"" + "abc \\\"d\\\" ".repeat(mb * 100_000) + "\"}"
                    val argsJson = com.google.gson.Gson().toJson(listOf("data/native.json", text))
                    fun ms(block: () -> Unit): Double { val s = System.nanoTime(); block(); return (System.nanoTime() - s) / 1e6 }
                    var bytes = ByteArray(0)
                    val parse = ms { com.wynh.appapp.bridge.TokenGatedBridge.parseArgs(arrayOf(com.wynh.appapp.bridge.ArgType.STRING, com.wynh.appapp.bridge.ArgType.STRING), argsJson) }
                    val encode = ms { bytes = text.toByteArray(Charsets.UTF_8) }
                    val quota = ms { WorkspaceFiles.usedBytes(record.workspaceDir) }
                    val write = ms { WorkspaceFiles.atomicWrite(File(record.workspaceDir, "data/native.json"), bytes) }
                    val reply = ms { com.wynh.appapp.bridge.TokenGatedBridge.success(text) }
                    report("native ${mb}MB argsJson=${argsJson.length} parseArgsMs=${"%.1f".format(parse)} encodeMs=${"%.1f".format(encode)} usedBytesMs=${"%.1f".format(quota)} atomicWriteMs=${"%.1f".format(write)} readReplyJsonMs=${"%.1f".format(reply)}")
                }
                File(record.workspaceDir, "data/native.json").delete()

                // Large files through the synchronous bridge call.
                for (mb in listOf(1, 5, 15)) {
                    js(web, "window.benchResult = null; runSize($mb)")
                    report("size ${mb}MB ${await(web, "window.benchResult")}")
                }

                // History snapshots with one large JSON file (they run on user actions, not on bridge writes).
                run {
                    val history = WorkspaceHistoryManager(context, null, record.directory)
                    val big = File(record.workspaceDir, "data/stories.json")
                    for (entries in listOf(5_000, 25_000, 75_000)) {
                    val payload = "[" + (0 until entries).joinToString(",") { "{\"id\":\"s$it\",\"text\":\"" + "palabra ".repeat(23) + "\"}" } + "]"
                    for (i in 1..6) {
                        big.writeText(payload.replaceFirst("s0", "s0-$i"))
                        val start = System.nanoTime()
                        val ok = runCatching { history.saveSnapshot(WorkspaceManager(context, workspaceDir = record.workspaceDir), "bench $i") != null }
                        val elapsed = (System.nanoTime() - start) / 1e6
                        report("snapshot #$i dataBytes=${big.length()} ok=${ok.getOrElse { it.javaClass.simpleName }} ms=${"%.0f".format(elapsed)} historyBytes=${File(record.directory, "history").walkTopDown().filter { it.isFile }.sumOf { it.length() } + File(record.directory, "workspace_history.json").length()} heapMax=${Runtime.getRuntime().maxMemory()}")
                    }
                    history.clearAllHistory()
                    }
                    big.delete()
                }

                // Quota check: native usedBytes alone, and a small bridge write, per file count.
                val quotaDir = File(record.workspaceDir, "data/q").apply { mkdirs() }
                var created = 0
                for (count in listOf(10, 100, 1000)) {
                    while (created < count) { File(quotaDir, "r$created.json").writeText("{\"v\":\"" + "x".repeat(2000) + "\"}"); created++ }
                    val samples = (1..21).map {
                        val start = System.nanoTime(); WorkspaceFiles.usedBytes(record.workspaceDir); (System.nanoTime() - start) / 1e6
                    }.sorted()
                    js(web, "window.benchResult = null; runSmall()")
                    report("quota files=$count usedBytesMedianMs=${"%.2f".format(samples[10])} bridge=${await(web, "window.benchResult")}")
                }
            }
        } finally {
            repository.delete(record.id)
        }
    }

    private fun findWeb(view: android.view.View): android.webkit.WebView? {
        if (view is android.webkit.WebView) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findWeb(view.getChildAt(i))?.let { return it }
        return null
    }

    private companion object {
        val PAGE = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><body><div id="spin" style="width:40px;height:40px;background:#08f"></div>
<script>
const S = window.AndroidStorage;
let seed = 1; const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
const WORDS = 'el la de que y en un ser se no haber por con su para como estar tener le lo todo pero más hacer o poder decir este ir otro ese casa perro noche camino libro'.split(' ');
const words = n => Array.from({length:n}, () => WORDS[Math.floor(rnd()*WORDS.length)]).join(' ');
function story(i){ return { id:'story-'+i, title:words(5), language:'es', level:'B1', createdAt:1760000000000+i, topic:words(3),
  chapters:Array.from({length:4},(_,c)=>({ id:'c'+c, title:words(3), paragraphs:Array.from({length:5},()=>words(40)),
    notes:Array.from({length:6},()=>({ word:words(1), meaning:words(4), forms:[words(1),words(1)], addedAt:1760000000000 })) })),
  readerPositions:{ main:{ chapter:1, paragraph:3, offset:120 } }, readingTime:Array.from({length:8},(_,k)=>({ at:1760000000000+k, ms:30000 })) }; }
function build(bytes){ const a=[]; let n=2; while(n<bytes){ const s=story(a.length); n+=JSON.stringify(s).length+1; a.push(s);} return a; }
const median = xs => xs.slice().sort((a,b)=>a-b)[Math.floor(xs.length/2)];
const frame = () => new Promise(r => requestAnimationFrame(r));
async function timedWithFrames(fn){
  const stamps=[]; let on=true; (function loop(t){ if(!on) return; stamps.push(t); requestAnimationFrame(loop); })(performance.now());
  await new Promise(r=>setTimeout(r,200));
  const t0=performance.now(); const value=fn(); const ms=performance.now()-t0;
  await new Promise(r=>setTimeout(r,300)); on=false;
  let maxGap=0, dropped=0; for(let i=1;i<stamps.length;i++){ const g=stamps[i]-stamps[i-1]; maxGap=Math.max(maxGap,g); dropped+=Math.max(0,Math.round(g/16.67)-1); }
  return { ms, maxGap, dropped, value, t0 };
}
window.runSize = async (mb) => {
  const data = build(mb*1000*1000); const text = JSON.stringify(data); const pretty = JSON.stringify(data,null,2).length;
  const r = { compactBytes:text.length, prettyBytes:pretty, write:[], gap:[], dropped:[], read:[], argStringify:[], asyncCall:[], asyncTotal:[], asyncGap:[], asyncDropped:[] };
  const hasAsync = typeof S.writeFileAsync === 'function';
  for (let i=0;i<3;i++){
    let t=performance.now(); JSON.stringify(['data/bench.json',text]); r.argStringify.push(performance.now()-t);
    const w = await timedWithFrames(() => S.writeFile('data/bench.json', text));
    if (w.value !== true) { r.error='write returned '+w.value; break; }
    r.write.push(w.ms); r.gap.push(w.maxGap); r.dropped.push(w.dropped);
    t=performance.now(); const back=S.readFile('data/bench.json'); r.read.push(performance.now()-t);
    if (back.length !== text.length) r.error='read mismatch';
    if (hasAsync) {
      let done = 0;
      const a = await timedWithFrames(() => S.writeFileAsync('data/bench2.json', text).then(v => { done = performance.now(); return v; }));
      if (await a.value !== true) { r.error='async write failed'; break; }
      r.asyncCall.push(a.ms); r.asyncTotal.push(done - a.t0); r.asyncGap.push(a.maxGap); r.asyncDropped.push(a.dropped);
    }
  }
  window.benchResult = JSON.stringify({ compactBytes:r.compactBytes, prettyBytes:r.prettyBytes, prettyOverhead:+(r.prettyBytes/r.compactBytes-1).toFixed(2),
    writeMs:+median(r.write).toFixed(1), maxFrameGapMs:+median(r.gap).toFixed(1), droppedFrames:median(r.dropped), readMs:+median(r.read).toFixed(1),
    argStringifyMs:+median(r.argStringify).toFixed(1),
    asyncCallMs: hasAsync ? +median(r.asyncCall).toFixed(1) : null, asyncResolvedMs: hasAsync ? +median(r.asyncTotal).toFixed(1) : null,
    asyncMaxFrameGapMs: hasAsync ? +median(r.asyncGap).toFixed(1) : null, asyncDroppedFrames: hasAsync ? median(r.asyncDropped) : null,
    error:r.error||null });
  S.deleteFile('data/bench.json'); if (hasAsync) S.deleteFile('data/bench2.json');
};
window.runIdle = async () => {
  const xs=[]; for(let i=0;i<3;i++){ const w = await timedWithFrames(() => true); xs.push(w.dropped); }
  window.benchResult = JSON.stringify({ droppedFramesNoWrite: median(xs) });
};
window.runSmall = async () => {
  const xs=[]; for(let i=0;i<21;i++){ const t=performance.now(); S.writeFile('data/small.json','{"at":'+Date.now()+'}'); xs.push(performance.now()-t); await frame(); }
  window.benchResult = JSON.stringify({ smallWriteMedianMs:+median(xs).toFixed(2) });
};
(function spin(t){ document.getElementById('spin').style.transform='rotate('+(t/5)+'deg)'; requestAnimationFrame(spin); })(0);
window.benchReady = true;
</script>"""
    }
}
