package com.novelreader.app.data.repository

import com.novelreader.app.data.local.ChapterEntity
import com.novelreader.app.data.parser.ParsedChapterInfo

/** 將網站最新目錄併入書架上既有的章節 */
object ChapterMerger {

    /** 新目錄至少要有既有章節數的這個比例，否則視為沒抓完整 */
    private const val MIN_SIZE_RATIO = 0.8

    class Plan(
        /** 合併後的完整目錄，chapterIndex 由 0 連續編號、不重複 */
        val chapters: List<ChapterEntity>,
        val toInsert: List<ChapterEntity>,
        /** 既有章節中順序或標題有變的 */
        val toUpdate: List<ChapterEntity>,
        /** 網址改變但確定是同一章：舊 chapterId → 新 chapterId（網址） */
        val renamed: Map<String, String>,
        /** 網站已移除、也沒有下載過的章節 */
        val toDelete: List<ChapterEntity>
    )

    /**
     * 新目錄明顯比既有章節少（多半是只抓到「最新幾章」）時回傳 null，此時不應更動既有章節。
     * 網站已移除的章節若下載過或是 [lastReadChapterId]，會保留在原本的前一章之後。
     */
    fun merge(
        novelId: String,
        existing: List<ChapterEntity>,
        parsed: List<ParsedChapterInfo>,
        lastReadChapterId: String?
    ): Plan? {
        // 舊版可能留下編號重複的章節，以不重複的編號數當作原本的章數
        val existingSize = existing.distinctBy { it.chapterIndex }.size
        if (parsed.isEmpty() || parsed.size < existingSize * MIN_SIZE_RATIO) return null

        val parsedUrls = parsed.mapTo(HashSet()) { it.url }
        val existingByUrl = existing.associateBy { it.url }
        val missing = existing.filter { it.url !in parsedUrls }

        // 網址換了但標題相同（且兩邊都唯一）：視為同一章，沿用已下載的內文
        val newByTitle = parsed.filter { it.url !in existingByUrl }.groupBy { it.title }
        val renamed = HashMap<String, String>()
        val renamedFrom = HashMap<String, ChapterEntity>()
        for ((title, olds) in missing.groupBy { it.title }) {
            val target = newByTitle[title]?.singleOrNull() ?: continue
            val old = olds.singleOrNull() ?: continue
            renamed[old.chapterId] = target.url
            renamedFrom[target.url] = old
        }

        val merged = ArrayList<ChapterEntity>(parsed.size)
        val insertedIds = HashSet<String>()
        for (p in parsed) {
            val old = existingByUrl[p.url]
                ?: renamedFrom[p.url]?.copy(chapterId = p.url, url = p.url)
            if (old == null) insertedIds.add(p.url)
            merged.add(
                old?.copy(title = p.title)
                    ?: ChapterEntity(novelId = novelId, chapterIndex = 0, chapterId = p.url, title = p.title, url = p.url)
            )
        }

        val (kept, removed) = missing.filter { it.chapterId !in renamed }
            .partition { it.isDownloaded || it.chapterId == lastReadChapterId }
        if (kept.isNotEmpty()) {
            val order = existing.sortedBy { it.chapterIndex }
            for (c in order) {
                if (kept.none { it.chapterId == c.chapterId }) continue
                val previous = order.getOrNull(order.indexOf(c) - 1)
                val previousId = previous?.let { renamed[it.chapterId] ?: it.chapterId }
                merged.add(merged.indexOfFirst { it.chapterId == previousId } + 1, c)
            }
        }

        val result = merged.mapIndexed { i, c -> c.copy(chapterIndex = i) }
        val existingById = existing.associateBy { renamed[it.chapterId] ?: it.chapterId }
        return Plan(
            chapters = result,
            toInsert = result.filter { it.chapterId in insertedIds },
            toUpdate = result.filter {
                val old = existingById[it.chapterId]
                old != null && (old.chapterIndex != it.chapterIndex || old.title != it.title)
            },
            renamed = renamed,
            toDelete = removed
        )
    }
}
