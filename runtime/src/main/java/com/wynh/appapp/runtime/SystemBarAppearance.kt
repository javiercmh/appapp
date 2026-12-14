package com.wynh.appapp.runtime

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Keeps Android's edge-to-edge status and navigation bar icon contrast aligned with the active
 * subapp page. Detects light vs. dark appearance from standard web signals in priority order:
 * 1. `<meta name="theme-color">` (respecting any `media` attribute),
 * 2. computed `color-scheme` on `document.documentElement`,
 * 3. non-transparent computed `background-color` on `body` or `documentElement`,
 * defaulting to dark (light icons) when none of these indicate a light surface.
 */
object SystemBarAppearance {
    const val CHANNEL_NAME = "__app2SystemBars"

    fun parseMessage(data: String?): Boolean? = when (data) {
        "light" -> true
        "dark" -> false
        else -> null
    }

    /**
     * Installs an origin-restricted listener and document-start observer on [web]. Must run
     * before the first load. Returns false when the WebView lacks the required features.
     */
    fun install(web: WebView, origin: String, onLightChanged: (Boolean) -> Unit): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return false
        }
        val expectedOrigin = origin.trimEnd('/')
        WebViewCompat.addWebMessageListener(web, CHANNEL_NAME, setOf(expectedOrigin)) { _, message, source, isMainFrame, _ ->
            if (!isMainFrame || source.toString().trimEnd('/') != expectedOrigin) return@addWebMessageListener
            val light = parseMessage(message.data) ?: return@addWebMessageListener
            onLightChanged(light)
        }
        WebViewCompat.addDocumentStartJavaScript(web, observerScript(), setOf(expectedOrigin))
        return true
    }

    fun observerScript(): String = """(function(){'use strict';
if(window!==window.top)return;
var ch=window.$CHANNEL_NAME;
try{delete window.$CHANNEL_NAME;}catch(e){}
if(!ch||typeof ch.postMessage!=='function')return;
var last=null,scheduled=false;
function parseColor(v){
if(!v)return null;
var s=String(v).trim();
if(!s||s==='transparent')return null;
var m=/^#([0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8})$/i.exec(s);
if(m){
var h=m[1];
if(h.length<=4){
var a=h.length===4?parseInt(h[3]+h[3],16)/255:1;
return a>0?[parseInt(h[0]+h[0],16),parseInt(h[1]+h[1],16),parseInt(h[2]+h[2],16)]:null;}
var a2=h.length===8?parseInt(h.slice(6,8),16)/255:1;
return a2>0?[parseInt(h.slice(0,2),16),parseInt(h.slice(2,4),16),parseInt(h.slice(4,6),16)]:null;}
m=/^rgba?\(\s*([\d.]+)\s*[,\s]\s*([\d.]+)\s*[,\s]\s*([\d.]+)(?:\s*[,\/]\s*([\d.]+%?))?\s*\)$/i.exec(s);
if(m){
var al=1;
if(m[4]!==undefined)al=m[4].charAt(m[4].length-1)==='%'?parseFloat(m[4])/100:parseFloat(m[4]);
return al>0?[parseFloat(m[1]),parseFloat(m[2]),parseFloat(m[3])]:null;}
return null;}
function isLightRgb(c){return(0.299*c[0]+0.587*c[1]+0.114*c[2])>=128;}
function fromMeta(){
var metas=document.querySelectorAll('meta[name="theme-color" i]');
for(var i=0;i<metas.length;i++){
var media=metas[i].getAttribute('media');
if(media&&(!window.matchMedia||!window.matchMedia(media).matches))continue;
var rgb=parseColor(metas[i].getAttribute('content'));
if(rgb)return isLightRgb(rgb);}
return null;}
function fromScheme(){
var root=document.documentElement;
if(!root||typeof getComputedStyle!=='function')return null;
var cs=(getComputedStyle(root).colorScheme||'').toLowerCase();
var l=/\blight\b/.test(cs),d=/\bdark\b/.test(cs);
if(l&&!d)return true;
if(d&&!l)return false;
if(l&&d&&window.matchMedia)return window.matchMedia('(prefers-color-scheme: light)').matches;
return null;}
function fromBg(){
if(typeof getComputedStyle!=='function')return null;
var els=[document.body,document.documentElement];
for(var i=0;i<els.length;i++){
if(!els[i])continue;
var rgb=parseColor(getComputedStyle(els[i]).backgroundColor);
if(rgb)return isLightRgb(rgb);}
return null;}
function detect(){
var v=fromMeta();if(v!==null)return v;
v=fromScheme();if(v!==null)return v;
v=fromBg();if(v!==null)return v;
return false;}
function report(){
scheduled=false;
var light=detect();
if(light===last)return;
last=light;
try{ch.postMessage(light?'light':'dark');}catch(e){}}
function schedule(){
if(scheduled)return;
scheduled=true;
if(typeof requestAnimationFrame==='function')requestAnimationFrame(report);
else setTimeout(report,0);}
function observe(){
schedule();
if(typeof MutationObserver==='function'){
var mo=new MutationObserver(schedule);
if(document.documentElement)mo.observe(document.documentElement,{attributes:true});
if(document.head)mo.observe(document.head,{childList:true,subtree:true,attributes:true,attributeFilter:['content','media','name']});
if(document.body)mo.observe(document.body,{attributes:true});}
if(window.matchMedia){
var mq=window.matchMedia('(prefers-color-scheme: light)');
if(mq.addEventListener)mq.addEventListener('change',schedule);
else if(mq.addListener)mq.addListener(schedule);}}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',observe,{once:true});
else observe();
window.addEventListener('load',schedule);
})();"""
}
