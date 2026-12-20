package dev.chethiya.orbit

/**
 * Turns yt-dlp / network errors into one short sentence a person can act on.
 * Pure (no Android calls) so every wording is covered by unit tests.
 */
object ErrorText {

    private fun signIn(site: String) = "$site needs you to sign in. Go to Settings, then Site accounts, and sign in to $site."

    fun friendly(raw: String?): String {
        if (raw.isNullOrBlank()) return "Couldn't open that link. Check it and try again."
        val r = raw.lowercase()
        fun has(vararg s: String) = s.any { r.contains(it) }

        // Chinese sites
        if (has("wechat channels")) return "WeChat only plays Channels (视频号) videos inside WeChat, so they can't be downloaded from a link. " +
            "If WeChat lets you save the video, save it and share the file to \"Save to Orbit\". Article links (mp.weixin.qq.com) work."
        if (has("wechat article without video")) return "No video or photos found in this WeChat article."
        if (has("douyin") && has("fresh cookies", "cookies", "403", "login", "log in")) return "Douyin needs one visit first. Go to Settings, then Site accounts, open Douyin and wait for the page to load, then try again."

        // Sites that need an account
        if (has("reddit") || has("account authentication is required")) return signIn("Reddit")
        if (has("instagram") && has("empty media response", "login", "logged-in", "log in", "rate-limit", "locked behind")) return signIn("Instagram")
        if (has("facebook") && has("login", "logged-in", "log in", "cookies")) return signIn("Facebook")
        if (has("tiktok") && has("login", "log in", "logged-in")) return signIn("TikTok")
        if (has("web client only works when logged-in") || (has("vimeo") && has("logged-in", "login"))) return signIn("Vimeo")
        if (has("sign in to confirm your age", "age-restricted", "age restricted", "inappropriate for some users")) return "This video is age-restricted. Sign in to YouTube under Settings, then Site accounts."
        if (has("sign in to confirm you")) return "YouTube wants to confirm you're not a bot. Sign in to YouTube under Settings, then Site accounts, or try again later."

        // The video itself. Vimeo hands its free streams only to browser-like clients; without an account the
        // phone is left with DRM-locked copies, so signing in is the way through.
        if (has("drm protected", "drm-protected") && has("[vimeo]", "vimeo.com")) return "Vimeo only allows this download when you're signed in. Go to Settings, then Site accounts, and sign in to Vimeo."
        if (has("drm protected", "drm-protected")) return "This video is DRM protected, so it can't be downloaded."
        if (has("private video", "this video is private", "private account")) return "This video is private."
        if (has("video unavailable", "this video is unavailable", "has been removed", "no longer available", "account associated with this video has been terminated")) return "This video is unavailable. It may have been removed."
        if (has("not available in your country", "geo restricted", "geo-restricted", "blocked it in your country")) return "This video isn't available in your country."
        if (has("live event will begin", "premieres in", "this live event")) return "This live stream or premiere hasn't started yet."
        if (has("requested format is not available")) return "That quality isn't available for this video. Pick another one."
        if (has("no video formats found", "no video stream found")) return "No downloadable video found. The post might be private, restricted or need an account."

        // The site or the network
        if (has("http error 404", "returned http 404", "returned http 410", "404: not found")) return "That page doesn't exist (404). Check the link."
        if (has("http error 429", "returned http 429", "too many requests", "rate limit", "rate-limit")) return "The site is limiting downloads right now. Wait a minute and try again."
        if (has("http error 403", "returned http 403", "403: forbidden")) return "The site blocked this download (403). Try again later, or sign in under Settings, then Site accounts."
        if (has("http error 5", "returned http 5")) return "The site is having problems right now. Try again in a few minutes."
        if (has("unable to download webpage", "failed to resolve", "name or service not known", "no address associated", "network is unreachable",
                "timed out", "connection reset", "connection refused", "temporary failure in name resolution")) return "Couldn't reach the site. Check your connection and try again."
        if (has("is not a valid url", "unsupported url")) return "Orbit can't download from this link. Paste the link of a video, post or song."
        if (has("login", "sign in", "log in")) return "This post needs you to sign in, or it's from a private account."

        // Anything else: the last error line without yt-dlp's prefixes.
        var clean = raw.lines().lastOrNull { it.contains("ERROR:") } ?: raw.lines().lastOrNull { it.isNotBlank() } ?: raw
        clean = clean.replace(Regex("""^.*ERROR:\s*(\[[^\]]+\]\s*[^:]+:\s*)?"""), "").trim()
        clean = clean.substringBefore("; please report").substringBefore(" (caused by").trim()
        return clean.ifBlank { "Couldn't process that link. Check it and try again." }
    }
}
