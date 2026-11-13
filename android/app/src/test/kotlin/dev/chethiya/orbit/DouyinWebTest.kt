package dev.chethiya.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DouyinWebTest {
    private fun rate(h: Int, h265: Int, br: Int, url: String) =
        """{"is_h265":$h265,"bit_rate":$br,"play_addr":{"height":$h,"url_list":["$url"]}}"""

    @Test fun picksTallestH264Stream() {
        val json = """{"aweme_detail":{"desc":"  hello\n world ","author":{"nickname":"Amy"},
          "video":{"duration":130500,"cover":{"url_list":["https://p.douyinpic.com/c.jpg"]},
            "play_addr":{"url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=1"]},
            "bit_rate":[${rate(720, 0, 900000, "https://v.zjcdn.com/720.mp4")},
                        ${rate(1080, 1, 1500000, "https://v.zjcdn.com/1080-h265.mp4")},
                        ${rate(1080, 0, 2000000, "https://v.zjcdn.com/1080.mp4")}]}}}"""
        val info = DouyinWeb.parseDetail(json)!!
        assertEquals("https://v.zjcdn.com/1080.mp4", info.directVideoUrl)
        assertEquals("hello world", info.title)
        assertEquals("Amy", info.uploader)
        assertEquals(130, info.duration)
        assertEquals("video", info.mediaType)
    }

    @Test fun fallsBackToCleanPlayAddress() {
        val json = """{"aweme_detail":{"desc":"","video":{"play_addr":{"url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=1"]}}}}"""
        val info = DouyinWeb.parseDetail(json)!!
        assertEquals("https://aweme.snssdk.com/aweme/v1/play/?video_id=1", info.directVideoUrl)
        assertEquals("Douyin video", info.title)
    }

    @Test fun photoPostGivesAllImages() {
        val json = """{"aweme_detail":{"desc":"trip","images":[
          {"url_list":["https://p.douyinpic.com/1.webp"],"download_url_list":["https://p.douyinpic.com/1-wm.webp"]},
          {"url_list":["https://p.douyinpic.com/2.webp"]}],"video":{}}}"""
        val info = DouyinWeb.parseDetail(json)!!
        assertEquals("image", info.mediaType)
        assertEquals(listOf("https://p.douyinpic.com/1.webp", "https://p.douyinpic.com/2.webp"), info.imageUrls)
    }

    @Test fun rejectsOtherJson() {
        assertNull(DouyinWeb.parseDetail("""{"status_code":8}"""))
        assertNull(DouyinWeb.parseDetail("not json"))
    }

    @Test fun sharedSourceLabels() {
        assertEquals("WeChat", SharedImport.sourceLabel("com.tencent.mm"))
        assertEquals("WhatsApp", SharedImport.sourceLabel("com.whatsapp"))
        assertEquals("Shared", SharedImport.sourceLabel(null))
        assertEquals("Shared", SharedImport.sourceLabel("com.example"))
    }

    @Test fun readsPageRenderData() {
        val json = """{"awemeId":"77","desc":"ants","authorInfo":{"nickname":"Tu"},"video":{"duration":68033,
          "originCover":"//p3.douyinpic.com/c.jpg","playApi":"//www.douyin.com/aweme/v1/play/?video_id=v1",
          "bitRateList":[{"height":576,"isH265":0,"bitRate":1165076,"playAddr":[{"src":"https://v3.zjcdn.com/576.mp4"}]},
                         {"height":720,"isH265":1,"bitRate":900000,"playAddr":[{"src":"https://v3.zjcdn.com/720-h265.mp4"}]},
                         {"height":720,"isH265":0,"bitRate":1086314,"playAddr":[{"src":"//v3.zjcdn.com/720.mp4"}]}]}}"""
        val info = DouyinWeb.parseRenderDetail(json)!!
        assertEquals("https://v3.zjcdn.com/720.mp4", info.directVideoUrl)
        assertEquals("ants", info.title)
        assertEquals("Tu", info.uploader)
        assertEquals(68, info.duration)
        assertEquals("https://p3.douyinpic.com/c.jpg", info.thumbnail)
    }

    @Test fun pageRenderDataPhotoPost() {
        val json = """{"awemeId":"78","desc":"pics","images":[{"urlList":["https://p.douyinpic.com/a.webp"]},{"urlList":["https://p.douyinpic.com/b.webp"]}],"video":{}}"""
        val info = DouyinWeb.parseRenderDetail(json)!!
        assertEquals("image", info.mediaType)
        assertEquals(2, info.imageUrls.size)
    }

    @Test fun recognisesVideoFiles() {
        assertEquals(true, DouyinWeb.isVideoRequest("https://v26-web.douyinvod.com/abc/video/tos/cn/x/?mime_type=video_mp4"))
        assertEquals(false, DouyinWeb.isVideoRequest("https://lf-douyin-pc-web.douyinstatic.com/obj/douyin-pc-web/"))
        assertEquals(false, DouyinWeb.isVideoRequest("blob:https://www.douyin.com/123"))
    }

    @Test fun wechatPageVideoPicksSharpestAndDecodes() {
        val html = "height: '480' * 1 || 0,\n url: ('http://mpvideo.qpic.cn/a.f10004.mp4?dis_k=1BSx26amp;auth_key=2').replace(1)\n" +
            "height: '1080' * 1 || 0,\n url: ('http://mpvideo.qpic.cn/a.f10002.mp4?dis_k=3BSx26amp;auth_key=4').replace(1)"
        assertEquals("http://mpvideo.qpic.cn/a.f10002.mp4?dis_k=3&auth_key=4", ChinaSites.wechatPageVideo(html.replace("BS", "\\")))
    }
}
