package com.novelreader.app

import com.novelreader.app.data.download.DownloadFailures
import com.novelreader.app.data.download.isTemporaryDownloadError
import org.junit.Assert.*
import org.junit.Test

class DownloadFailuresTest {
    private fun http(message: String) = IllegalStateException(message)

    @Test
    fun onlyTemporaryErrorsAreRetried() {
        assertTrue(isTemporaryDownloadError(java.net.SocketTimeoutException()))
        assertTrue(isTemporaryDownloadError(http("HTTP 503: x")))
        assertTrue(isTemporaryDownloadError(http("HTTP 狀態碼 520")))
        assertFalse(isTemporaryDownloadError(http("HTTP 404: x")))
        assertFalse(isTemporaryDownloadError(http("章節正文解析失敗或內容空白")))
        assertFalse(isTemporaryDownloadError(null))
    }

    @Test
    fun givesUpOnlyOnPermanentErrors() {
        val f = DownloadFailures()
        repeat(5) { f.onFailure("net", java.io.IOException()) }
        assertFalse(f.isGivenUp("net"))
        f.onFailure("gone", http("HTTP 404: x"))
        assertFalse(f.isGivenUp("gone"))
        f.onFailure("gone", http("HTTP 404: x"))
        assertTrue(f.isGivenUp("gone"))
    }

    @Test
    fun stopsWhenSiteKeepsRefusing() {
        val f = DownloadFailures()
        repeat(9) { f.onFailure("c$it", http("HTTP 403: x")) }
        assertFalse(f.isBlocked)
        f.onSuccess("ok")
        repeat(9) { f.onFailure("c$it", http("觸發防護驗證頁，無法直接擷取")) }
        assertFalse(f.isBlocked)
        f.onFailure("last", http("HTTP 403: x"))
        assertTrue(f.isBlocked)
    }
}
