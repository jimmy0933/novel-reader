package com.novelreader.app

import com.novelreader.app.data.local.ChapterEntity
import com.novelreader.app.data.parser.ParsedChapterInfo
import com.novelreader.app.data.repository.ChapterMerger
import com.novelreader.app.ui.isTemporaryDownloadError
import org.junit.Assert.*
import org.junit.Test

class ChapterMergerTest {
    private fun old(index: Int, url: String, title: String = url, downloaded: Boolean = false) =
        ChapterEntity("n", index, url, title, url, isDownloaded = downloaded)

    private fun site(vararg urls: String) = urls.mapIndexed { i, u -> ParsedChapterInfo(u, u, i) }

    @Test
    fun rejectsPartialToc() {
        assertNull(ChapterMerger.merge("n", (0..5).map { old(it, "u$it") }, site("u4", "u5"), null))
    }

    @Test
    fun repairsDuplicateIndexesLeftByOldVersions() {
        val broken = listOf(old(0, "u0"), old(0, "u4"), old(1, "u1"), old(1, "u5"), old(2, "u2"), old(3, "u3"))
        val plan = ChapterMerger.merge("n", broken, site("u0", "u1", "u2", "u3", "u4", "u5"), null)!!
        assertEquals(listOf("u0", "u1", "u2", "u3", "u4", "u5"), plan.chapters.map { it.url })
        assertEquals((0..5).toList(), plan.chapters.map { it.chapterIndex })
        assertEquals(listOf("u4", "u5"), plan.toUpdate.map { it.url })
        assertTrue(plan.toInsert.isEmpty())
    }

    @Test
    fun removedChapters_keepDownloadedAndLastRead() {
        val existing = listOf(
            old(0, "u0"), old(1, "gone"), old(2, "saved", downloaded = true), old(3, "reading"), old(4, "u4"), old(5, "u5")
        )
        val plan = ChapterMerger.merge("n", existing, site("u0", "u4", "u5", "u6", "u7"), "reading")!!
        assertEquals(listOf("gone"), plan.toDelete.map { it.url })
        assertEquals(setOf("u0", "saved", "reading", "u4", "u5", "u6", "u7"), plan.chapters.map { it.url }.toSet())
        assertTrue(plan.chapters.indexOfFirst { it.url == "saved" } < plan.chapters.indexOfFirst { it.url == "reading" })
        assertEquals(plan.chapters.indices.toList(), plan.chapters.map { it.chapterIndex })
    }

    @Test
    fun changedUrlsKeepDownloadedChapter() {
        val existing = listOf(old(0, "a0", "第1章", true), old(1, "a1", "第2章"))
        val parsed = listOf(ParsedChapterInfo("第1章", "b0", 0), ParsedChapterInfo("第2章", "b1", 1), ParsedChapterInfo("第3章", "b2", 2))
        val plan = ChapterMerger.merge("n", existing, parsed, "a1")!!
        assertEquals(mapOf("a0" to "b0", "a1" to "b1"), plan.renamed)
        assertEquals(listOf("b2"), plan.toInsert.map { it.url })
        assertEquals(3, plan.chapters.size)
        assertTrue(plan.chapters[0].isDownloaded)
        assertTrue(plan.toUpdate.isEmpty() && plan.toDelete.isEmpty())
    }

    @Test
    fun onlyTemporaryErrorsAreRetried() {
        assertTrue(isTemporaryDownloadError(java.net.SocketTimeoutException()))
        assertTrue(isTemporaryDownloadError(IllegalStateException("HTTP 503: x")))
        assertFalse(isTemporaryDownloadError(IllegalStateException("HTTP 404: x")))
        assertFalse(isTemporaryDownloadError(null))
    }
}
