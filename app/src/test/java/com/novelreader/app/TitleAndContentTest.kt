package com.novelreader.app

import com.novelreader.app.data.parser.UniversalNovelParser
import org.junit.Assert.assertEquals
import org.junit.Test

class TitleAndContentTest {
    private val parser = UniversalNovelParser()

    private fun title(raw: String, author: String = "") = parser.parseNovelDetail(
        "<meta property='og:title' content='$raw'>" +
            (if (author.isEmpty()) "" else "<meta property='og:novel:author' content='$author'>"), "http://t/"
    ).title

    @Test
    fun keepsHyphenInsideTitle() {
        assertEquals("Re-Zero 從零開始", title("Re-Zero 從零開始"))
        assertEquals("2-3 班", title("2-3 班"))
        assertEquals("SSS-級獵人", title("SSS-級獵人_作者"))
        assertEquals("Re-Zero 從零開始", title("Re-Zero 從零開始 - 某某小說網"))
        assertEquals("Re-Zero", title("Re-Zero-長月-某某小說網", "長月"))
    }

    @Test
    fun removesAuthorAndSiteName() {
        assertEquals("書名", title("書名-作者-小說網"))
        assertEquals("書名", title("書名-張三", "張三"))
        assertEquals("書名", title("《書名》-最新章節"))
        assertEquals("書名", title("書名 | 小說狂人"))
    }

    @Test
    fun contentOutsideParagraphTagsIsKept() {
        assertEquals(
            "請收藏本站\n\n第一段正文在這裡\n\n第二段正文\n\n第三段",
            parser.parseChapterContent("<div id='content'><p>請收藏本站</p>第一段正文在這裡<br>第二段正文<br>第三段</div>")
        )
    }

    @Test
    fun paragraphTagsStillWinOverNavigation() {
        assertEquals(
            "正文第一段落\n\n正文第二段落",
            parser.parseChapterContent(
                "<div id='content'><div><a href='1'>上一章很長很長的標題</a><a href='2'>下一章很長很長的標題</a></div><p>正文第一段落</p><p>正文第二段落</p></div>"
            )
        )
    }
}
