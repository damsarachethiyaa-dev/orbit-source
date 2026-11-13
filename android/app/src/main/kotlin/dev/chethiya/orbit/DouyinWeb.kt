package dev.chethiya.orbit

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Douyin answers plain requests with an anti-bot check page. A hidden in-app browser passes that check like any
 * visitor would; once the page is loaded Orbit reads the post's details the page itself carries (title, author, every
 * quality, photo-post images). Nothing is sent anywhere except the Douyin page being opened.
 */
object DouyinWeb {
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    // Runs before Douyin's own scripts: keeps the player silent, and keeps a copy of a detail answer if the page asks.
    private const val HOOK = """
(function(){
  if (window.__orbitHook) return; window.__orbitHook = true;
  try { var op = HTMLMediaElement.prototype.play; HTMLMediaElement.prototype.play = function(){ this.muted = true; this.volume = 0; return op.apply(this, arguments); }; } catch(e){}
  var send = function(t){ try { if (t && t.indexOf('aweme_detail') >= 0) OrbitDouyin.detail(t); } catch(e){} };
  var of = window.fetch;
  if (of) window.fetch = function(){ var u = String(arguments[0] && arguments[0].url || arguments[0]);
    return of.apply(this, arguments).then(function(r){ if (u.indexOf('/aweme/detail') >= 0) { try { r.clone().text().then(send); } catch(e){} } return r; }); };
  var oo = XMLHttpRequest.prototype.open, os = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(m, u){ this.__u = String(u); return oo.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function(){ var x = this;
    if (x.__u && x.__u.indexOf('/aweme/detail') >= 0) x.addEventListener('load', function(){ try { send(x.responseText); } catch(e){} });
    return os.apply(this, arguments); };
})();"""

    // The post the page was built for (RENDER_DATA → app.videoDetail), plus the title and the player's address.
    private const val PEEK = """
(function(){ var d = '';
  try { var e = document.getElementById('RENDER_DATA');
    if (e) { var r = JSON.parse(decodeURIComponent(e.textContent)); var v = r && r.app && r.app.videoDetail; if (v && v.awemeId) d = JSON.stringify(v); } } catch(x){}
  var vid = document.querySelector('video'); var s = vid ? (vid.currentSrc || vid.src || '') : '';
  return JSON.stringify({ render: d, src: s, title: document.title || '' }); })()"""

    private class Bridge {
        @Volatile var detail: String? = null
        @JavascriptInterface fun detail(json: String) { if (detail == null) detail = json }
    }

    /** Opens [url] in a hidden browser and waits up to [timeoutMs]. Never call on the main thread. */
    @SuppressLint("SetJavaScriptEnabled")
    fun resolve(context: Context, url: String, expectedId: String?, timeoutMs: Long = 25000): OrbitEngine.CustomMediaInfo? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val main = Handler(Looper.getMainLooper())
        val bridge = Bridge()
        val done = CountDownLatch(1)
        var render: String? = null
        var peekSrc = ""; var peekTitle = ""
        var netSrc: String? = null
        var web: WebView? = null
        val start = System.currentTimeMillis()

        main.post {
            try {
                CookieManager.getInstance().setAcceptCookie(true)
                val w = WebView(context.applicationContext)
                web = w
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
                w.settings.apply {
                    javaScriptEnabled = true; domStorageEnabled = true; mediaPlaybackRequiresUserGesture = false
                    userAgentString = DESKTOP_UA; loadsImagesAutomatically = false; blockNetworkImage = true
                }
                w.addJavascriptInterface(bridge, "OrbitDouyin")
                val docStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                if (docStart) WebViewCompat.addDocumentStartJavaScript(w, HOOK, setOf("*"))
                w.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, u: String?, favicon: android.graphics.Bitmap?) { if (!docStart) view.evaluateJavascript(HOOK, null) }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val u = request.url.toString()
                        if (netSrc == null && isVideoRequest(u)) netSrc = u
                        return null
                    }
                }
                w.layout(0, 0, 1280, 800)
                w.loadUrl(url)
                // Check every half second until the page's data (or at least the player's file) shows up.
                val tick = object : Runnable {
                    override fun run() {
                        val elapsed = System.currentTimeMillis() - start
                        if (render != null || bridge.detail != null || elapsed > timeoutMs) { done.countDown(); return }
                        if ((isVideoRequest(peekSrc) || netSrc != null) && elapsed > 12000) { done.countDown(); return }
                        web?.evaluateJavascript(PEEK) { res ->
                            try {
                                val o = JSONObject(JSONObject("{\"v\":$res}").getString("v"))
                                peekSrc = o.optString("src"); peekTitle = o.optString("title")
                                val r = o.optString("render")
                                if (r.isNotBlank() && (expectedId == null || r.contains("\"awemeId\":\"$expectedId\""))) render = r
                            } catch (_: Exception) {}
                        }
                        main.postDelayed(this, 500)
                    }
                }
                main.postDelayed(tick, 800)
            } catch (e: Exception) {
                android.util.Log.w("OrbitDouyin", "browser failed", e); done.countDown()
            }
        }
        done.await(timeoutMs + 3000, TimeUnit.MILLISECONDS)
        main.post { try { web?.stopLoading(); web?.destroy() } catch (_: Exception) {} }

        android.util.Log.i("OrbitDouyin", "render=${render?.length ?: 0} detail=${bridge.detail?.length ?: 0} " +
            "player=${isVideoRequest(peekSrc)} net=${netSrc != null} in ${System.currentTimeMillis() - start} ms")
        render?.let { parseRenderDetail(it)?.let { info -> return info } }
        bridge.detail?.let { parseDetail(it)?.let { info -> return info } }
        val src = if (isVideoRequest(peekSrc)) peekSrc else netSrc
        if (src != null) {
            val title = peekTitle.substringBefore(" - 抖音").replace(Regex("\\s+"), " ").trim().ifBlank { "Douyin video" }.take(80)
            return OrbitEngine.CustomMediaInfo(title, "Douyin", "Douyin", 0, "", stripRange(src), emptyList(), "video")
        }
        return null
    }

    private fun first(o: JSONObject?): String =
        o?.optJSONArray("url_list")?.let { if (it.length() > 0) it.optString(0) else "" } ?: ""

    private fun abs(u: String): String = if (u.startsWith("//")) "https:$u" else u

    private fun cleanTitle(s: String) = s.replace(Regex("\\s+"), " ").trim().ifBlank { "Douyin video" }.take(80)

    /** First address in a list of strings or of {src}/{url} objects. */
    private fun firstOf(arr: JSONArray?): String {
        if (arr == null) return ""
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i)?.let { it.optString("src").ifBlank { it.optString("url") } } ?: arr.optString(i)
            if (s.isNotBlank() && !s.startsWith("{")) return abs(s)
        }
        return ""
    }

    /** The data a Douyin page is built from (RENDER_DATA → app.videoDetail, camelCase names). */
    fun parseRenderDetail(json: String): OrbitEngine.CustomMediaInfo? {
        val a = try { JSONObject(json) } catch (_: Exception) { return null }
        val title = cleanTitle(a.optString("desc").ifBlank { a.optString("itemTitle") })
        val author = a.optJSONObject("authorInfo")?.optString("nickname")?.ifBlank { null } ?: "Douyin"
        val video = a.optJSONObject("video")
        val cover = video?.let { v ->
            v.optString("originCover").takeIf { it.startsWith("http") || it.startsWith("//") }?.let(::abs)
                ?: firstOf(v.optJSONArray("originCoverUrlList")).ifBlank { firstOf(v.optJSONArray("coverUrlList")) }
        } ?: ""
        val images = a.optJSONArray("images")
        if (images != null && images.length() > 0) {
            val urls = (0 until images.length()).mapNotNull { i ->
                val im = images.optJSONObject(i) ?: return@mapNotNull null
                firstOf(im.optJSONArray("urlList")).ifBlank { firstOf(im.optJSONArray("url_list")) }.ifBlank { null }
            }
            if (urls.isNotEmpty()) return OrbitEngine.CustomMediaInfo(title, "Douyin", author, 0, urls.first(), urls.first(), urls, "image")
        }
        var best = ""; var bestScore = -1
        val rates = video?.optJSONArray("bitRateList")
        if (rates != null) for (i in 0 until rates.length()) {
            val r = rates.optJSONObject(i) ?: continue
            val src = firstOf(r.optJSONArray("playAddr"))
            if (src.isBlank()) continue
            val h265 = r.optInt("isH265", 0) == 1 || r.optString("isH265") == "true"
            val score = r.optInt("height", 0) * 10 + (if (h265) 0 else 5) + r.optInt("bitRate", 0) / 1_000_000
            if (score > bestScore) { bestScore = score; best = src }
        }
        val play = best.ifBlank { firstOf(video?.optJSONArray("playAddr")) }.ifBlank { abs(video?.optString("playApi") ?: "") }
        if (play.isBlank()) return null
        val d = video?.optInt("duration", 0) ?: 0
        return OrbitEngine.CustomMediaInfo(title, "Douyin", author, if (d > 1000) d / 1000 else d, cover, play, emptyList(), "video")
    }

    /** The detail API answer (snake_case names): the sharpest H.264 stream, or photos for a photo post. */
    fun parseDetail(json: String): OrbitEngine.CustomMediaInfo? {
        val a = try { JSONObject(json).optJSONObject("aweme_detail") } catch (_: Exception) { null } ?: return null
        val title = cleanTitle(a.optString("desc"))
        val author = a.optJSONObject("author")?.optString("nickname")?.ifBlank { null } ?: "Douyin"
        val video = a.optJSONObject("video")
        val cover = first(video?.optJSONObject("origin_cover")).ifBlank { first(video?.optJSONObject("cover")) }
        val images = a.optJSONArray("images")
        if (images != null && images.length() > 0) {
            // url_list is the clean photo; download_url_list carries the watermark
            val urls = (0 until images.length()).mapNotNull { first(images.optJSONObject(it)).ifBlank { null } }
            if (urls.isNotEmpty()) return OrbitEngine.CustomMediaInfo(title, "Douyin", author, 0, urls.first(), urls.first(), urls, "image")
        }
        var best: JSONObject? = null; var bestScore = -1
        val rates = video?.optJSONArray("bit_rate")
        if (rates != null) for (i in 0 until rates.length()) {
            val r = rates.optJSONObject(i) ?: continue
            val pa = r.optJSONObject("play_addr") ?: continue
            if (first(pa).isBlank()) continue
            val h = pa.optInt("height", 0).takeIf { it > 0 } ?: r.optInt("height", 0)
            val score = h * 10 + (if (r.optInt("is_h265", 0) == 0) 5 else 0) + (r.optInt("bit_rate", 0) / 1_000_000)
            if (score > bestScore) { bestScore = score; best = r }
        }
        val play = best?.let { first(it.optJSONObject("play_addr")) }
            ?: first(video?.optJSONObject("play_addr")).replace("/playwm/", "/play/")
        if (play.isBlank()) return null
        val ms = video?.optInt("duration", 0) ?: a.optInt("duration", 0)
        return OrbitEngine.CustomMediaInfo(title, "Douyin", author, if (ms > 1000) ms / 1000 else ms, cover, play, emptyList(), "video")
    }

    /** A Douyin video file request (the CDN hosts the player streams from). */
    fun isVideoRequest(u: String): Boolean {
        val host = try { java.net.URI(u).host?.lowercase() ?: "" } catch (_: Exception) { "" }
        val cdn = host.endsWith("douyinvod.com") || host.endsWith("zjcdn.com") || host.endsWith("bytecdn.cn") ||
            host.endsWith("douyincdn.com") || host.endsWith("amemv.com")
        return cdn && (u.contains("mime_type=video") || u.contains(".mp4") || u.contains("/video/tos/"))
    }

    /** Drops a byte-range part some players add, so the whole file downloads. */
    fun stripRange(u: String): String = u.replace(Regex("[?&]range=[^&]*"), "").replace("?&", "?")
}
