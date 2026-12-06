package com.novelreader.app

import com.novelreader.app.data.parser.UniversalNovelParser
import org.junit.Assert.*
import org.junit.Test

/**
 * 稷下書院 (novel543.com) 解析測試。
 * 範例 HTML 依公開書源規則（.chaplist 目錄、.content 內文）手寫，非實際抓取頁面。
 */
class Novel543ParserTest {

    private val parser = UniversalNovelParser()

    @Test
    fun bookUrlNormalization() {
        assertEquals("https://www.novel543.com/0621671753/", parser.novel543BookUrl("https://www.novel543.com/0621671753/"))
        assertEquals("https://www.novel543.com/0621671753/", parser.novel543BookUrl("https://www.novel543.com/0621671753/dir"))
        assertEquals("https://www.novel543.com/0621671753/", parser.novel543BookUrl("https://www.novel543.com/0621671753/8096_1_2.html"))
        assertEquals("https://www.novel543.com/0621671753/dir", parser.novel543TocUrl("https://www.novel543.com/0621671753/"))
        assertNull(parser.novel543BookUrl("https://www.novel543.com/search/abc"))
        assertNull(parser.novel543BookUrl("https://example.com/0621671753/"))
    }

    @Test
    fun parseTocPicksLargestChaplist() {
        val html = """
            <html><body>
            <div class="chaplist"><h3>最新章節</h3><ul>
              <li><a href="/0621671753/8096_3.html">第3章 三</a></li>
            </ul></div>
            <div class="chaplist"><h3>全部章節</h3><ul>
              <li><a href="/0621671753/8096_1.html">第1章 一</a></li>
              <li><a href="/0621671753/8096_2.html">第2章 二</a></li>
              <li><a href="/0621671753/8096_3.html">第3章 三</a></li>
              <li><a href="/0621671753/8096_3.html">第3章 三</a></li>
            </ul></div>
            <div class="hot"><a href="/1111111111/1_1.html">別本書</a></div>
            </body></html>
        """.trimIndent()
        val toc = parser.parseNovel543Toc(html, "https://www.novel543.com/0621671753/dir")
        assertEquals(listOf("第1章 一", "第2章 二", "第3章 三"), toc.map { it.title })
        assertEquals("https://www.novel543.com/0621671753/8096_2.html", toc[1].url)
        assertEquals(listOf(0, 1, 2), toc.map { it.index })
    }

    @Test
    fun parseBookDetailFromMeta() {
        val html = """
            <html><head>
            <meta property="og:title" content="測試之書_某作者_稷下書院">
            <meta property="og:novel:book_name" content="測試之書">
            <meta property="og:novel:author" content="某作者">
            <meta property="og:image" content="https://www.novel543.com/cover/1.jpg">
            <meta property="og:description" content="簡介文字">
            <meta property="og:novel:status" content="完結">
            </head><body>
            <a href="/0621671753/dir">查看目錄</a>
            <div class="chaplist"><ul><li><a href="/0621671753/8096_9.html">第9章 九</a></li></ul></div>
            </body></html>
        """.trimIndent()
        val d = parser.parseNovelDetail(html, "https://www.novel543.com/0621671753/")
        assertEquals("測試之書", d.title)
        assertEquals("某作者", d.author)
        assertEquals("簡介文字", d.intro)
        assertEquals(true, d.isFinished)
        assertEquals(listOf("第9章 九"), d.chapters.map { it.title })
    }

    @Test
    fun nextPageWithinSameChapterOnly() {
        val chapter = "https://www.novel543.com/0621671753/8096_1.html"
        val page1 = """<div class="content"><p>一</p></div><a href="/0621671753/8096_1_2.html">下一頁</a>"""
        assertEquals("https://www.novel543.com/0621671753/8096_1_2.html",
            parser.parseNovel543NextPageUrl(page1, chapter, chapter))
        val page2 = """<a href="/0621671753/8096_1.html">上一頁</a><a href="/0621671753/8096_1_3.html">下一頁</a>"""
        assertEquals("https://www.novel543.com/0621671753/8096_1_3.html",
            parser.parseNovel543NextPageUrl(page2, "https://www.novel543.com/0621671753/8096_1_2.html", chapter))
        val last = """<a href="/0621671753/8096_1_2.html">上一頁</a><a href="/0621671753/8096_2.html">下一章</a>"""
        assertNull(parser.parseNovel543NextPageUrl(last, "https://www.novel543.com/0621671753/8096_1_3.html", chapter))
    }

    @Test
    fun parseChapterContent() {
        val html = """<html><body><h1>第1章</h1><div class="content"><p>第一段。</p><p>第二段。</p></div></body></html>"""
        assertEquals("第一段。\n\n第二段。", parser.parseChapterContent(html))
    }
}
