package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Douyin and WeChat readers, run on saved page data in the shape the real pages use. */
class ChinaSitesTest {

    private fun sharePage(item: String) =
        """<html><script>window._ROUTER_DATA = {"loaderData":{"video_layout":null,"video_(id)/page":{"videoInfoRes":{"status_code":0,"item_list":[$item]}}},"errors":null}</script></html>"""

    @Test fun recognisesHosts() {
        assertTrue(ChinaSites.isDouyin("https://v.douyin.com/iRNBho6u/"))
        assertTrue(ChinaSites.isDouyin("https://www.douyin.com/video/7338111238586403081"))
        assertFalse(ChinaSites.isDouyin("https://notdouyin.com/video/1"))
        assertTrue(ChinaSites.isWeChatArticle("https://mp.weixin.qq.com/s/abcDEF"))
        assertTrue(ChinaSites.isWeChatChannels("https://channels.weixin.qq.com/web/pages/feed?eid=1"))
        assertFalse(ChinaSites.isWeChatChannels("https://mp.weixin.qq.com/s/abc"))
    }

    @Test fun findsDouyinId() {
        assertEquals("7338111238586403081", ChinaSites.douyinId("https://www.douyin.com/video/7338111238586403081?previous_page=app_code_link"))
        assertEquals("7338111238586403081", ChinaSites.douyinId("https://www.iesdouyin.com/share/video/7338111238586403081/?region=CN"))
        assertEquals("7338111238586403081", ChinaSites.douyinId("https://www.douyin.com/user/self?modal_id=7338111238586403081"))
        assertEquals("7338111238586403081", ChinaSites.douyinId("https://www.douyin.com/note/7338111238586403081"))
        assertNull(ChinaSites.douyinId("https://v.douyin.com/iRNBho6u/"))
    }

    @Test fun readsDouyinVideoWithoutWatermark() {
        val html = sharePage("""{"desc":"  hello   world #tag ","author":{"nickname":"Lin"},"video":{"duration":15200,
            "cover":{"url_list":["https://p3.douyinpic.com/c.jpeg"]},
            "play_addr":{"url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0200&ratio=720p&line=0"]}}}""")
        val info = ChinaSites.parseDouyinSharePage(html)
        assertNotNull(info)
        info!!
        assertEquals("video", info.mediaType)
        assertEquals("Douyin", info.site)
        assertEquals("Lin", info.uploader)
        assertEquals("hello world #tag", info.title)
        assertEquals(15, info.duration)
        assertEquals("https://aweme.snssdk.com/aweme/v1/play/?video_id=v0200&ratio=720p&line=0", info.directVideoUrl)
        assertEquals("https://p3.douyinpic.com/c.jpeg", info.thumbnail)
    }

    @Test fun readsDouyinPhotoPost() {
        val html = sharePage("""{"desc":"photos","author":{"nickname":"A"},"video":{"play_addr":{"url_list":["https://x/playwm/?a=1"]}},
            "images":[{"url_list":["https://p/1.jpeg"]},{"url_list":["https://p/2.jpeg"]}]}""")
        val info = ChinaSites.parseDouyinSharePage(html)!!
        assertEquals("image", info.mediaType)
        assertEquals(listOf("https://p/1.jpeg", "https://p/2.jpeg"), info.imageUrls)
    }

    @Test fun unavailableDouyinPageGivesNothing() {
        assertNull(ChinaSites.parseDouyinSharePage("""<script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":{"ua":"x"}}}</script>"""))
        assertNull(ChinaSites.parseDouyinSharePage("<html>nothing here</html>"))
    }

    @Test fun findsWeChatVideoIdsAndTitle() {
        val html = """<meta property="og:title" content="Cats &amp; dogs"/>
            <iframe src="https://mp.weixin.qq.com/mp/readtemplate?t=pages/video_player_tmpl&auto=0&vid=wxv_1234567890abc"></iframe>
            <script>var x = { vid: 'wxv_1234567890abc' , other: "wxv_zzz" }; mpvid="wxv_Q-9_z"</script>"""
        assertEquals("Cats & dogs", ChinaSites.wechatTitle(html))
        assertEquals(listOf("wxv_1234567890abc"), ChinaSites.wechatVideoIds(html))
        assertEquals(emptyList<String>(), ChinaSites.wechatVideoIds("<p>no video</p>"))
        assertEquals("WeChat video", ChinaSites.wechatTitle("<p>x</p>"))
    }

    @Test fun picksSharpestWeChatStream() {
        val json = """{"url_info":[{"url":"https://a/360.mp4","height":360,"filesize":1},
            {"url":"https://a/720.mp4?x=1&amp;y=2","height":720,"filesize":5},{"url":"https://a/720b.mp4","height":720,"filesize":9}],
            "video_info":{"duration_ms":42000}}"""
        val (url, h, secs) = ChinaSites.parseWeChatPlay(json)!!
        assertEquals("https://a/720b.mp4", url)
        assertEquals(720, h)
        assertEquals(42, secs)
        assertNull(ChinaSites.parseWeChatPlay("""{"url_info":[]}"""))
        assertNull(ChinaSites.parseWeChatPlay("not json"))
    }

    @Test fun friendlyChineseSiteErrors() {
        assertTrue(ErrorText.friendly("WeChat Channels link").contains("only plays Channels"))
        assertTrue(ErrorText.friendly("WeChat Channels link").contains("Save to Orbit"))
        assertTrue("the share link from WeChat Channels", ChinaSites.isWeChatChannels("https://weixin.qq.com/sph/A0WCNCvOm3"))
        assertTrue(ChinaSites.isWeChatChannels("https://channels.weixin.qq.com/finder-preview/pages/sph?id=A0WCNCvOm3"))
        assertFalse(ChinaSites.isWeChatChannels("https://mp.weixin.qq.com/s/O4Tjux7cwFNk0t4tJyTLhw"))
        assertTrue(ErrorText.friendly("WeChat article without video").startsWith("No video or photos found"))
        assertTrue(ErrorText.friendly("ERROR: [Douyin] 1: Fresh cookies (not necessarily logged in) are needed").contains("Site accounts"))
    }
}
