package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Full-size photos from WeChat articles and Facebook. */
class PhotoSitesTest {

    // ---- WeChat

    @Test fun wechatPreviewBecomesOriginal() {
        assertEquals("https://mmbiz.qpic.cn/sz_mmbiz_jpg/ABC/0?wx_fmt=jpeg",
            ChinaSites.wechatFullImage("https://mmbiz.qpic.cn/sz_mmbiz_jpg/ABC/640?wx_fmt=webp&amp;from=appmsg"))
        assertEquals("PNG keeps its format", "https://mmbiz.qpic.cn/mmbiz_png/XYZ/0?wx_fmt=png",
            ChinaSites.wechatFullImage("http://mmbiz.qpic.cn/mmbiz_png/XYZ/640?wx_fmt=png"))
        assertEquals("animated GIF stays a GIF", "https://mmbiz.qpic.cn/mmbiz_gif/G1/0?wx_fmt=gif",
            ChinaSites.wechatFullImage("https://mmbiz.qpic.cn/mmbiz_gif/G1/640?wx_fmt=gif"))
        assertEquals("JavaScript-escaped link", "https://mmbiz.qpic.cn/mmbiz_jpg/J1/0?wx_fmt=jpeg",
            ChinaSites.wechatFullImage("https://mmbiz.qpic.cn/mmbiz_jpg/J1/640?wx_fmt=jpeg\\x26amp;amp;from=appmsg"))
        assertNull("not a WeChat picture", ChinaSites.wechatFullImage("https://example.com/a.jpg"))
    }

    @Test fun wechatArticlePicturesComeFromTheBody() {
        val html = """
            <meta property="og:image" content="https://mmbiz.qpic.cn/mmbiz_jpg/COVER/0?wx_fmt=jpeg" />
            var item_show_type = '0' * 1;
            <div id="js_content">
              <img data-src="https://mmbiz.qpic.cn/mmbiz_jpg/P1/640?wx_fmt=jpeg">
              <img data-src="https://mmbiz.qpic.cn/mmbiz_png/P2/640?wx_fmt=png">
              <img data-src="https://mmbiz.qpic.cn/mmbiz_jpg/P1/640?wx_fmt=webp">
            </div>
            <div id="js_pc_qr_code"><img data-src="https://mmbiz.qpic.cn/mmbiz_jpg/OTHER/640"></div>
            picture_page_info_list: [ { cdn_url: 'https://mmbiz.qpic.cn/mmbiz_jpg/P1/640?wx_fmt=jpeg', width: '1080' * 1 } ]
            cdn_url: 'https://mmbiz.qpic.cn/mmbiz_jpg/RELATED/0?wx_fmt=jpeg'
        """
        assertEquals(listOf("https://mmbiz.qpic.cn/mmbiz_jpg/P1/0?wx_fmt=jpeg", "https://mmbiz.qpic.cn/mmbiz_png/P2/0?wx_fmt=png"),
            ChinaSites.wechatImages(html))
    }

    @Test fun wechatPhotoPostUsesItsPictureList() {
        val html = """
            item_show_type: '8' * 1,
            picture_page_info_list: [
              { cdn_url: 'https://mmbiz.qpic.cn/mmbiz_jpg/A1/640?wx_fmt=jpeg\x26amp;amp;from=appmsg', width: '1080' * 1, height: '1440' * 1 },
              { cdn_url: 'https://mmbiz.qpic.cn/mmbiz_jpg/A2/640?wx_fmt=jpeg', width: '1080' * 1, height: '1440' * 1 }
            ],
            cdn_url: 'https://mmbiz.qpic.cn/mmbiz_jpg/RELATED/0?wx_fmt=jpeg',
        """
        assertEquals(listOf("https://mmbiz.qpic.cn/mmbiz_jpg/A1/0?wx_fmt=jpeg", "https://mmbiz.qpic.cn/mmbiz_jpg/A2/0?wx_fmt=jpeg"),
            ChinaSites.wechatImages(html))
    }

    // ---- Facebook

    @Test fun facebookLinks() {
        assertTrue(FacebookWeb.isFacebook("https://www.facebook.com/NASA"))
        assertTrue(FacebookWeb.isFacebook("https://m.facebook.com/story.php?story_fbid=1&id=2"))
        assertTrue(FacebookWeb.isFacebook("https://fb.me/abc"))
        assertFalse(FacebookWeb.isFacebook("https://notfacebook.com/photo"))
        assertTrue(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/photo.php?fbid=1697460148416021&set=pb.1.-2&type=3"))
        assertTrue(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/photo/?fbid=1629624498532920&set=a.416660999829282"))
        assertTrue(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/NASA/posts/pfbid02sZQLRp"))
        assertTrue(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/share/p/1ABCdef/"))
        assertFalse("videos go to the video downloader", FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/NASA/videos/123"))
        assertFalse(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/reel/123"))
        assertFalse(FacebookWeb.isPhotoOrPostUrl("https://www.facebook.com/watch/?v=123"))
    }

    @Test fun facebookPhotoIdsAndSets() {
        assertEquals("1496429658519072", FacebookWeb.photoId("https://www.facebook.com/photo/?fbid=1496429658519072&set=a.4", "x"))
        assertEquals("1697460158416020", FacebookWeb.photoId("https://www.facebook.com/x",
            "https://scontent.xx.fbcdn.net/v/t39.30808-6/924514337_1697460158416020_6227482654830500974_n.jpg?stp=dst-jpg"))
        assertTrue("multi-photo post", FacebookWeb.isPostSet("https://www.facebook.com/photo/?fbid=1&set=pcb.2"))
        assertTrue("group post", FacebookWeb.isPostSet("https://www.facebook.com/photo/?fbid=1&set=gm.2"))
        assertFalse("album: only the photo that was shared", FacebookWeb.isPostSet("https://www.facebook.com/photo/?fbid=1&set=a.2"))
    }

    // ---- file type from the bytes, not the address

    @Test fun realImageTypeFromBytes() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() } + ByteArray(12)
        assertEquals("jpg", MediaTools.imageExtension(b(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("png", MediaTools.imageExtension(b(0x89, 0x50, 0x4E, 0x47)))
        assertEquals("gif", MediaTools.imageExtension("GIF89a".toByteArray(Charsets.ISO_8859_1) + ByteArray(10)))
        assertEquals("webp", MediaTools.imageExtension("RIFF0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("heic", MediaTools.imageExtension("0000ftypheic0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("avif", MediaTools.imageExtension("0000ftypavif0000".toByteArray(Charsets.ISO_8859_1)))
        assertNull(MediaTools.imageExtension("<html><body>".toByteArray(Charsets.ISO_8859_1)))
    }
}
