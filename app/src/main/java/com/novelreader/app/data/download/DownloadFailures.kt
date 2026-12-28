package com.novelreader.app.data.download

/** 斷網、逾時、網站限流或伺服器暫時出錯，過一會可能恢復的錯誤 */
fun isTemporaryDownloadError(error: Throwable?): Boolean {
    if (error is java.io.IOException || error is kotlinx.coroutines.CancellationException) return true
    val code = httpCode(error) ?: return false
    return code == 408 || code == 429 || code in 500..599
}

/** 網站拒絕存取或要求驗證 */
internal fun isBlockedError(error: Throwable?): Boolean {
    val message = error?.message ?: return false
    return httpCode(error) == 403 || message.contains("防護驗證") || message.contains("要求驗證碼")
}

private fun httpCode(error: Throwable?): Int? =
    error?.message?.let { Regex("^HTTP\\D{0,8}(\\d{3})").find(it) }?.groupValues?.get(1)?.toIntOrNull()

/** 記錄整本下載時各章的失敗，決定哪些章節不必再試、何時該整個停下來 */
class DownloadFailures {
    private val permanentCounts = HashMap<String, Int>()
    private var blockedInARow = 0

    /** 連續多章都被網站拒絕：繼續抓只會讓封鎖更久 */
    val isBlocked: Boolean get() = blockedInARow >= MAX_BLOCKED_IN_A_ROW

    fun onSuccess(chapterId: String) {
        permanentCounts.remove(chapterId)
        blockedInARow = 0
    }

    fun onFailure(chapterId: String, error: Throwable?) {
        blockedInARow = if (isBlockedError(error)) blockedInARow + 1 else 0
        if (!isTemporaryDownloadError(error)) {
            permanentCounts[chapterId] = (permanentCounts[chapterId] ?: 0) + 1
        }
    }

    /** 不是網路問題而失敗兩次的章節，再試也抓不到 */
    fun isGivenUp(chapterId: String): Boolean = (permanentCounts[chapterId] ?: 0) >= MAX_PERMANENT_TRIES

    companion object {
        const val MAX_PERMANENT_TRIES = 2
        const val MAX_BLOCKED_IN_A_ROW = 10
    }
}
