package com.novelreader.app

import android.app.Application
import com.novelreader.app.data.local.AppDatabase
import com.novelreader.app.data.repository.NovelRepository

class NovelApplication : Application() {
    val database: AppDatabase by lazy { AppDatabase.getDatabase(this) }
    val repository: NovelRepository by lazy { NovelRepository(this) }

    override fun onCreate() {
        super.onCreate()
        // 程序剛啟動不可能正在朗讀：桌面小工具重設為「播放」狀態
        com.novelreader.app.widget.NowPlayingWidget.resetPlayback(this)
    }
}
