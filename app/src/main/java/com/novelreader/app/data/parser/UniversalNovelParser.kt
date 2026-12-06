package com.novelreader.app.data.parser

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

data class ParsedNovelDetail(
    val title: String,
    val author: String,
    val coverUrl: String,
    val intro: String,
    val chapters: List<ParsedChapterInfo>,
    /** 連載狀態：true=已完結、false=連載中、null=網站未提供 */
    val isFinished: Boolean? = null
)

data class ParsedChapterInfo(
    val title: String,
    val url: String,
    val index: Int
)

class UniversalNovelParser {

    /**
     * 從書籍首頁或章節目錄頁 HTML 解析小說資訊與章節清單
     */
    fun parseNovelDetail(html: String, baseUrl: String): ParsedNovelDetail {
        val doc: Document = Jsoup.parse(html, baseUrl)

        if (isXszj(baseUrl) && doc.selectFirst("section[aria-labelledby=sec-intro]") != null) {
            return parseXszjDetail(doc)
        }
        if (isIxdzs(baseUrl)) {
            parseIxdzsDetail(doc)?.let { return it }
        }
        if (isNovel543(baseUrl)) {
            parseNovel543Detail(doc)?.let { return it }
        }

        // 1. 解析標題 (嘗試常見 meta 或 h1/標題選擇器)
        val title = doc.selectFirst("meta[property=og:novel:book_name]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.selectFirst("h1, .novel-title, .title, .name")?.text()
            ?: doc.title()

        // 2. 解析作者
        val author = doc.selectFirst("meta[property=og:novel:author]")?.attr("content")
            ?: doc.selectFirst(".author, .book-author")?.text()
            ?: "未知作者"

        // 3. 解析封面圖片
        val coverUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".cover img, .book-img img, img.thumbnail")?.attr("abs:src")
            ?: ""

        // 4. 解析簡介
        val intro = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst(".description, .intro, .summary, #intro")?.text()
            ?: ""

        // 5. 解析章節清單
        // 優先精準鎖定章節容器 (例如 czbooks 的 #chapter-list 或 ul.chapter-list)
        val chapterContainer = doc.selectFirst("#chapter-list, ul.chapter-list, .chapters, #chapters")
        val rawLinks = if (chapterContainer != null) {
            chapterContainer.select("li a, a")
        } else {
            // 次要通用選擇器，並明確排除推薦書籍區塊 (.style-recommend, .recommend, .novel-list 等)
            doc.select(".chapter-detail a, .volume a, .chapter-item a")
        }

        val chapterLinks = if (rawLinks.isNotEmpty()) {
            val valid = org.jsoup.select.Elements()
            for (elem in rawLinks) {
                // 排除位在推薦書單或評論區內的 a 標籤
                if (elem.parents().any { it.hasClass("style-recommend") || it.hasClass("novel-list") || it.hasClass("comment-list") || it.hasClass("novel-detail-function-bar") }) {
                    continue
                }

                val href = elem.attr("abs:href")
                val text = elem.text().trim()
                if (href.contains("javascript:") || href.isBlank() || text.isBlank()) continue

                val isChapterLink = href.contains("/cp/") || href.contains("/chapter") || href.contains("/read/") ||
                        href.contains("chapterNumber=") || text.contains("第") || text.contains("章") ||
                        text.contains("Chapter") || text.matches(Regex(".*\\d+.*"))

                if (isChapterLink && !text.startsWith("新書") && !text.contains("發布") && !text.contains("評論區") && !text.contains("留言")) {
                    valid.add(elem)
                }
            }
            if (valid.isNotEmpty()) valid else rawLinks
        } else {
            // 後備：所有 a 標籤但嚴格排除推薦與評論導航
            val allLinks = doc.select("a[href]")
            val filtered = org.jsoup.select.Elements()
            for (elem in allLinks) {
                if (elem.parents().any { it.hasClass("style-recommend") || it.hasClass("novel-list") || it.hasClass("comment-list") || it.hasClass("novel-detail-function-bar") }) {
                    continue
                }
                val text = elem.text().trim()
                val href = elem.attr("abs:href")
                if (href.contains("javascript:") || href.isBlank() || text.isBlank()) continue

                if (href.contains("/cp/") || href.contains("/chapter") || href.contains("/read/") ||
                    href.contains("chapterNumber=") || text.contains("第") || text.contains("章") ||
                    text.contains("Chapter")
                ) {
                    if (!text.startsWith("新書") && !text.contains("發布") && !text.contains("評論區") && !text.contains("留言")) {
                        filtered.add(elem)
                    }
                }
            }
            filtered
        }

        val collectedChapters = mutableListOf<ParsedChapterInfo>()
        val seenUrls = mutableSetOf<String>()

        for (link in chapterLinks) {
            val href = link.attr("abs:href")
            val linkTitle = link.text().trim()
            if (href.isNotBlank() && linkTitle.isNotBlank() && !seenUrls.contains(href)) {
                seenUrls.add(href)
                collectedChapters.add(
                    ParsedChapterInfo(
                        title = linkTitle,
                        url = href,
                        index = 0
                    )
                )
            }
        }

        // 依章節目錄原網頁順序或章節數字排序
        // 檢查原網頁抓取的章節是否已大致依章節號排序（例如第1章比第89章更早出現）
        val hasNumbers = collectedChapters.count { extractChapterNumber(it.title) != null }
        val sortedChapters = if (hasNumbers > collectedChapters.size / 2) {
            // 如果大部分章節都有數字，但可能有些雜項
            val firstNum = collectedChapters.firstNotNullOfOrNull { extractChapterNumber(it.title) } ?: 0L
            val lastNum = collectedChapters.reversed().firstNotNullOfOrNull { extractChapterNumber(it.title) } ?: 0L

            if (firstNum > lastNum) {
                // 原網頁是倒序（最新章節在最上），將其翻轉為正序
                collectedChapters.reversed()
            } else {
                // 原網頁本身就是正序，依照網頁結構保留正確章節次序；有數字的排前，無數字的沉底
                collectedChapters.sortedWith(Comparator { a, b ->
                    val numA = extractChapterNumber(a.title)
                    val numB = extractChapterNumber(b.title)
                    when {
                        numA != null && numB != null -> numA.compareTo(numB)
                        numA != null && numB == null -> -1
                        numA == null && numB != null -> 1
                        else -> 0
                    }
                })
            }
        } else {
            collectedChapters
        }.mapIndexed { idx, chapter ->
            chapter.copy(index = idx)
        }

        return ParsedNovelDetail(
            title = cleanTitle(title),
            author = cleanAuthor(author),
            coverUrl = coverUrl,
            intro = intro.trim(),
            chapters = sortedChapters,
            isFinished = parseFinishedStatus(doc)
        )
    }

    // ---------- 小說之家 (xszj.org) ----------

    fun isXszj(url: String): Boolean {
        val host = try { java.net.URI(url).host } catch (e: Exception) { null } ?: return false
        return host == "xszj.org" || host.endsWith(".xszj.org")
    }

    /** 從 xszj 任何頁面網址（書頁、目錄、章節、手機版）取得標準書頁網址 */
    fun xszjBookUrl(url: String): String? {
        if (!isXszj(url)) return null
        val id = Regex("/b/(\\d+)").find(url)?.groupValues?.get(1) ?: return null
        return "https://xszj.org/b/$id"
    }

    /** 書頁只列出部分章節，完整目錄在 /b/{id}/cs/{page} 分頁 */
    fun xszjTocFirstUrl(bookUrl: String): String = bookUrl.trimEnd('/') + "/cs/1"

    /** 目錄頁的「選擇章節範圍」下拉選單即為所有分頁網址 */
    fun parseXszjTocPageUrls(html: String, tocUrl: String): List<String> {
        val doc = Jsoup.parse(html, tocUrl)
        val urls = doc.select("select option[value*=/cs/]").map { it.attr("abs:value") }
            .filter { it.isNotBlank() }
            .distinct()
        return urls.ifEmpty { listOf(tocUrl) }
    }

    /** 目錄頁出現「章節不全？查看同名小說章節目錄」時，回傳另一個書號的目錄網址 */
    fun parseXszjAltTocUrl(html: String, tocUrl: String): String? {
        val doc = Jsoup.parse(html, tocUrl)
        val link = doc.select("section[aria-labelledby=toc-title] p a[href*=/cs/]")
            .firstOrNull { it.text().contains("同名") } ?: return null
        return link.attr("abs:href").ifBlank { null }
    }

    fun parseXszjTocPage(html: String, tocUrl: String): List<ParsedChapterInfo> {
        val doc = Jsoup.parse(html, tocUrl)
        return doc.select("section[aria-labelledby=toc-title] ol li a[href*=/c/]").mapNotNull { a ->
            val href = a.attr("abs:href")
            val text = a.text().trim()
            if (href.isBlank() || text.isBlank()) null else ParsedChapterInfo(text, href, 0)
        }
    }

    /**
     * xszj 的長章節會分成多頁（?page=2…），內文頁的「下一頁」連結帶有 page= 參數；
     * 最後一頁的下一個連結指向下一章（無 page=），此時回傳 null。
     */
    fun parseXszjNextPageUrl(html: String, pageUrl: String): String? {
        val doc = Jsoup.parse(html, pageUrl)
        val next = doc.selectFirst("nav[aria-label=章节翻页] a[rel=next]")?.attr("abs:href") ?: return null
        if (!next.contains("page=")) return null
        val currentPath = pageUrl.substringBefore('?')
        return if (next.substringBefore('?') == currentPath) next else null
    }

    private fun parseXszjDetail(doc: Document): ParsedNovelDetail {
        val title = doc.selectFirst("article h1")?.text()?.trim().orEmpty()
        val author = doc.selectFirst("article a[href^=/z/]")?.text()?.trim() ?: "未知作者"
        val cover = doc.selectFirst("article img[alt][fetchpriority]")?.attr("abs:src").orEmpty()
            .takeUnless { it.contains("nocover") } ?: ""
        val intro = doc.selectFirst("section[aria-labelledby=sec-intro] p")?.text()?.trim().orEmpty()
        val seen = mutableSetOf<String>()
        val chapters = doc.select("section[aria-labelledby=sec-all] li a[href*=/c/]").mapNotNull { a ->
            val href = a.attr("abs:href")
            val text = a.text().trim()
            if (href.isBlank() || text.isBlank() || !seen.add(href)) null else ParsedChapterInfo(text, href, 0)
        }.mapIndexed { i, c -> c.copy(index = i) }
        return ParsedNovelDetail(title, author, cover, intro, chapters, parseFinishedStatus(doc))
    }

    // ---------- 稷下書院 (novel543.com) ----------

    fun isNovel543(url: String): Boolean {
        val host = try { java.net.URI(url).host } catch (e: Exception) { null } ?: return false
        return host.contains("novel543")
    }

    /** 書號為網址第一段，例如 https://www.novel543.com/0621671753/ 、…/0621671753/dir 、…/0621671753/8096_1.html */
    fun novel543BookId(url: String): String? {
        if (!isNovel543(url)) return null
        val path = try { java.net.URI(url).path.orEmpty() } catch (e: Exception) { return null }
        val first = path.trim('/').substringBefore('/')
        return first.takeIf { Regex("\\d{5,}").matches(it) }
    }

    fun novel543BookUrl(url: String): String? {
        val id = novel543BookId(url) ?: return null
        val uri = java.net.URI(url)
        return "${uri.scheme ?: "https"}://${uri.host}/$id/"
    }

    /** 完整目錄頁 /{id}/dir */
    fun novel543TocUrl(bookUrl: String): String = bookUrl.trimEnd('/') + "/dir"

    /** 目錄頁的章節在 .chaplist 內；可能有「最新章節」與「全部章節」兩區，取連結最多的那一區 */
    fun parseNovel543Toc(html: String, tocUrl: String): List<ParsedChapterInfo> {
        val doc = Jsoup.parse(html, tocUrl)
        val id = novel543BookId(tocUrl)
        fun chapterLinks(root: org.jsoup.nodes.Element): List<ParsedChapterInfo> {
            val seen = mutableSetOf<String>()
            return root.select("a[href]").mapNotNull { a ->
                val href = a.attr("abs:href").substringBefore('#')
                val text = a.text().trim()
                val ok = href.isNotBlank() && text.isNotBlank() && href.endsWith(".html") &&
                    (id == null || href.contains("/$id/"))
                if (ok && seen.add(href)) ParsedChapterInfo(text, href, 0) else null
            }
        }
        val best = doc.select(".chaplist").map { chapterLinks(it) }.maxByOrNull { it.size }
            ?.takeIf { it.isNotEmpty() }
            ?: chapterLinks(doc.body() ?: return emptyList())
        return best.mapIndexed { i, c -> c.copy(index = i) }
    }

    /**
     * novel543 的章節常分成多頁：8096_1.html → 8096_1_2.html → …
     * 下一頁連結檔名以本章檔名開頭（{本章}_N.html）才算同一章，否則代表已到下一章。
     */
    fun parseNovel543NextPageUrl(html: String, pageUrl: String, chapterUrl: String): String? {
        val doc = Jsoup.parse(html, pageUrl)
        val stem = chapterUrl.substringBefore('?').substringAfterLast('/').removeSuffix(".html")
        if (stem.isBlank()) return null
        val pattern = Regex("^" + Regex.escape(stem) + "_(\\d+)\\.html$")
        val current = pattern.find(pageUrl.substringBefore('?').substringAfterLast('/'))?.groupValues?.get(1)?.toIntOrNull() ?: 1
        for (a in doc.select("a[href]")) {
            val href = a.attr("abs:href").substringBefore('#')
            val n = pattern.find(href.substringBefore('?').substringAfterLast('/'))?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (n == current + 1) return href
        }
        return null
    }

    private fun parseNovel543Detail(doc: Document): ParsedNovelDetail? {
        fun meta(p: String) = doc.selectFirst("meta[property=$p]")?.attr("content")?.trim().orEmpty()
        val title = meta("og:novel:book_name").ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
        if (title.isBlank()) return null
        val author = meta("og:novel:author").ifBlank { doc.selectFirst(".author, a[href*=author]")?.text()?.trim().orEmpty() }
            .ifBlank { "未知作者" }
        val cover = meta("og:image").ifBlank { doc.selectFirst(".cover img, img[alt]")?.attr("abs:src").orEmpty() }
        val intro = meta("og:description").ifBlank { doc.selectFirst(".intro, .description")?.text()?.trim().orEmpty() }
        // 書頁通常只列最新章節，完整目錄另抓 /dir；這裡只當備援
        val chapters = parseNovel543Toc(doc.outerHtml(), doc.location())
            .filter { !it.title.contains("目錄") && !it.title.contains("目录") }
            .mapIndexed { i, c -> c.copy(index = i) }
        return ParsedNovelDetail(cleanTitle(title), cleanAuthor(author), cover, intro, chapters, parseFinishedStatus(doc))
    }

    // ---------- 愛下電子書 (ixdzs.tw / ixdzs8.com …) ----------

    fun isIxdzs(url: String): Boolean {
        val host = try { java.net.URI(url).host } catch (e: Exception) { null } ?: return false
        return host.contains("ixdzs")
    }

    /** 從 ixdzs 任何頁面網址（書頁 /read/{id}/、章節 /read/{id}/p{n}.html）取得書號 */
    fun ixdzsBookId(url: String): String? {
        if (!isIxdzs(url)) return null
        return Regex("/read/(\\d+)").find(url)?.groupValues?.get(1)
    }

    /** 標準書頁網址（保留使用者用的網域，例如 ixdzs.tw） */
    fun ixdzsBookUrl(url: String): String? {
        val id = ixdzsBookId(url) ?: return null
        val uri = java.net.URI(url)
        return "${uri.scheme ?: "https"}://${uri.host}/read/$id/"
    }

    /** 完整目錄由 POST {host}/novel/clist/ (bid=書號) 取得 JSON */
    fun ixdzsTocApiUrl(bookUrl: String): String {
        val uri = java.net.URI(bookUrl)
        return "${uri.scheme ?: "https"}://${uri.host}/novel/clist/"
    }

    /**
     * 解析 clist 回傳的 JSON：{"rs":200,"data":[{"ordernum":1,"title":"…","ctype":"0"},…]}
     * ctype=1 為分卷標題，不是章節；章節網址為 /read/{id}/p{ordernum}.html
     */
    fun parseIxdzsToc(json: String, bookUrl: String): List<ParsedChapterInfo> {
        val id = ixdzsBookId(bookUrl) ?: return emptyList()
        val uri = java.net.URI(bookUrl)
        val base = "${uri.scheme ?: "https"}://${uri.host}/read/$id/"
        val data = try {
            val root = org.json.JSONObject(json.trim())
            root.optJSONArray("data") ?: return emptyList()
        } catch (e: Exception) {
            try { org.json.JSONArray(json.trim()) } catch (e2: Exception) { return emptyList() }
        }
        val result = mutableListOf<ParsedChapterInfo>()
        val seen = mutableSetOf<String>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            if (item.optString("ctype") == "1") continue
            val order = item.optString("ordernum").ifBlank { item.optString("orderNum") }.trim()
            val title = item.optString("title").trim()
            if (order.isBlank() || title.isBlank()) continue
            val url = "${base}p$order.html"
            if (seen.add(url)) result.add(ParsedChapterInfo(title, url, result.size))
        }
        return result
    }

    private fun parseIxdzsDetail(doc: Document): ParsedNovelDetail? {
        fun meta(p: String) = doc.selectFirst("meta[property=$p]")?.attr("content")?.trim().orEmpty()
        val title = meta("og:novel:book_name").ifBlank { doc.selectFirst(".n-text h1, h1")?.text()?.trim().orEmpty() }
        if (title.isBlank()) return null
        val author = meta("og:novel:author").ifBlank { doc.selectFirst("a.bauthor, .n-text a[href*=author]")?.text()?.trim().orEmpty() }
            .ifBlank { "未知作者" }
        val cover = meta("og:image").ifBlank { doc.selectFirst(".n-img img, .fix-img img")?.attr("abs:src").orEmpty() }
        val intro = meta("og:description").ifBlank { doc.selectFirst("#intro, .intro, .n-intro")?.text()?.trim().orEmpty() }
        // 書頁通常只列最新幾章，完整目錄由 clist API 取得；這裡只當備援
        val bookId = ixdzsBookId(doc.location())
        val seen = mutableSetOf<String>()
        val chapters = doc.select("a[href~=/read/\\d+/p\\d+\\.html]").mapNotNull { a ->
            val href = a.attr("abs:href")
            val text = a.text().trim()
            if (href.isBlank() || (bookId != null && !href.contains("/read/$bookId/")) || text.isBlank() || text.contains("開始閱讀") || text.contains("开始阅读") || !seen.add(href)) null
            else ParsedChapterInfo(text, href, 0)
        }.sortedBy { Regex("/p(\\d+)\\.html").find(it.url)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE }
            .mapIndexed { i, c -> c.copy(index = i) }
        return ParsedNovelDetail(cleanTitle(title), cleanAuthor(author), cover, intro, chapters, parseFinishedStatus(doc))
    }

    /** ixdzs 章節正文在 article.page-content 的 section 內，每段一個 <p> */
    fun parseIxdzsChapterContent(html: String): String {
        val doc = Jsoup.parse(html)
        val container = doc.selectFirst(".page-content section") ?: doc.selectFirst(".page-content") ?: return ""
        container.select("script, style, .abg, .ad, ins, h1, h3").remove()
        val paragraphs = container.select("p").map { it.text().trim() }
            .filter { it.isNotBlank() && !it.contains("ixdzs", ignoreCase = true) && !it.contains("愛下電子書") && !it.contains("爱下电子书") }
        return if (paragraphs.isNotEmpty()) paragraphs.joinToString("\n\n")
        else container.wholeText().lines().map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n\n")
    }

    /** 由 og:novel:status 判斷連載狀態（如 連載 / 连载 / 完結 / 完结 / 完本） */
    private fun parseFinishedStatus(doc: Document): Boolean? {
        val status = doc.selectFirst("meta[property=og:novel:status]")?.attr("content")?.trim().orEmpty()
        if (status.isBlank()) return null
        return status.contains("完") || status.contains("已結束") || status.contains("已结束")
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace(Regex("【.*?】"), "")
            .replace(Regex("《(.*?)》"), "$1")
            .split("|", "_", "-").firstOrNull()?.trim()
            ?.ifBlank { raw.trim() } ?: raw.trim()
    }

    private fun cleanAuthor(raw: String): String {
        return raw.replace(Regex("^作者\\s*[:：]\\s*"), "").trim()
    }

    /**
     * 從章節內文頁面 HTML 擷取小說純文字內容
     */
    fun parseChapterContent(html: String): String {
        if (html.contains("page-content")) {
            val ix = parseIxdzsChapterContent(html)
            if (ix.isNotBlank()) return ix
        }
        val doc: Document = Jsoup.parse(html)

        // 移除常見的廣告、腳本、導航干擾標籤
        doc.select("script, style, iframe, header, footer, nav, .ad, .advertisement, .share").remove()

        // 優先嘗試常見正文選擇器 (czbooks 通常使用 #content, .content, .chapter-content, #chapter-content)
        val contentElement = doc.selectFirst("#content, .content, #chapter-content, .chapter-content, .novel-content, #read-content")
            ?: doc.selectFirst("article")
            ?: doc.body()

        // 將 <p> 或 <br> 替換保留換行，其餘轉成純文字
        val paragraphs = contentElement.select("p").map { it.text().trim() }.filter { it.isNotBlank() }
        return if (paragraphs.isNotEmpty()) {
            paragraphs.joinToString("\n\n")
        } else {
            // 沒有 <p> 標籤時直接取 text
            contentElement.wholeText()
                .lines()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
        }
    }

    /**
     * 從章節標題提取數字（嚴格比對第 X 章或純數字）
     */
    private fun extractChapterNumber(title: String): Long? {
        // 1. 嚴格比對「第 123 章」或開頭為「第 123 話 / 節」
        val chNumRegex = Regex("第\\s*(\\d+)\\s*[章話節篇卷]")
        val chNumMatch = chNumRegex.find(title)
        if (chNumMatch != null) {
            return chNumMatch.groupValues[1].toLongOrNull()
        }

        // 2. 嘗試擷取「第[中文數字]章」
        val chineseRegex = Regex("第\\s*([零一二三四五六七八九十百千萬]+)\\s*[章話節篇卷]")
        val chineseMatch = chineseRegex.find(title)
        if (chineseMatch != null) {
            val chStr = chineseMatch.groupValues[1]
            return parseChineseNumber(chStr)
        }

        // 3. 嘗試開頭是純數字（例如 "001 隕落的天才" 或 "1. 隕落"）
        val startNumRegex = Regex("^(\\d+)[\\s.、]")
        val startMatch = startNumRegex.find(title.trim())
        if (startMatch != null) {
            return startMatch.groupValues[1].toLongOrNull()
        }

        return null
    }

    private fun parseChineseNumber(str: String): Long? {
        val map = mapOf(
            '零' to 0L, '一' to 1L, '二' to 2L, '兩' to 2L, '三' to 3L,
            '四' to 4L, '五' to 5L, '六' to 6L, '七' to 7L, '八' to 8L, '九' to 9L
        )
        var total = 0L
        var r = 0L
        for (char in str) {
            val v = map[char]
            if (v != null) {
                r = v
            } else if (char == '十') {
                if (r == 0L) r = 1L
                total += r * 10L
                r = 0L
            } else if (char == '百') {
                if (r == 0L) r = 1L
                total += r * 100L
                r = 0L
            } else if (char == '千') {
                if (r == 0L) r = 1L
                total += r * 1000L
                r = 0L
            } else if (char == '萬') {
                total = (total + r) * 10000L
                r = 0L
            }
        }
        total += r
        return if (total > 0) total else null
    }
}
