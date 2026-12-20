package dev.chethiya.orbit

/**
 * Short names for notifications and cards. Posts often use a whole caption full of #tags as their title;
 * the full title stays in the library, this is only what is shown where space is small.
 * The page has the same rules in app.js (shortTitle). Pure, covered by unit tests.
 */
object ShortText {
    private val link = Regex("""https?://\S+""")
    private val tag = Regex("""(?<![\p{L}\p{N}&])#(?=[\p{N}_]*\p{L})[\p{L}\p{M}\p{N}_]+""")
    private val mention = Regex("""(?<![\p{L}\p{N}])@[\p{L}\p{N}_.]+""")
    private val count = Regex("""\s*\(\d+ Photos\)$""")
    private val spaces = Regex("""\s+""")
    private val edges = charArrayOf(' ', '-', '–', '—', '|', '·', ',', ':', ';', '.', '…')

    /** "Night drive #fyp #cars" → "Night drive"; a title made only of tags → its first two tags' words. */
    fun title(raw: String?, max: Int = 36, fallback: String = "Download"): String {
        val base = raw.orEmpty().replace(count, "").replace(link, " ")
        val words = tidy(base.replace(tag, " ").replace(mention, " "))
        if (words.any { it.isLetterOrDigit() }) return clip(words, max)
        val tags = tag.findAll(base).take(2).joinToString(" ") { it.value.drop(1) }
        if (tags.isNotBlank()) return clip(tags, max)
        return clip(tidy(base).ifBlank { fallback }, max)
    }

    /** One short line for an error; the full sentence stays available when the notification is opened up. */
    fun error(message: String): String {
        Regex("""^(.+?) needs you to sign in""").find(message)?.let { return "Sign in to ${it.groupValues[1]} first" }
        val m = message.lowercase()
        return when {
            "check your connection" in m -> "No connection to the site"
            "age-restricted" in m -> "Age-restricted, sign in to YouTube"
            "not a bot" in m -> "YouTube wants you to sign in"
            "vimeo only allows" in m -> "Sign in to Vimeo first"
            "wechat only plays" in m -> "Channels videos only play in WeChat"
            "douyin needs one visit" in m -> "Open Douyin once in Site accounts"
            "site blocked" in m -> "The site blocked this download"
            else -> clip(message.substringBefore(". ").trim().trimEnd('.'), 48)
        }
    }

    private fun tidy(s: String) = s.replace(spaces, " ").trim().trim(*edges)

    /** Cuts at a word where possible and never in the middle of an emoji. */
    private fun clip(s: String, max: Int): String {
        if (s.codePointCount(0, s.length) <= max) return s
        val cut = s.substring(0, s.offsetByCodePoints(0, max - 1))
        val space = cut.lastIndexOf(' ')
        return (if (space >= cut.length * 0.6) cut.substring(0, space) else cut).trimEnd(*edges) + "…"
    }
}
