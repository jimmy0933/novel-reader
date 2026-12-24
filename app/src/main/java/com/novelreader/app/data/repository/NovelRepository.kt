package com.novelreader.app.data.repository

import android.content.Context
import androidx.work.*
import androidx.work.OutOfQuotaPolicy
import androidx.work.BackoffPolicy
import com.novelreader.app.data.download.NovelDownloadWorker
import com.novelreader.app.data.local.AppDatabase
import com.novelreader.app.data.local.ChapterEntity
import com.novelreader.app.data.local.NovelEntity
import com.novelreader.app.data.parser.UniversalNovelParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import com.novelreader.app.utils.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class NovelRepository(private val context: Context) {
    private val db = AppDatabase.getDatabase(context)
    private val novelDao = db.novelDao()
    private val chapterDao = db.chapterDao()
    private val parser = UniversalNovelParser()
    private val workManager = WorkManager.getInstance(context)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun getAllNovels(): Flow<List<NovelEntity>> = novelDao.getAllNovelsFlow()

    fun getNovelFlow(novelId: String): Flow<NovelEntity?> = novelDao.getNovelFlow(novelId)

    /** 章節目錄（不含內文，content 一律為 null） */
    fun getChapterListFlow(novelId: String): Flow<List<ChapterEntity>> = chapterDao.getChapterListFlow(novelId)

    /** 單一章節（含內文） */
    fun getChapterFlow(novelId: String, index: Int): Flow<ChapterEntity?> = chapterDao.getChapterFlow(novelId, index)

    suspend fun getNovelById(novelId: String): NovelEntity? = novelDao.getNovelById(novelId)

    suspend fun getChapter(novelId: String, index: Int): ChapterEntity? = chapterDao.getChapterByIndex(novelId, index)

    suspend fun updateReadingProgress(novelId: String, chapterId: String, chapterTitle: String, chapterIndex: Int) {
        novelDao.updateReadingProgress(novelId, chapterId, chapterTitle, chapterIndex)
    }

    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeCalls = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, okhttp3.Call>()
    private val inFlightDownloads = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Deferred<Result<Unit>>>()

    // Tracks the number of active waiters (e.g., Reader + Worker)
    private val inFlightWaiters = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Int>()

    /**
     * 下載單一章節（提供即時閱讀、預載與背景整部下載共用，同一章節避免重複請求）
     */
    suspend fun downloadSingleChapter(novelId: String, chapterIndex: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val chapter = chapterDao.getChapterByIndex(novelId, chapterIndex)
            ?: return@withContext Result.failure(IllegalArgumentException("找不到該章節"))

        if (chapter.isDownloaded && !chapter.content.isNullOrBlank()) {
            return@withContext Result.success(Unit)
        }

        val key = Pair(novelId, chapterIndex)

        val deferred = synchronized(inFlightDownloads) {
            inFlightWaiters[key] = (inFlightWaiters[key] ?: 0) + 1
            inFlightDownloads.getOrPut(key) {
                repositoryScope.async {
                    try {
                        fetchAndSaveChapter(novelId, chapter)
                    } finally {
                        inFlightDownloads.remove(key)
                        inFlightWaiters.remove(key)
                        activeCalls.remove(key)?.cancel()
                    }
                }
            }
        }

        try {
            deferred.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            val waiters = synchronized(inFlightDownloads) {
                val count = (inFlightWaiters[key] ?: 1) - 1
                if (count <= 0) {
                    inFlightWaiters.remove(key)
                } else {
                    inFlightWaiters[key] = count
                }
                count
            }
            if (waiters <= 0) {
                deferred.cancel()
                activeCalls.remove(key)?.cancel()
            }
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchAndSaveChapter(novelId: String, chapter: ChapterEntity): Result<Unit> {
        val result = fetchAndSaveChapterImpl(novelId, chapter)
        result.exceptionOrNull()?.let { e ->
            if (e !is kotlinx.coroutines.CancellationException) {
                AppLog.log(context, "章節下載失敗", "${chapter.title} (${chapter.url}) ${e::class.java.simpleName}: ${e.message}")
            }
        }
        return result
    }

    private suspend fun fetchAndSaveChapterImpl(novelId: String, chapter: ChapterEntity): Result<Unit> {
        var lastException: Throwable? = null
        val maxAttempts = 3

        for (attempt in 1..maxAttempts) {
            try {
                val cookie = try {
                    android.webkit.CookieManager.getInstance().getCookie(chapter.url)
                } catch (e: Exception) {
                    null
                }

                val requestBuilder = Request.Builder()
                    .url(chapter.url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")

                if (!cookie.isNullOrBlank()) {
                    requestBuilder.header("Cookie", cookie)
                }

                val call = httpClient.newCall(requestBuilder.build())
                activeCalls[Pair(novelId, chapter.chapterIndex)] = call
                call.execute().use { response ->
                    val statusCode = response.code

                    if (statusCode == 429 || statusCode == 502 || statusCode == 503 || statusCode == 504) {
                        // 網站暫時限流 / 忙碌：視為暫時性錯誤，稍後重試
                        throw IllegalStateException("HTTP $statusCode: 網站暫時限流，稍後重試")
                    }
                    if (!response.isSuccessful) {
                        val msg = when (statusCode) {
                            403 -> "HTTP 403: 存取被拒絕（可能有機器人防護）"
                            404 -> "HTTP 404: 找不到該章節網頁"
                            else -> "HTTP 狀態碼 $statusCode"
                        }
                        return Result.failure(IllegalStateException(msg))
                    }

                    val html = response.body?.string().orEmpty()

                    if (html.isBlank()) {
                        return Result.failure(IllegalStateException("網頁內容空白"))
                    }

                    if (html.contains("Enable JavaScript and cookies to continue") ||
                        html.contains("cf-challenge") ||
                        html.contains("captcha") ||
                        html.contains("請開啟 JavaScript")
                    ) {
                        return Result.failure(IllegalStateException("觸發防護驗證頁，無法直接擷取"))
                    }

                    var content = parser.parseChapterContent(html)
                    val paged = parser.isXszj(chapter.url) || parser.isNovel543(chapter.url)
                    if (content.isNotBlank() && paged) {
                        // 長章節分頁（小說之家 ?page=N、稷下書院 {章}_N.html），逐頁抓取後合併
                        val parts = mutableListOf(content)
                        var pageUrl = chapter.url
                        var pageHtml = html
                        var pages = 1
                        val visited = mutableSetOf(chapter.url)
                        while (pages < 100) {
                            val nextUrl = (if (parser.isXszj(chapter.url)) parser.parseXszjNextPageUrl(pageHtml, pageUrl)
                                else parser.parseNovel543NextPageUrl(pageHtml, pageUrl, chapter.url)) ?: break
                            if (!visited.add(nextUrl)) break
                            pageHtml = fetchHtml(nextUrl)
                            pageUrl = nextUrl
                            val part = parser.parseChapterContent(pageHtml)
                            if (part.isNotBlank()) parts.add(part)
                            pages++
                            delay(500)
                        }
                        content = parts.joinToString("\n\n")
                    }
                    if (content.isBlank()) {
                        return Result.failure(IllegalStateException("章節正文解析失敗或內容空白"))
                    }

                    // 驗證成功，存入資料庫
                    chapterDao.saveChapterContent(novelId, chapter.chapterIndex, content)
                    novelDao.refreshDownloadedCount(novelId)
                    return Result.success(Unit)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    throw e // Ensure true cancellation is propagated
                }
                // Note: SocketTimeoutException is a subclass of InterruptedIOException
                // But we don't want to cancel the coroutine for just a network timeout
                lastException = e
                if (attempt < maxAttempts) {
                    val limited = e.message?.startsWith("HTTP 429") == true || e.message?.startsWith("HTTP 50") == true
                    delay(if (limited) 6_000L * attempt else 500L * attempt)
                }
            }
        }
        return Result.failure(lastException ?: IllegalStateException("下載該章節失敗"))
    }

    /**
     * 同步連載小說的最新章節（保留已下載內容，僅增量添加新發布章節）
     */
    suspend fun syncLatestChapters(novelId: String): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val novel = novelDao.getNovelById(novelId) ?: return@withContext Result.failure(IllegalStateException("找不到此作品"))
            val html = fetchHtml(novel.sourceUrl)

            val detail = loadFullDetail(html, novel.sourceUrl)
            if (detail.chapters.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("解析最新章節列表失敗"))
            }
            detail.isFinished?.let { setFinished(novelId, it) }

            val existingChapters = chapterDao.getChapterList(novelId)
            val existingChapterMap = existingChapters.associateBy { it.url }

            val newChapters = detail.chapters.filter { it.url !in existingChapterMap }
            val totalNew = newChapters.size

            // Rewrite all chapters to match the website's correct order (detail.chapters)
            // Existing chapters will keep their downloaded status and content
            // We use Room's withTransaction (or similar) through DB if we want, or just a simple replace here
            // Because the primary key is now (novelId, chapterId), we can update or insert safely without collision on index

            val updatedEntities = detail.chapters.map { parsedChapter ->
                val existing = existingChapterMap[parsedChapter.url]
                if (existing != null) {
                    // Update index if it changed
                    existing.copy(chapterIndex = parsedChapter.index, title = parsedChapter.title)
                } else {
                    ChapterEntity(
                        novelId = novelId,
                        chapterIndex = parsedChapter.index,
                        chapterId = parsedChapter.url,
                        title = parsedChapter.title,
                        url = parsedChapter.url,
                        isDownloaded = false
                    )
                }
            }

            // Doing an upsert for all entities. Because PK is (novelId, chapterId), insert on conflict replace or update works.
            // However, Room Dao does not have an upsert out of the box unless we do insert OR IGNORE then UPDATE.
            // We can just use the provided update and insert methods

            val toInsert = updatedEntities.filter { it.url !in existingChapterMap }
            val toUpdate = updatedEntities.filter {
                val old = existingChapterMap[it.url]
                old != null && (old.chapterIndex != it.chapterIndex || old.title != it.title)
            }

            // Apply DB changes
            if (toInsert.isNotEmpty()) {
                chapterDao.insertChapters(toInsert)
            }
            if (toUpdate.isNotEmpty()) {
                chapterDao.updateChapterMetas(toUpdate)
            }

            // Make sure total chapters matches exactly what we have in DB
            val actualTotal = chapterDao.getChapterCount(novelId)
            novelDao.updateTotalChapters(novelId, actualTotal)

            // Update reading progress index if the current chapter moved
            // (The novel's lastReadChapterIndex should be synced if lastReadChapterId exists)
            val currentNovel = novelDao.getNovelById(novelId)
            if (currentNovel != null && currentNovel.lastReadChapterId != null) {
                val matchingChap = updatedEntities.find { it.chapterId == currentNovel.lastReadChapterId }
                if (matchingChap != null && matchingChap.chapterIndex != currentNovel.lastReadChapterIndex) {
                    novelDao.updateReadingProgress(novelId, currentNovel.lastReadChapterId, matchingChap.title, matchingChap.chapterIndex, currentNovel.lastReadTime)
                }
            }

            AppLog.log(context, "同步完成", "${novel.title}, 新增=$totalNew")
            Result.success(totalNew)
        } catch (e: Exception) {
            AppLog.log(context, "同步失敗", "novel=$novelId, ${e::class.java.simpleName}: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun deleteNovel(novel: NovelEntity) {
        withContext(Dispatchers.IO) {
            cancelDownload(novel.id)

            // Collect keys that belong to this novel
            val keysToCancel = synchronized(inFlightDownloads) {
                inFlightDownloads.keys.filter { it.first == novel.id }
            }

            // Cancel and await active downloads for this novel
            for (key in keysToCancel) {
                val deferred = inFlightDownloads[key]
                if (deferred != null) {
                    deferred.cancel()
                    activeCalls.remove(key)?.cancel()
                    try {
                        deferred.await()
                    } catch (e: Exception) {
                        // ignore CancellationException and others
                    }
                }
            }

            chapterDao.deleteChaptersByNovelId(novel.id)
            novelDao.deleteNovel(novel)
        }
    }

    /**
     * 舊版只存了小說之家長章節的第一頁，一次性重設這些章節為未下載，讓它們重新抓取完整分頁內容。
     */
    suspend fun migrateXszjPagedChapters() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("xszj_paged_fix_v1", false)) return@withContext
        chapterDao.resetXszjDownloads()
        novelDao.refreshAllDownloadedCounts()
        prefs.edit().putBoolean("xszj_paged_fix_v1", true).apply()
    }

    // ---------- 連載中小說：進入 App 時自動更新最新章節 ----------

    private val syncPrefs get() = context.getSharedPreferences("auto_sync_prefs", Context.MODE_PRIVATE)

    private fun setFinished(novelId: String, finished: Boolean) {
        syncPrefs.edit().putBoolean("finished_$novelId", finished).apply()
    }

    fun isFinished(novelId: String): Boolean = syncPrefs.getBoolean("finished_$novelId", false)

    /**
     * 對所有「非完結」的小說同步最新章節。每本小說至少間隔 [minIntervalMs] 才會再次同步，
     * 避免每次開啟 App 都重複請求網站。回傳本次新增的章節總數。
     */
    suspend fun autoSyncOngoingNovels(minIntervalMs: Long = 30 * 60 * 1000L): Int = withContext(Dispatchers.IO) {
        var totalNew = 0
        val now = System.currentTimeMillis()
        AppLog.log(context, "自動更新", "開始檢查連載小說")
        for (novel in novelDao.getAllNovelsList()) {
            if (isFinished(novel.id)) continue
            val last = syncPrefs.getLong("last_sync_${novel.id}", 0L)
            if (now - last < minIntervalMs) continue
            val result = syncLatestChapters(novel.id)
            if (result.isSuccess) {
                totalNew += result.getOrNull() ?: 0
                syncPrefs.edit().putLong("last_sync_${novel.id}", System.currentTimeMillis()).apply()
            }
            delay(3_000L)
        }
        totalNew
    }

    private val browserUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    /** 取出內建瀏覽器已有的 Cookie（含已通過驗證的 Cookie），讓直接連線與瀏覽器看到同樣內容 */
    private fun browserCookies(url: String): String? {
        return try {
            val cm = android.webkit.CookieManager.getInstance()
            val host = try { java.net.URI(url).host.orEmpty() } catch (e: Exception) { "" }
            val urls = mutableListOf(url)
            if (host == "xszj.org" || host.endsWith(".xszj.org")) {
                urls.add("https://xszj.org/")
                urls.add("https://m.xszj.org/")
            }
            urls.mapNotNull { cm.getCookie(it) }.filter { it.isNotBlank() }
                .flatMap { it.split(";") }.map { it.trim() }.filter { it.isNotEmpty() }
                .distinctBy { it.substringBefore('=') }
                .joinToString("; ").ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }

    private fun isVerificationPage(html: String): Boolean =
        (html.contains("验证码") || html.contains("驗證碼")) && html.contains("captcha", ignoreCase = true)

    private fun fetchHtml(url: String): String {
        var lastError: IllegalStateException? = null
        for (attempt in 1..4) {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", browserUserAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            browserCookies(url)?.let { builder.header("Cookie", it) }
            httpClient.newCall(builder.build()).execute().use { response ->
                val code = response.code
                if (code == 429 || code == 502 || code == 503 || code == 504) {
                    // 限流：依 Retry-After（或遞增等待）後重試
                    val retryAfter = response.header("Retry-After")?.toLongOrNull()
                    lastError = IllegalStateException("HTTP $code: $url")
                    if (attempt < 4) {
                        Thread.sleep(((retryAfter ?: (4L * attempt)).coerceIn(1L, 30L)) * 1000L)
                    }
                    return@use
                }
                if (!response.isSuccessful) throw IllegalStateException("HTTP $code: $url")
                val body = response.body?.string() ?: throw IllegalStateException("無法讀取網頁內容")
                if (isVerificationPage(body)) {
                    throw IllegalStateException("網站要求驗證碼，請先在內建瀏覽器完成驗證後再加入書架")
                }
                return body
            }
        }
        throw lastError ?: IllegalStateException("無法讀取網頁內容")
    }

    /**
     * 解析小說資訊與完整章節目錄。小說之家 (xszj.org) 書頁只列部分章節，需另抓分頁目錄。
     */
    private fun loadFullDetail(html: String, url: String): com.novelreader.app.data.parser.ParsedNovelDetail {
        val detail = parser.parseNovelDetail(html, url)
        parser.ixdzsBookUrl(url)?.let { ixBookUrl -> return loadIxdzsToc(detail, ixBookUrl) }
        parser.novel543BookUrl(url)?.let { bookUrl543 ->
            val tocUrl = parser.novel543TocUrl(bookUrl543)
            return try {
                val toc = parser.parseNovel543Toc(fetchHtml(tocUrl), tocUrl)
                if (toc.isEmpty()) {
                    AppLog.log(context, "novel543 目錄解析失敗", "url=$tocUrl")
                    detail
                } else detail.copy(chapters = toc)
            } catch (e: Exception) {
                AppLog.log(context, "novel543 目錄讀取失敗", "url=$tocUrl, ${e::class.java.simpleName}: ${e.message}")
                detail
            }
        }
        val bookUrl = parser.xszjBookUrl(url) ?: return detail

        var firstUrl = parser.xszjTocFirstUrl(bookUrl)
        var firstHtml = fetchHtml(firstUrl)
        var all = collectXszjToc(firstUrl, firstHtml)
        if (all.isEmpty()) {
            // 部分書本本身沒有章節，網站會導向「同名小說章節目錄」（章節實際掛在另一個書號下）
            val altUrl = parser.parseXszjAltTocUrl(firstHtml, firstUrl)
            if (altUrl != null && altUrl != firstUrl) {
                AppLog.log(context, "章節目錄轉向", "$firstUrl -> $altUrl")
                firstUrl = altUrl
                firstHtml = fetchHtml(altUrl)
                all = collectXszjToc(firstUrl, firstHtml)
            }
        }
        if (all.isEmpty()) return detail
        return detail.copy(chapters = all.mapIndexed { i, c -> c.copy(index = i) })
    }

    /** 愛下電子書：書頁只列部分章節，完整目錄以 POST /novel/clist/ (bid=書號) 取得 JSON */
    private fun loadIxdzsToc(
        detail: com.novelreader.app.data.parser.ParsedNovelDetail,
        bookUrl: String
    ): com.novelreader.app.data.parser.ParsedNovelDetail {
        val bid = parser.ixdzsBookId(bookUrl) ?: return detail
        val apiUrl = parser.ixdzsTocApiUrl(bookUrl)
        return try {
            val builder = Request.Builder()
                .url(apiUrl)
                .post(okhttp3.FormBody.Builder().add("bid", bid).build())
                .header("User-Agent", browserUserAgent)
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", bookUrl)
            browserCookies(bookUrl)?.let { builder.header("Cookie", it) }
            val body = httpClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: $apiUrl")
                response.body?.string().orEmpty()
            }
            val chapters = parser.parseIxdzsToc(body, bookUrl)
            if (chapters.isEmpty()) {
                AppLog.log(context, "ixdzs 目錄解析失敗", "url=$apiUrl, 回應前 300 字=${body.take(300)}")
                detail
            } else {
                detail.copy(chapters = chapters)
            }
        } catch (e: Exception) {
            AppLog.log(context, "ixdzs 目錄讀取失敗", "url=$apiUrl, ${e::class.java.simpleName}: ${e.message}")
            detail
        }
    }

    /** 抓取 xszj 所有目錄分頁並合併（頁與頁之間稍作間隔，避免被網站限流） */
    private fun collectXszjToc(firstUrl: String, firstHtml: String): List<com.novelreader.app.data.parser.ParsedChapterInfo> {
        val pageUrls = parser.parseXszjTocPageUrls(firstHtml, firstUrl)
        val seen = mutableSetOf<String>()
        val all = mutableListOf<com.novelreader.app.data.parser.ParsedChapterInfo>()
        for (pageUrl in pageUrls) {
            val pageHtml = if (pageUrl == firstUrl) {
                firstHtml
            } else {
                Thread.sleep(700)
                fetchHtml(pageUrl)
            }
            for (c in parser.parseXszjTocPage(pageHtml, pageUrl)) {
                if (seen.add(c.url)) all.add(c)
            }
        }
        return all
    }

    /**
     * 從網址直接抓取或從 WebView 傳入 HTML 解析並加入書架
     */
    suspend fun importNovelFromUrl(rawUrl: String, htmlContent: String? = null): Result<NovelEntity> = withContext(Dispatchers.IO) {
        try {
            val url = parser.xszjBookUrl(rawUrl) ?: parser.ixdzsBookUrl(rawUrl) ?: parser.novel543BookUrl(rawUrl) ?: rawUrl

            var detailOrNull: com.novelreader.app.data.parser.ParsedNovelDetail? = null
            var failure: Throwable? = null
            try {
                // ixdzs 書頁網址可能帶不同結尾（/read/123、/read/123/），只要不是章節頁就直接用瀏覽器內容
                val sameBookPage = url == rawUrl ||
                    (parser.isIxdzs(rawUrl) && !Regex("/p\\d+\\.html").containsMatchIn(rawUrl)) ||
                    (parser.isNovel543(rawUrl) && url.trimEnd('/') == rawUrl.substringBefore('?').trimEnd('/'))
                val html = if (!htmlContent.isNullOrBlank() && sameBookPage) htmlContent else fetchHtml(url)
                detailOrNull = loadFullDetail(html, url)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failure = e
            }
            // 直接連線失敗或解析不到章節時，改用內建瀏覽器目前看到的頁面內容（至少匯入頁面上列出的章節）
            if ((detailOrNull == null || detailOrNull.chapters.isEmpty()) && !htmlContent.isNullOrBlank()) {
                try {
                    val fallback = parser.parseNovelDetail(htmlContent, rawUrl)
                    if (fallback.chapters.isNotEmpty()) detailOrNull = fallback
                } catch (e: Exception) {
                    if (failure == null) failure = e
                }
            }
            val detail = detailOrNull
            if (detail == null || detail.chapters.isEmpty()) {
                val reason = failure?.message?.let { "（$it）" } ?: ""
                AppLog.log(context, "匯入失敗", "url=$rawUrl, html=${htmlContent?.length ?: 0}字, 原因=${failure?.message ?: "解析不到章節"}")
                return@withContext Result.failure(IllegalStateException("找不到章節清單$reason，請確認網址或透過內建瀏覽器驗證後匯入"))
            }

            val novelId = hashUrl(url)
            detail.isFinished?.let { setFinished(novelId, it) }
            val existingNovel = novelDao.getNovelById(novelId)
            val finalNovel: NovelEntity

            if (existingNovel != null) {
                // 如果已經存在，則更新資訊，並觸發同步合併章節，不要清除進度
                finalNovel = existingNovel.copy(
                    title = detail.title.ifBlank { existingNovel.title },
                    author = detail.author.ifBlank { existingNovel.author },
                    coverUrl = detail.coverUrl.ifBlank { existingNovel.coverUrl },
                    intro = detail.intro.ifBlank { existingNovel.intro }
                )
                novelDao.updateNovel(finalNovel)

                // 共用 sync 的章節更新邏輯（不需要發送網路請求）
                val existingChapters = chapterDao.getChapterList(novelId)
                val existingChapterMap = existingChapters.associateBy { it.url }
                val updatedEntities = detail.chapters.map { parsedChapter ->
                    val existing = existingChapterMap[parsedChapter.url]
                    if (existing != null) {
                        existing.copy(chapterIndex = parsedChapter.index, title = parsedChapter.title)
                    } else {
                        ChapterEntity(
                            novelId = novelId,
                            chapterIndex = parsedChapter.index,
                            chapterId = parsedChapter.url,
                            title = parsedChapter.title,
                            url = parsedChapter.url,
                            isDownloaded = false
                        )
                    }
                }

                val toInsert = updatedEntities.filter { it.url !in existingChapterMap }
                val toUpdate = updatedEntities.filter {
                val old = existingChapterMap[it.url]
                old != null && (old.chapterIndex != it.chapterIndex || old.title != it.title)
            }

                if (toInsert.isNotEmpty()) {
                    chapterDao.insertChapters(toInsert)
                }
                if (toUpdate.isNotEmpty()) {
                    chapterDao.updateChapterMetas(toUpdate)
                }

                val actualTotal = chapterDao.getChapterCount(novelId)
                novelDao.updateTotalChapters(novelId, actualTotal)

                // 同步閱讀進度
                if (finalNovel.lastReadChapterId != null) {
                    val matchingChap = updatedEntities.find { it.chapterId == finalNovel.lastReadChapterId }
                    if (matchingChap != null && matchingChap.chapterIndex != finalNovel.lastReadChapterIndex) {
                        novelDao.updateReadingProgress(novelId, finalNovel.lastReadChapterId, matchingChap.title, matchingChap.chapterIndex, finalNovel.lastReadTime)
                    }
                }
                novelDao.refreshDownloadedCount(novelId)

            } else {
                // 完全新加入
                finalNovel = NovelEntity(
                    id = novelId,
                    title = detail.title.ifBlank { "未命名作品" },
                    author = detail.author,
                    coverUrl = detail.coverUrl,
                    intro = detail.intro,
                    sourceUrl = url,
                    totalChapters = detail.chapters.size,
                    downloadedChapters = 0
                )
                novelDao.insertNovel(finalNovel)
                val chapterEntities = detail.chapters.map {
                    ChapterEntity(
                        novelId = novelId,
                        chapterIndex = it.index,
                        chapterId = it.url,
                        title = it.title,
                        url = it.url,
                        isDownloaded = false
                    )
                }
                chapterDao.insertChapters(chapterEntities)
            }

            AppLog.log(context, "匯入成功", "${finalNovel.title}, 章節=${detail.chapters.size}, url=$url")
            Result.success(finalNovel)
        } catch (e: Exception) {
            AppLog.log(context, "匯入例外", "url=$rawUrl, ${e::class.java.simpleName}: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * 發動背景整部下載
     */
    fun startDownloadAllChapters(novelId: String) {
        val workRequest = OneTimeWorkRequestBuilder<NovelDownloadWorker>()
            .setInputData(workDataOf("NOVEL_ID" to novelId))
            .addTag("DOWNLOAD_$novelId")
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(
                BackoffPolicy.LINEAR,
                10,
                java.util.concurrent.TimeUnit.SECONDS
            )
            .build()

        // Use KEEP so we don't start duplicate jobs for the same novel.
        workManager.enqueueUniqueWork(
            "DOWNLOAD_$novelId",
            ExistingWorkPolicy.KEEP,
            workRequest
        )
    }

    fun cancelDownload(novelId: String) {
        workManager.cancelUniqueWork("DOWNLOAD_$novelId")
    }

    fun getDownloadWorkInfo(novelId: String): Flow<List<WorkInfo>> {
        return workManager.getWorkInfosForUniqueWorkFlow("DOWNLOAD_$novelId")
    }

    private fun hashUrl(url: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digested = md.digest(url.toByteArray())
        return digested.joinToString("") { "%02x".format(it) }
    }
}
