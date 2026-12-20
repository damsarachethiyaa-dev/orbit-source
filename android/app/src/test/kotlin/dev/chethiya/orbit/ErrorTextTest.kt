package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every common failure reads as one sentence that says what to do. */
class ErrorTextTest {

    private fun f(raw: String) = ErrorText.friendly(raw)

    @Test fun instagramAsksToSignIn() {
        val msg = f("ERROR: [Instagram] C2Q2ZbVPrIm: Instagram sent an empty media response. Check if this post is accessible in your browser without being logged-in.")
        assertTrue(msg, msg.startsWith("Instagram needs you to sign in"))
    }

    @Test fun plainServerAnswersAreExplained() {
        assertTrue(f("Server returned HTTP 404.").contains("doesn't exist"))
        assertTrue(f("Server returned HTTP 403.").contains("blocked"))
    }

    @Test fun redditAndVimeoAskToSignIn() {
        assertTrue(f("ERROR: [Reddit] abc: Account authentication is required").startsWith("Reddit needs you to sign in"))
        assertTrue(f("ERROR: [vimeo] 1: The web client only works when logged-in").startsWith("Vimeo needs you to sign in"))
    }

    @Test fun vimeoDrmAsksToSignIn() {
        val msg = f("WARNING: [vimeo] The extractor is attempting impersonation, but no impersonate target is available.\nERROR: This format is DRM protected; Try selecting another format")
        assertTrue(msg, msg.startsWith("Vimeo only allows this download when you're signed in"))
    }

    @Test fun videoProblems() {
        assertEquals("This video is unavailable. It may have been removed.", f("ERROR: [youtube] aaaaaaaaaaa: Video unavailable"))
        assertEquals("This video is private.", f("ERROR: [youtube] x: Private video. Sign in if you've been granted access to this video"))
        assertTrue(f("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users.").contains("age-restricted"))
        assertTrue(f("ERROR: [youtube] x: The uploader has not made this video available in your country").contains("your country"))
        assertTrue(f("ERROR: [youtube] x: This video is DRM protected").contains("DRM"))
    }

    @Test fun networkAndSiteProblems() {
        assertTrue(f("ERROR: Unable to download webpage: HTTP Error 404: Not Found (caused by <HTTPError 404: Not Found>)").contains("404"))
        assertTrue(f("ERROR: Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>").contains("connection"))
        assertTrue(f("ERROR: HTTP Error 429: Too Many Requests").contains("Wait a minute"))
        assertTrue(f("ERROR: Unsupported URL: https://example.com/").contains("can't download from this link"))
    }

    @Test fun unknownErrorsLoseTheirPrefixes() {
        assertEquals("Something odd happened", f("WARNING: x\nERROR: [generic] abc: Something odd happened; please report this issue on https://github.com/yt-dlp"))
        assertEquals("Couldn't open that link. Check it and try again.", f(""))
    }
}
