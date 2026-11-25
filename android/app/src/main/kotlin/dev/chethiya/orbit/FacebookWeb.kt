package dev.chethiya.orbit

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Facebook photos at full quality.
 *
 * Facebook now answers plain requests (and its own link-preview bot) with an empty login shell, so the old og:image
 * route finds nothing. A post also only shows smaller copies (e.g. 810x540); the full photo (up to 2048 px, the largest
 * Facebook keeps) appears only in the photo viewer. So a hidden in-app browser opens the link, goes into the viewer and
 * reads the photo there, stepping through every photo of a multi-photo post. Facebook's signed addresses can't be
 * resized, so the viewer's image is used exactly as it is. If the user signed in to Facebook in Orbit, that login is
 * used too, so friends-only photos work. Nothing is sent anywhere except Facebook itself.
 */
object FacebookWeb {
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val MAX_PHOTOS = 40

    fun isFacebook(url: String): Boolean {
        val host = try { java.net.URI(url).host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("web.") ?: "" } catch (_: Exception) { "" }
        return host == "facebook.com" || host.endsWith(".facebook.com") || host == "fb.com" || host == "fb.me"
    }

    /** Links that are clearly photos or posts (not videos/reels, which the video downloader handles). */
    fun isPhotoOrPostUrl(url: String): Boolean {
        if (!isFacebook(url)) return false
        val u = url.lowercase()
        if (u.contains("/videos/") || u.contains("/reel/") || u.contains("/watch") || u.contains("/live/")) return false
        return u.contains("/photo") || u.contains("fbid=") || u.contains("/posts/") || u.contains("/share/p/") ||
            u.contains("/permalink") || u.contains("story_fbid") || u.contains("/media/set")
    }

    /** Photo id of a viewer page (`fbid=...`), or of a picture file name as a fallback. */
    fun photoId(href: String, src: String): String =
        Regex("""[?&]fbid=(\d+)""").find(href)?.groupValues?.get(1)
            ?: Regex("""/\d+_(\d+)_\d+_[no]\.""").find(src)?.groupValues?.get(1)
            ?: src.substringBefore("?")

    /** A viewer opened from a multi-photo post (set=pcb. / gm.) is stepped through; an album (set=a.) is not. */
    fun isPostSet(href: String): Boolean = href.contains("set=pcb.") || href.contains("set=gm.") || href.contains("set=g.")

    private const val PEEK = """
(function(){
  function big(img){ return img && img.src && img.src.indexOf('http') === 0 && img.naturalWidth > 0; }
  var vc = Array.prototype.slice.call(document.images).filter(function(i){ return i.getAttribute('data-visualcompletion') === 'media-vc-image' && big(i); })[0];
  var main = document.querySelector('[role="main"]') || document.body;
  var art = main.querySelector('[role="article"]') || main;
  var seen = {}, photos = [];
  Array.prototype.slice.call(art.querySelectorAll('a[href*="/photo"]')).forEach(function(a){
    var h = a.href; if (h.indexOf('fbid=') < 0 && h.indexOf('/photos/') < 0) return;
    var k = (h.match(/fbid=(\d+)/) || h.match(/\/photos\/[^\/]+\/(\d+)/) || [h])[1] || h;
    if (!seen[k]) { seen[k] = 1; photos.push(h); }
  });
  var largest = null;
  Array.prototype.slice.call(main.querySelectorAll('img')).forEach(function(i){
    if (big(i) && i.src.indexOf('fbcdn') > 0 && i.naturalWidth >= 400 && (!largest || i.naturalWidth * i.naturalHeight > largest.naturalWidth * largest.naturalHeight)) largest = i;
  });
  var msg = document.querySelector('[data-ad-preview="message"], [data-ad-comet-preview="message"]');
  return JSON.stringify({
    href: location.href,
    vc: vc ? vc.src : '', vcw: vc ? vc.naturalWidth : 0,
    photos: photos.slice(0, 40),
    largest: largest ? largest.src : '',
    video: !!main.querySelector('video'),
    text: (msg ? msg.innerText : '').replace(/\s+/g, ' ').trim().slice(0, 120)
  });
})()"""

    // Next photo in the viewer: its button (English label) or the right-arrow key, which works in every language.
    private const val NEXT = """
(function(){
  var b = document.querySelector('[aria-label="Next photo"], [aria-label="Next"]');
  if (b) { b.click(); return 'button'; }
  var e = { key: 'ArrowRight', code: 'ArrowRight', keyCode: 39, which: 39, bubbles: true };
  document.dispatchEvent(new KeyboardEvent('keydown', e)); document.dispatchEvent(new KeyboardEvent('keyup', e));
  return 'key';
})()"""

    /** Opens [url] in a hidden browser and returns its photos (all at full size), or null. Never call on the main thread. */
    @SuppressLint("SetJavaScriptEnabled")
    fun resolve(context: Context, url: String, timeoutMs: Long = 60000): OrbitEngine.CustomMediaInfo? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val start = System.currentTimeMillis()
        val main = Handler(Looper.getMainLooper())
        val done = CountDownLatch(1)
        val photos = LinkedHashMap<String, String>()
        var firstId: String? = null
        var title = ""
        var largest = ""
        var openedViewer = false
        var stepping = false
        var lastNew = start
        var isVideo = false
        var web: WebView? = null

        main.post {
            try {
                CookieManager.getInstance().setAcceptCookie(true)
                val w = WebView(context.applicationContext)
                web = w
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
                w.settings.apply {
                    javaScriptEnabled = true; domStorageEnabled = true
                    userAgentString = DESKTOP_UA; mediaPlaybackRequiresUserGesture = true
                }
                w.webViewClient = WebViewClient()
                w.layout(0, 0, 1600, 1000)
                w.loadUrl(url.replace("://m.facebook.com", "://www.facebook.com").replace("://web.facebook.com", "://www.facebook.com"))
                val tick = object : Runnable {
                    override fun run() {
                        if (done.count == 0L) return // finished: stop checking
                        val now = System.currentTimeMillis()
                        if (now - start > timeoutMs || photos.size >= MAX_PHOTOS) { done.countDown(); return }
                        web?.evaluateJavascript(PEEK) { res ->
                            if (done.count == 0L) return@evaluateJavascript
                            val o = try { JSONObject(JSONObject("{\"v\":$res}").getString("v")) } catch (_: Exception) { null } ?: return@evaluateJavascript
                            val href = o.optString("href")
                            val vc = o.optString("vc")
                            if (title.isBlank()) title = o.optString("text")
                            if (o.optString("largest").isNotBlank()) largest = o.optString("largest")
                            if (vc.isNotBlank()) {
                                val id = photoId(href, vc)
                                if (firstId == null) { firstId = id; stepping = isPostSet(href) }
                                if (!photos.containsKey(id)) {
                                    photos[id] = vc
                                    lastNew = System.currentTimeMillis()
                                    if (!stepping) { done.countDown(); return@evaluateJavascript }
                                    web?.evaluateJavascript(NEXT, null)
                                } else if (stepping && id == firstId && photos.size > 1) {
                                    done.countDown() // back at the first photo: every photo collected
                                } else if (System.currentTimeMillis() - lastNew > 7000) {
                                    done.countDown() // the viewer stopped moving: last photo
                                } else if (System.currentTimeMillis() - lastNew > 3500) {
                                    web?.evaluateJavascript(NEXT, null) // nudge again in case the first press was missed
                                }
                                return@evaluateJavascript
                            }
                            val list = o.optJSONArray("photos")
                            val elapsed = System.currentTimeMillis() - start
                            if (!openedViewer && list != null && list.length() > 0 && elapsed > 3000) {
                                openedViewer = true
                                lastNew = System.currentTimeMillis()
                                web?.loadUrl(list.optString(0))
                            } else if (!openedViewer && o.optBoolean("video") && elapsed > 6000) {
                                isVideo = true; done.countDown() // a video post: the video downloader handles it
                            } else if (!openedViewer && elapsed > 15000) {
                                done.countDown() // no viewer to open: use the largest picture on the page, if any
                            }
                        }
                        main.postDelayed(this, 600)
                    }
                }
                main.postDelayed(tick, 1500)
            } catch (e: Exception) {
                android.util.Log.w("OrbitFacebook", "browser failed", e); done.countDown()
            }
        }
        done.await(timeoutMs + 3000, TimeUnit.MILLISECONDS)
        main.post { try { web?.stopLoading(); web?.destroy() } catch (_: Exception) {} }

        val urls = photos.values.toList().ifEmpty { if (!isVideo && largest.isNotBlank()) listOf(largest) else emptyList() }
        android.util.Log.i("OrbitFacebook", "photos=${photos.size} fallback=${photos.isEmpty() && urls.isNotEmpty()} video=$isVideo in ${System.currentTimeMillis() - start} ms")
        if (urls.isEmpty()) return null
        val name = title.ifBlank { if (urls.size > 1) "Facebook photos" else "Facebook photo" }.take(80)
        return OrbitEngine.CustomMediaInfo(name, "Facebook", "Facebook", 0, urls.first(), urls.first(), urls, "image")
    }
}
