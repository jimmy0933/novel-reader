package com.novelreader.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.novelreader.app.data.local.AppDatabase
import com.novelreader.app.data.local.ChapterEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChapterListTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun listOmitsContent_andMetaUpdateKeepsDownloadedText() = runBlocking {
        val dao = db.chapterDao()
        dao.insertChapters(listOf(ChapterEntity("n", 0, "c0", "Old", "u0")))
        val listed = dao.getChapterList("n").single()

        // 同步讀出目錄之後、寫回之前，章節剛好下載完成
        dao.saveChapterContent("n", "c0", "text")
        assertNull(dao.getChapterList("n").single().content)
        assertTrue(dao.getChapterList("n").single().isDownloaded)

        dao.applySync("n", emptyMap(), listOf(listed), emptyList(), listOf(listed.copy(chapterIndex = 3, title = "New")))
        val saved = dao.getChapterByIndex("n", 3)!!
        assertEquals("New", saved.title)
        assertEquals("text", saved.content)
        assertTrue(saved.isDownloaded)
    }
}
