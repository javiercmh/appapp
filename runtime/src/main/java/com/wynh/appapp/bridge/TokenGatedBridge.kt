package com.wynh.appapp.bridge

import android.webkit.JavascriptInterface
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.security.SecureRandom

enum class ArgType { STRING, INT, BOOLEAN }

/** One JavaScript-callable method: its parameter types and the native call they are passed to. */
class BridgeMethod(vararg val params: ArgType, val invoke: (List<Any>) -> Any)

/**
 * The single raw object registered with `addJavascriptInterface`. Android injects it into every
 * frame, so it holds no capability of its own: each call must carry the per-WebView secret that
 * only the document-start shim of the subapp origin knows. Calls without it are rejected before
 * any argument is parsed or method is run.
 */
class TokenGatedBridge(
    private val token: String,
    private val methods: Map<String, BridgeMethod>,
    private val onLog: (String) -> Unit = {}
) {
    @Volatile private var rejectionLogged = false

    /** Returns `{"ok":true,"value":...}` or `{"ok":false,"error":"..."}`. */
    @JavascriptInterface
    fun call(token: String?, method: String?, argsJson: String?): String {
        if (!tokenMatches(this.token, token)) {
            if (!rejectionLogged) {
                rejectionLogged = true
                onLog("[Bridge Warning] Rejected a native bridge call from a frame without bridge access.")
            }
            return failure("Bridge access denied")
        }
        val target = method?.let(methods::get) ?: return failure("Method not found")
        val args = parseArgs(target.params, argsJson) ?: return failure("Invalid arguments for $method")
        return try {
            success(target.invoke(args))
        } catch (e: Exception) {
            onLog("[Bridge Error] $method failed: ${e.message}")
            failure("Java exception was raised during method invocation")
        }
    }

    /**
     * Fast path for methods whose parameters are all strings ([textMethods]). Arguments arrive as
     * plain strings and the result is tagged rather than JSON-encoded, so a large file body is not
     * stringified, escaped and parsed again on each side. [b] is null for one-parameter methods.
     * Returns `s<text>`, `t`, `f`, `j<json>` for other result types, or `e<error>`.
     */
    @JavascriptInterface
    fun callText(token: String?, method: String?, a: String?, b: String?): String {
        if (!tokenMatches(this.token, token)) {
            if (!rejectionLogged) {
                rejectionLogged = true
                onLog("[Bridge Warning] Rejected a native bridge call from a frame without bridge access.")
            }
            return "eBridge access denied"
        }
        val target = method?.let(methods::get)?.takeIf { isTextMethod(it) } ?: return "eMethod not found"
        val args = when (target.params.size) {
            1 -> if (a != null && b == null) listOf(a) else null
            2 -> if (a != null && b != null) listOf(a, b) else null
            else -> null
        } ?: return "eInvalid arguments for $method"
        return try {
            when (val value = target.invoke(args)) {
                is String -> "s$value"
                true -> "t"
                false -> "f"
                else -> "j" + gson.toJson(value)
            }
        } catch (e: Exception) {
            onLog("[Bridge Error] $method failed: ${e.message}")
            "eJava exception was raised during method invocation"
        }
    }

    companion object {
        /** Methods eligible for [callText]: one or two parameters, all strings. */
        fun isTextMethod(method: BridgeMethod): Boolean =
            method.params.size in 1..2 && method.params.all { it == ArgType.STRING }

        /** Name of the raw interface; the shim deletes it from `window` before page scripts run. */
        const val INTERFACE_NAME = "__app2NativeBridge"
        /**
         * Internal method, called once when a document starts and before any page script: binds the
         * bridge to the workspace generation when its argument (top frame) is true, and returns it.
         */
        const val DOCUMENT_GENERATION = "__documentGeneration"
        val PUBLIC_NAMES = listOf("AndroidStorage", "AndroidMemory", "AndroidNotification")

        private val gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
        private val random = SecureRandom()

        /** 256 random bits, hex encoded. */
        fun newToken(): String = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        fun tokenMatches(expected: String, supplied: String?): Boolean =
            supplied != null && MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())

        /** Converts a JSON argument array to [params], or null when the count or any type differs. */
        fun parseArgs(params: Array<out ArgType>, argsJson: String?): List<Any>? {
            val array = runCatching { JsonParser.parseString(argsJson ?: return null) as? JsonArray }.getOrNull()
                ?: return null
            if (array.size() != params.size) return null
            return params.mapIndexed { i, type -> coerce(type, array[i]) ?: return null }
        }

        /**
         * Strings also accept numbers and booleans (in their JSON text form); integers accept finite
         * numbers, truncated toward zero and saturated to the Int range like the former Java bridge.
         * Null, undefined, objects and arrays are rejected.
         */
        fun coerce(type: ArgType, value: JsonElement): Any? {
            val primitive = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
            return when (type) {
                ArgType.STRING -> primitive.asString
                ArgType.BOOLEAN -> if (primitive.isBoolean) primitive.asBoolean else null
                ArgType.INT -> if (!primitive.isNumber) null else primitive.asDouble.takeIf { it.isFinite() }?.let {
                    it.coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt()
                }
            }
        }

        fun success(value: Any): String = gson.toJson(mapOf("ok" to true, "value" to value))
        fun failure(error: String): String = gson.toJson(mapOf("ok" to false, "error" to error))

        /**
         * Script injected at document start into documents of the subapp origin only. It keeps the
         * token and raw object in a closure, removes the raw object from `window`, and recreates
         * the three historical synchronous objects with the same method names, arity checks and
         * return values.
         */
        fun shimScript(
            token: String,
            methods: Map<String, BridgeMethod>,
            asyncChannel: String? = null,
            fileMethods: Set<String> = emptySet()
        ): String {
            // Names starting with `_` are internal to the shim and absent from the public objects.
            val arity = gson.toJson(methods.filterKeys { !it.startsWith("_") }.mapValues { it.value.params.size })
            val text = gson.toJson(methods.filterValues(::isTextMethod).mapValues { true })
            val files = gson.toJson(fileMethods.filter { it in methods }.associateWith { true })
            val barrier = gson.toJson(methods.keys.firstOrNull { it == "__awaitAsyncWrites" })
            return """(function(){'use strict';
var raw=window.$INTERFACE_NAME,token=${gson.toJson(token)},stringify=JSON.stringify,parse=JSON.parse,slice=Array.prototype.slice;
try{delete window.$INTERFACE_NAME;}catch(e){}
if(!raw||typeof raw.call!=='function')return;
var arity=$arity,text=$text,files=$files,barrier=$barrier,fast=typeof raw.callText==='function',api={};
var doc=Math.random().toString(36).slice(2)+Date.now().toString(36),seq=0,pending=0,waiting={},gen=null;
Object.keys(arity).forEach(function(name){api[name]=function(){
if(arguments.length!==arity[name])throw new Error('Method not found');
if(pending>0&&barrier&&files[name]===true){try{raw.call(token,barrier,stringify([doc,seq]));}catch(e){}}
var a=arguments[0],b=arguments[1];
if(fast&&text[name]===true&&typeof a==='string'&&(arity[name]===1||typeof b==='string')){
var t=raw.callText(token,name,a,arity[name]===2?b:null),k=t.charAt(0);
if(k==='s')return t.slice(1);if(k==='t')return true;if(k==='f')return false;if(k==='j')return parse(t.slice(1));
throw new Error(t.slice(1));}
var r=parse(raw.call(token,name,stringify(slice.call(arguments))));
if(!r.ok)throw new Error(r.error);
return r.value;};});
var channelName=${gson.toJson(asyncChannel)},channel=null,encoder=typeof TextEncoder==='function'?new TextEncoder():null;
try{var g=parse(raw.call(token,'$DOCUMENT_GENERATION',stringify([window===window.top])));if(g.ok)gen=g.value;}catch(e){}
function asyncChannel(){
if(channel===null){channel=channelName&&encoder&&window[channelName]&&typeof window[channelName].postMessage==='function'?window[channelName]:false;
if(channel)channel.addEventListener('message',function(e){var m;try{m=parse(e.data);}catch(x){return;}
var r=m&&waiting[m.id];if(r){delete waiting[m.id];pending--;r(m.ok===true);}});}
return channel;}
if(typeof api.writeFile==='function')api.writeFileAsync=function(path,content){
if(arguments.length!==2)throw new Error('Method not found');
var c=asyncChannel();
if(!c||gen===null||typeof path!=='string'||typeof content!=='string'||content.length>${com.wynh.appapp.workspace.BridgeFileLimits.MAX_TEXT_BYTES}){
try{return Promise.resolve(api.writeFile(path,content));}catch(e){return Promise.reject(e);}}
var id='a'+(seq+1),head=encoder.encode(stringify({id:id,doc:doc,gen:gen,seq:seq+1,path:path})),body=encoder.encode(content),frame=new Uint8Array(4+head.length+body.length);
new DataView(frame.buffer).setUint32(0,head.length);frame.set(head,4);frame.set(body,4+head.length);
var p=new Promise(function(resolve){waiting[id]=resolve;});
try{c.postMessage(frame.buffer);}catch(e){delete waiting[id];return Promise.reject(e);}
seq++;pending++;return p;};
Object.freeze(api);
${gson.toJson(PUBLIC_NAMES)}.forEach(function(n){window[n]=api;});
})();"""
        }
    }
}
