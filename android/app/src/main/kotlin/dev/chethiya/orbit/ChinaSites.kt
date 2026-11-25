package dev.chethiya.orbit

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Douyin (the Chinese TikTok) and WeChat article videos.
 *
 * The parsing is pure (no Android calls) so unit tests can run it on saved page data. The network part only
 * reads the same public pages a browser would; nothing is sent anywhere except the link being downloaded.
 */
object ChinaSites {
    private const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1"
    private const val WECHAT_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7 Pro Build/TQ3A.230901.001) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Version/4.0 Chrome/116.0.0.0 Mobile Safari/537.36 MicroMessenger/8.0.43.2460(0x28002B3F) Process/tools WeChat/arm64 Weixin NetType/WIFI Language/en ABI/arm64"

    fun isDouyin(url: String): Boolean {
        val host = hostOf(url)
        return host == "douyin.com" || host.endsWith(".douyin.com") || host == "iesdouyin.com" || host.endsWith(".iesdouyin.com")
    }

    fun isWeChatArticle(url: String): Boolean = hostOf(url) == "mp.weixin.qq.com"

    /** WeChat Channels and chat videos have no public page, so Orbit can only explain that. */
    fun isWeChatChannels(url: String): Boolean {
        val host = hostOf(url)
        return host == "channels.weixin.qq.com" || (host == "weixin.qq.com" && url.contains("/sph/")) || host == "support.weixin.qq.com"
    }

    private fun hostOf(url: String): String =
        try { URL(url).host.lowercase().removePrefix("www.") } catch (_: Exception) { "" }

    // ---------------------------------------------------------------- Douyin

    /** The numeric id in a full Douyin link: /video/ID, /note/ID, /slides/ID or ?modal_id=ID. */
    fun douyinId(url: String): String? =
        Regex("""/(?:video|note|slides)/(\d{8,})""").find(url)?.groupValues?.get(1)
            ?: Regex("""[?&]modal_id=(\d{8,})""").find(url)?.groupValues?.get(1)

    /** Reads the share page's embedded data (`window._ROUTER_DATA = {...}`) of a Douyin video or photo post. */
    fun parseDouyinSharePage(html: String): OrbitEngine.CustomMediaInfo? {
        val raw = Regex("""_ROUTER_DATA\s*=\s*(\{.*?\})\s*</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?: return null
        val loader = try { JSONObject(raw).optJSONObject("loaderData") } catch (_: Exception) { null } ?: return null
        val keys = loader.keys()
        while (keys.hasNext()) {
            val page = loader.optJSONObject(keys.next()) ?: continue
            val item = page.optJSONObject("videoInfoRes")?.optJSONArray("item_list")?.optJSONObject(0) ?: continue
            return douyinItem(item)
        }
        return null
    }

    private fun firstUrl(o: JSONObject?): String =
        o?.optJSONArray("url_list")?.let { if (it.length() > 0) it.optString(0) else "" } ?: ""

    private fun douyinItem(item: JSONObject): OrbitEngine.CustomMediaInfo? {
        val title = item.optString("desc").replace(Regex("\\s+"), " ").trim().ifBlank { "Douyin video" }.take(80)
        val uploader = item.optJSONObject("author")?.optString("nickname")?.ifBlank { null } ?: "Douyin"
        val video = item.optJSONObject("video")
        val cover = firstUrl(video?.optJSONObject("origin_cover")).ifBlank { firstUrl(video?.optJSONObject("cover")) }

        val images = item.optJSONArray("images")
        if (images != null && images.length() > 0) {
            val urls = (0 until images.length()).mapNotNull { firstUrl(images.optJSONObject(it)).ifBlank { null } }
            if (urls.isNotEmpty()) {
                return OrbitEngine.CustomMediaInfo(title, "Douyin", uploader, 0, urls.first(), urls.first(), urls, "image")
            }
        }
        // "playwm" is the copy with the Douyin watermark; "play" is the clean one.
        val play = firstUrl(video?.optJSONObject("play_addr")).replace("/playwm/", "/play/")
        if (play.isBlank()) return null
        val ms = video?.optInt("duration", 0) ?: 0
        return OrbitEngine.CustomMediaInfo(title, "Douyin", uploader, if (ms > 1000) ms / 1000 else ms, cover, play, emptyList(), "video")
    }

    fun resolveDouyin(rawUrl: String): OrbitEngine.CustomMediaInfo? {
        val clean = OrbitEngine.extractUrl(rawUrl) ?: rawUrl
        if (!isDouyin(clean)) return null
        var id = douyinId(clean)
        var isNote = clean.contains("/note/") || clean.contains("/slides/")
        try {
            // Short links (v.douyin.com/xxxx) redirect to the full page that holds the video id.
            if (id == null) {
                var cur = clean
                for (i in 0..5) {
                    val c = open(cur, MOBILE_UA)
                    val code = c.responseCode
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (code in 300..399 && !loc.isNullOrBlank()) {
                        cur = URL(URL(cur), loc).toString()
                        id = douyinId(cur)
                        if (cur.contains("/note/") || cur.contains("/slides/")) isNote = true
                        if (id != null) break
                    } else break
                }
            }
            if (id != null) {
                val page = if (isNote) "note" else "video"
                val html = get("https://www.iesdouyin.com/share/$page/$id/", MOBILE_UA)
                parseDouyinSharePage(html)?.let { return it }
            }
        } catch (_: Exception) {}
        // Douyin now hides the data from plain requests, so open the page in a hidden in-app browser instead.
        val ctx = OrbitEngine.appContext ?: return null
        val page = if (id != null) "https://www.douyin.com/jingxuan?modal_id=$id" else clean
        return try { DouyinWeb.resolve(ctx, page, id) } catch (_: Throwable) { null }
    }

    // ---------------------------------------------------------------- WeChat articles

    /** Video ids ("wxv_...") that a WeChat article embeds. */
    fun wechatVideoIds(html: String): List<String> =
        Regex("""\bvid(?:=|["']?\s*[:=]\s*["'])(wxv_[0-9A-Za-z_\-]+)""").findAll(html).map { it.groupValues[1] }.distinct().toList()

    fun wechatTitle(html: String): String {
        val og = Regex("""<meta\s+property="og:title"\s+content="([^"]*)"""").find(html)?.groupValues?.get(1)
        val js = Regex("""var\s+msg_title\s*=\s*'([^']*)'""").find(html)?.groupValues?.get(1)
        val t = (og ?: js ?: "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").trim()
        return t.ifBlank { "WeChat video" }.take(80)
    }

    /** Picks the sharpest stream from the player's reply. */
    fun parseWeChatPlay(json: String): Triple<String, Int, Int>? {
        val root = try { JSONObject(json) } catch (_: Exception) { return null }
        val infos: JSONArray = root.optJSONArray("url_info") ?: return null
        var best: JSONObject? = null
        for (i in 0 until infos.length()) {
            val o = infos.optJSONObject(i) ?: continue
            if (o.optString("url").isBlank()) continue
            if (best == null || o.optInt("height") > best.optInt("height") ||
                (o.optInt("height") == best.optInt("height") && o.optLong("filesize") > best.optLong("filesize"))) best = o
        }
        val b = best ?: return null
        val seconds = root.optJSONObject("video_info")?.optInt("duration_ms", 0)?.div(1000) ?: root.optInt("duration_ms", 0) / 1000
        return Triple(b.optString("url").replace("&amp;", "&"), b.optInt("height"), seconds)
    }

    /** Page addresses are written as JavaScript text: `\x26amp;` stands for `&`. Without decoding, the link is refused. */
    fun decodeJsUrl(s: String): String =
        s.replace("\\x26", "&").replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    /** The sharpest video file listed in an article page (`height: '1080' ... url: 'http://mpvideo.qpic.cn/...'`). */
    fun wechatPageVideo(html: String): String? {
        val pairs = Regex("""height:\s*'(\d+)'[^}]{0,400}?url:\s*\(?'(https?://mpvideo\.qpic\.cn/[^']+)'""").findAll(html)
            .map { it.groupValues[1].toInt() to decodeJsUrl(it.groupValues[2]) }.toList()
        pairs.maxByOrNull { it.first }?.let { return it.second }
        return Regex("""https?://mpvideo\.qpic\.cn/[^"'\s<]+""").find(html)?.value?.let(::decodeJsUrl)
    }

    /**
     * Full-size address of a WeChat picture. Pages show `.../640?wx_fmt=webp` (a 640 px wide preview); `/0` is the
     * original upload (e.g. 2338x1082 instead of 1080x500), in its own format (JPEG, PNG or animated GIF).
     */
    fun wechatFullImage(raw: String): String? {
        val u = decodeJsUrl(raw).replace("&amp;", "&").trim().let { if (it.startsWith("//")) "https:$it" else it }
        val m = Regex("""^https?://mmbiz\.qpic\.cn/([a-z_]+)/([^/?#]+)""").find(u) ?: return null
        val kind = m.groupValues[1]
        val fmt = when {
            kind.endsWith("_gif") -> "gif"
            kind.endsWith("_png") -> "png"
            else -> "jpeg"
        }
        return "https://mmbiz.qpic.cn/$kind/${m.groupValues[2]}/0?wx_fmt=$fmt"
    }

    /**
     * Every picture of a WeChat article at full size, in page order. Photo posts (图片消息, item_show_type 8) list
     * them in `picture_page_info_list`; normal articles have them in the body (`data-src`). Covers of other
     * articles that also appear on the page are left out.
     */
    fun wechatImages(html: String): List<String> {
        val showType = Regex("""item_show_type\s*[:=]\s*'?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val raw = if (showType == 8) {
            Regex("""cdn_url\s*:\s*'([^']+)'\s*,\s*width""").findAll(html).map { it.groupValues[1] }.toList()
        } else {
            val start = html.indexOf("id=\"js_content\"").takeIf { it >= 0 } ?: 0
            val endCandidates = listOf("id=\"js_pc_qr_code\"", "id=\"js_tags\"", "id=\"content_bottom_area\"")
                .map { html.indexOf(it, start) }.filter { it > start }
            val body = html.substring(start, endCandidates.minOrNull() ?: html.length)
            Regex("""data-src="([^"]+)"""").findAll(body).map { it.groupValues[1] }.toList()
        }
        val seen = LinkedHashSet<String>()
        for (r in raw) wechatFullImage(r)?.let { seen += it }
        return seen.toList()
    }

    fun resolveWeChat(rawUrl: String): OrbitEngine.CustomMediaInfo? {
        val clean = OrbitEngine.extractUrl(rawUrl) ?: rawUrl
        if (!isWeChatArticle(clean)) return null
        try {
            val html = get(clean, WECHAT_UA)
            val title = wechatTitle(html)
            val cover = Regex("""<meta\s+property="og:image"\s+content="([^"]*)"""").find(html)?.groupValues?.get(1)?.replace("&amp;", "&") ?: ""
            val author = Regex("""var\s+nickname\s*=\s*(?:htmlDecode\()?["']([^"']*)["']""").find(html)?.groupValues?.get(1)?.ifBlank { null } ?: "WeChat"
            for (vid in wechatVideoIds(html)) {
                val api = "https://mp.weixin.qq.com/mp/videoplayer?action=get_mp_video_play_url&preview=0&vid=" +
                    URLEncoder.encode(vid, "UTF-8") + "&x5=0&f=json"
                val play = parseWeChatPlay(get(api, WECHAT_UA, referer = clean)) ?: continue
                return OrbitEngine.CustomMediaInfo(title, "WeChat", author, play.third, cover, play.first, emptyList(), "video")
            }
            // Most articles put the file addresses (one per quality) straight into the page.
            wechatPageVideo(html)?.let {
                return OrbitEngine.CustomMediaInfo(title, "WeChat", author, 0, cover, it, emptyList(), "video")
            }
            // No video: the article's pictures, all at full size.
            val images = wechatImages(html)
            if (images.isNotEmpty()) {
                return OrbitEngine.CustomMediaInfo(title, "WeChat", author, 0, images.first(), images.first(), images, "image")
            }
        } catch (_: Exception) {}
        return null
    }

    // ---------------------------------------------------------------- HTTP

    private fun open(url: String, ua: String, referer: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("User-Agent", ua)
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            if (referer != null) setRequestProperty("Referer", referer)
        }

    private fun get(url: String, ua: String, referer: String? = null): String {
        var cur = url
        for (i in 0..5) {
            val c = open(cur, ua, referer)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location"); c.disconnect()
                if (loc.isNullOrBlank()) break
                cur = URL(URL(cur), loc).toString(); continue
            }
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.also { c.disconnect() }
        }
        throw java.io.IOException("Too many redirects")
    }
}
