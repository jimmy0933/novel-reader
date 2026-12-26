package com.novelreader.app

import com.novelreader.app.data.parser.UniversalNovelParser
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterOrderTest {
    private fun order(vararg titles: String): List<String> {
        // 相同標題使用相同網址，模擬「最新章節」區塊與完整目錄重複
        val items = titles.joinToString("") { "<li><a href='http://t/chapter/${it.hashCode()}'>$it</a></li>" }
        return UniversalNovelParser().parseNovelDetail("<ul id='chapter-list'>$items</ul>", "http://t/").chapters.map { it.title }
    }

    @Test
    fun keepsPrologueFirst() =
        assertEquals(listOf("序章 開始", "第1章 a", "第2章 b"), order("序章 開始", "第1章 a", "第2章 b"))

    @Test
    fun keepsVolumesTogether() {
        val volumes = listOf("第一卷 第1章", "第一卷 第2章", "第二卷 第1章", "第二卷 第2章")
        assertEquals(volumes, order(*volumes.toTypedArray()))
        val extras = listOf("第5章 a", "第6章 b", "番外 第1章", "番外 第2章")
        assertEquals(extras, order(*extras.toTypedArray()))
    }

    @Test
    fun reversesDescendingList() =
        assertEquals(listOf("序章 x", "第1章 a", "第2章 b", "第3章 c"), order("第3章 c", "第2章 b", "第1章 a", "序章 x"))

    @Test
    fun ignoresLatestBlockAroundFullList() {
        val full = listOf("第1章 a", "第2章 b", "第3章 c", "第4章 d", "第5章 e")
        assertEquals(full, order("第5章 e", "第4章 d", *full.toTypedArray()))
        assertEquals(full, order(*full.toTypedArray(), "第5章 e", "第4章 d"))
    }
}
