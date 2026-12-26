package com.novelreader.app

import android.content.Context
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.novelreader.app.data.local.AppDatabase
import com.novelreader.app.data.local.ChapterEntity
import com.novelreader.app.data.local.NovelEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** App 在閱讀頁被系統關掉後重新開啟，要回到原本的書與章節，而不是停在書架 */
@RunWith(RobolectricTestRunner::class)
class ReopenReaderTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val novelId = "reopen_test"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_reader_novel", novelId).putBoolean("xszj_paged_fix_v1", true).commit()
        // 完結的書不會自動同步，測試不需要網路
        context.getSharedPreferences("auto_sync_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("finished_$novelId", true).commit()
        runBlocking {
            withContext(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(context)
                db.clearAllTables()
                db.novelDao().insertNovel(
                    NovelEntity(novelId, "Book", "", "", "", "http://test/book", lastReadChapterIndex = 1, totalChapters = 2)
                )
                db.chapterDao().insertChapters((0..1).map {
                    ChapterEntity(novelId, it, "http://test/$it", "Title $it", "http://test/$it", "Body of chapter $it", true)
                })
            }
        }
    }

    @Test
    fun reopensLastReadChapter() {
        // 模擬冷啟動時資料庫較慢：查詢期間畫面會先重組好幾次，跳轉不可因此被取消
        val db = AppDatabase.getDatabase(ApplicationProvider.getApplicationContext())
        val databaseReady = CountDownLatch(1)
        repeat(8) { db.queryExecutor.execute { databaseReady.await(30, TimeUnit.SECONDS) } }

        ActivityScenario.launch(MainActivity::class.java).use {
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            databaseReady.countDown()
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("Body of chapter 1").fetchSemanticsNodes().isNotEmpty()
            }

            // 閱讀中同步把兩章對調編號：畫面要留在原本那一章
            runBlocking {
                val list = db.chapterDao().getChapterList(novelId)
                db.chapterDao().applySync(
                    novelId, emptyMap(), emptyList(), emptyList(), list.map { it.copy(chapterIndex = 1 - it.chapterIndex) }
                )
            }
            repeat(20) {
                Thread.sleep(50)
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("Body of chapter 1").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Body of chapter 0").fetchSemanticsNodes().isEmpty()
            }
        }
    }
}
