package com.novelreader.app.utils

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 應用程式記錄：匯入、同步、下載失敗等重要事件，供「設定 → 診斷記錄」查看與複製。
 * 檔案超過上限時只保留最新的部分。
 */
object AppLog {
    private const val FILE_NAME = "app_log.txt"
    private const val MAX_BYTES = 200_000L
    private const val KEEP_LINES = 1500
    private val lock = Any()

    fun log(context: Context, tag: String, message: String) {
        try {
            synchronized(lock) {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                file.appendText("[$time] $tag: ${message.replace('\n', ' ')}\n")
                if (file.length() > MAX_BYTES) {
                    val lines = file.readLines()
                    file.writeText(lines.takeLast(KEEP_LINES).joinToString("\n", postfix = "\n"))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun read(context: Context): String = try {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) file.readText() else ""
        }
    } catch (e: Exception) {
        "讀取記錄失敗: ${e.message}"
    }

    fun clear(context: Context) {
        try {
            synchronized(lock) {
                File(context.applicationContext.filesDir, FILE_NAME).delete()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** 組合要顯示 / 複製的完整報告：裝置資訊 + 應用記錄 + 下載診斷記錄，最多保留最新 [maxLines] 行 */
    fun buildReport(context: Context, maxLines: Int = 400): String {
        val pkg = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: Exception) {
            null
        }
        val header = buildString {
            appendLine("=== 小說閱讀器 診斷報告 ===")
            appendLine("版本: ${pkg?.versionName ?: "?"} (${pkg?.let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() } ?: "?"})")
            appendLine("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            appendLine("裝置: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            appendLine("時間: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}")
        }
        val appLines = read(context).lines().filter { it.isNotBlank() }.takeLast(maxLines)
        val downloadLines = DiagnosticLogger.readLogs(context).lines().filter { it.isNotBlank() && it != "無診斷記錄。" }.takeLast(maxLines / 2)
        return buildString {
            append(header)
            appendLine()
            appendLine("--- 應用記錄 (最新 ${appLines.size} 行) ---")
            if (appLines.isEmpty()) appendLine("（無）") else appLines.forEach { appendLine(it) }
            appendLine()
            appendLine("--- 下載診斷 (最新 ${downloadLines.size} 行) ---")
            if (downloadLines.isEmpty()) appendLine("（無）") else downloadLines.forEach { appendLine(it) }
        }
    }
}
