package com.novelreader.app

import com.novelreader.app.data.parser.UniversalNovelParser
import org.junit.Assert.*
import org.junit.Test

/**
 * 愛下電子書 (ixdzs.tw) 解析測試。
 * 範例 HTML / JSON 依該站公開書源規則（og meta、POST /novel/clist/、.page-content）手寫，非實際抓取頁面。
 */
class IxdzsParserTest {

    private val parser = UniversalNovelParser()

    @Test
    fun bookUrlNormalization() {
        assertEquals("https://ixdzs.tw/read/12345/", parser.ixdzsBookUrl("https://ixdzs.tw/read/12345"))
        assertEquals("https://ixdzs.tw/read/12345/", parser.ixdzsBookUrl("https://ixdzs.tw/read/12345/p88.html"))
        assertEquals("https://ixdzs8.com/read/7/", parser.ixdzsBookUrl("https://ixdzs8.com/read/7/"))
        assertEquals("https://ixdzs.tw/novel/clist/", parser.ixdzsTocApiUrl("https://ixdzs.tw/read/12345/"))
        assertNull(parser.ixdzsBookUrl("https://xszj.org/read/1/"))
        assertNull(parser.ixdzsBookUrl("https://ixdzs.tw/"))
    }

    @Test
    fun parseBookDetailFromMeta() {
        val html = """
            <html><head>
            <meta property="og:title" content="測試之書_愛下電子書">
            <meta property="og:novel:book_name" content="測試之書">
            <meta property="og:novel:author" content="某作者">
            <meta property="og:image" content="https://img.ixdzs.tw/cover/12345.jpg">
            <meta property="og:description" content="這是一段簡介。">
            <meta property="og:novel:status" content="連載中">
            </head><body>
            <a href="/read/12345/p1.html">開始閱讀</a>
            <ul class="u-chapter">
              <li><a href="/read/12345/p3.html">第3章 三</a></li>
              <li><a href="/read/12345/p2.html">第2章 二</a></li>
            </ul>
            <a href="/read/99999/">推薦書</a>
            </body></html>
        """.trimIndent()
        val d = parser.parseNovelDetail(html, "https://ixdzs.tw/read/12345/")
        assertEquals("測試之書", d.title)
        assertEquals("某作者", d.author)
        assertEquals("https://img.ixdzs.tw/cover/12345.jpg", d.coverUrl)
        assertEquals("這是一段簡介。", d.intro)
        assertEquals(false, d.isFinished)
        assertEquals(listOf("第2章 二", "第3章 三"), d.chapters.map { it.title })
        assertEquals("https://ixdzs.tw/read/12345/p2.html", d.chapters[0].url)
    }

    @Test
    fun parseTocJsonSkipsVolumes() {
        val json = """
            {"rs":200,"data":[
              {"ordernum":"1","title":"第一卷","ctype":"1"},
              {"ordernum":"1","title":"第1章 開端","ctype":"0"},
              {"ordernum":2,"title":"第2章 續","ctype":"0"},
              {"ordernum":"3","title":"第3章 終"}
            ]}
        """.trimIndent()
        val toc = parser.parseIxdzsToc(json, "https://ixdzs.tw/read/12345/")
        assertEquals(listOf("第1章 開端", "第2章 續", "第3章 終"), toc.map { it.title })
        assertEquals("https://ixdzs.tw/read/12345/p2.html", toc[1].url)
        assertEquals(listOf(0, 1, 2), toc.map { it.index })
    }

    @Test
    fun parseTocBadJsonReturnsEmpty() {
        assertTrue(parser.parseIxdzsToc("<html>challenge</html>", "https://ixdzs.tw/read/1/").isEmpty())
    }

    @Test
    fun parseChapterContent() {
        val html = """
            <html><body>
            <article class="page-content">
              <h3>第1章 開端</h3>
              <section>
                <p>第一段。</p>
                <div class="abg"><p>廣告</p></div>
                <p>第二段。</p>
                <p>本章由愛下電子書提供</p>
              </section>
            </article>
            <div class="content">側邊欄內容</div>
            </body></html>
        """.trimIndent()
        assertEquals("第一段。\n\n第二段。", parser.parseChapterContent(html))
    }
}
