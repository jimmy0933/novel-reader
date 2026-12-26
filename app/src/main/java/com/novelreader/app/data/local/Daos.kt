package com.novelreader.app.data.local

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface NovelDao {
    @Query("SELECT * FROM novels ORDER BY lastReadTime DESC")
    fun getAllNovelsFlow(): Flow<List<NovelEntity>>

    @Query("SELECT * FROM novels")
    suspend fun getAllNovelsList(): List<NovelEntity>

    @Query("SELECT * FROM novels WHERE id = :novelId")
    suspend fun getNovelById(novelId: String): NovelEntity?

    @Query("SELECT * FROM novels WHERE id = :novelId")
    fun getNovelFlow(novelId: String): Flow<NovelEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNovel(novel: NovelEntity)

    @Update
    suspend fun updateNovel(novel: NovelEntity)

    @Delete
    suspend fun deleteNovel(novel: NovelEntity)

    @Query("UPDATE novels SET lastReadChapterId = :chapterId, lastReadChapterTitle = :title, lastReadChapterIndex = :chapterIndex, lastReadTime = :time WHERE id = :novelId")
    suspend fun updateReadingProgress(novelId: String, chapterId: String, title: String, chapterIndex: Int, time: Long = System.currentTimeMillis())

    @Query("UPDATE novels SET totalChapters = :total WHERE id = :novelId")
    suspend fun updateTotalChapters(novelId: String, total: Int)

    @Query("UPDATE novels SET downloadedChapters = (SELECT COUNT(*) FROM chapters WHERE novelId = :novelId AND isDownloaded = 1) WHERE id = :novelId")
    suspend fun refreshDownloadedCount(novelId: String)

    @Query("UPDATE novels SET downloadedChapters = (SELECT COUNT(*) FROM chapters WHERE chapters.novelId = novels.id AND chapters.isDownloaded = 1)")
    suspend fun refreshAllDownloadedCounts()
}

@Dao
interface ChapterDao {
    /** 章節目錄。不讀內文（content 一律為 null），避免整本書載入記憶體；內文請用 [getChapterFlow] 或 [getChapterByIndex] */
    @Query("SELECT novelId, chapterIndex, chapterId, title, url, NULL AS content, isDownloaded FROM chapters WHERE novelId = :novelId ORDER BY chapterIndex ASC")
    fun getChapterListFlow(novelId: String): Flow<List<ChapterEntity>>

    /** 同 [getChapterListFlow]，content 一律為 null，不可拿來整筆寫回資料庫 */
    @Query("SELECT novelId, chapterIndex, chapterId, title, url, NULL AS content, isDownloaded FROM chapters WHERE novelId = :novelId ORDER BY chapterIndex ASC")
    suspend fun getChapterList(novelId: String): List<ChapterEntity>

    @Query("SELECT COUNT(*) FROM chapters WHERE novelId = :novelId")
    suspend fun getChapterCount(novelId: String): Int

    @Query("SELECT * FROM chapters WHERE novelId = :novelId AND chapterIndex = :index LIMIT 1")
    fun getChapterFlow(novelId: String, index: Int): Flow<ChapterEntity?>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId ORDER BY chapterIndex ASC")
    suspend fun getChapters(novelId: String): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId AND chapterIndex = :index")
    suspend fun getChapterByIndex(novelId: String, index: Int): ChapterEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Query("UPDATE chapters SET chapterIndex = :index, title = :title WHERE novelId = :novelId AND chapterId = :chapterId")
    suspend fun updateChapterMeta(novelId: String, chapterId: String, index: Int, title: String)

    @Query("UPDATE chapters SET chapterId = :newId, url = :newId WHERE novelId = :novelId AND chapterId = :oldId")
    suspend fun renameChapter(novelId: String, oldId: String, newId: String)

    /** 只刪除未下載的章節 */
    @Query("DELETE FROM chapters WHERE novelId = :novelId AND chapterId = :chapterId AND isDownloaded = 0")
    suspend fun deleteUndownloadedChapter(novelId: String, chapterId: String)

    /**
     * 一次套用同步結果，中途失敗則全部不變。
     * 既有章節只更新順序、標題與網址，不碰內文與下載狀態（同步期間可能剛好有章節下載完成）。
     */
    @Transaction
    suspend fun applySync(
        novelId: String,
        renamed: Map<String, String>,
        toDelete: List<ChapterEntity>,
        toInsert: List<ChapterEntity>,
        toUpdate: List<ChapterEntity>
    ) {
        for (c in toDelete) deleteUndownloadedChapter(novelId, c.chapterId)
        for ((oldId, newId) in renamed) renameChapter(novelId, oldId, newId)
        insertChapters(toInsert)
        for (c in toUpdate) updateChapterMeta(novelId, c.chapterId, c.chapterIndex, c.title)
    }

    /** 以 chapterId 而非章節編號存檔：下載期間目錄可能重新編號 */
    @Query("UPDATE chapters SET content = :content, isDownloaded = 1 WHERE novelId = :novelId AND chapterId = :chapterId")
    suspend fun saveChapterContent(novelId: String, chapterId: String, content: String)

    @Query("SELECT COUNT(*) FROM chapters WHERE novelId = :novelId AND isDownloaded = 1")
    fun getDownloadedCountFlow(novelId: String): Flow<Int>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId AND isDownloaded = 0 ORDER BY chapterIndex ASC")
    suspend fun getPendingDownloadChapters(novelId: String): List<ChapterEntity>

    @Query("UPDATE chapters SET isDownloaded = 0, content = NULL WHERE novelId IN (SELECT id FROM novels WHERE sourceUrl LIKE '%xszj.org%')")
    suspend fun resetXszjDownloads()

    @Query("DELETE FROM chapters WHERE novelId = :novelId")
    suspend fun deleteChaptersByNovelId(novelId: String)

    @Transaction
    suspend fun replaceAllChapters(novelId: String, newChapters: List<ChapterEntity>) {
        // Here we could just delete and insert, but we want to retain downloaded content.
        // It's safer to let Repository handle it outside of a transaction or by providing an update.
        // For actual room transactions we can just wrap the operation.
    }
}
