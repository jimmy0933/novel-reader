package com.novelreader.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import com.novelreader.app.MainActivity
import com.novelreader.app.R
import com.novelreader.app.tts.ReadAloudService

/**
 * 桌面 2×1 小工具：顯示目前（或最近）朗讀的小說，並可一鍵播放 / 暫停。
 *
 * - 閱讀頁開著時：按鈕直接控制朗讀（與通知列按鈕相同）。
 * - 閱讀頁沒開時：按播放會開啟 App 進入該小說的閱讀頁，從上次的位置開始朗讀。
 */
class NowPlayingWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        render(context, manager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TOGGLE) {
            val listener = ReadAloudService.listener
            if (listener != null) {
                val main = Handler(Looper.getMainLooper())
                main.post { if (playing) listener.onPause() else listener.onPlay() }
            } else {
                // 閱讀頁已不在（例如 App 被系統關掉）：改為開啟閱讀頁並朗讀
                try {
                    context.startActivity(openReaderIntent(context, prefs(context).getString(KEY_NOVEL_ID, null), true))
                } catch (_: Exception) { }
                refresh(context)
            }
            return
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val EXTRA_NOVEL_ID = "com.novelreader.app.widget.NOVEL_ID"
        const val EXTRA_AUTO_READ = "com.novelreader.app.widget.AUTO_READ"

        private const val ACTION_TOGGLE = "com.novelreader.app.widget.TOGGLE"
        private const val PREFS = "now_playing_widget"
        private const val KEY_NOVEL_ID = "novel_id"
        private const val KEY_NOVEL_TITLE = "novel_title"
        private const val KEY_CHAPTER_TITLE = "chapter_title"
        private const val KEY_BG_OPACITY = "bg_opacity"
        const val DEFAULT_BG_OPACITY = 90

        /** 背景不透明度（0 = 全透明，100 = 不透明） */
        fun getBackgroundOpacity(context: Context): Int =
            prefs(context).getInt(KEY_BG_OPACITY, DEFAULT_BG_OPACITY).coerceIn(0, 100)

        fun setBackgroundOpacity(context: Context, percent: Int) {
            prefs(context).edit().putInt(KEY_BG_OPACITY, percent.coerceIn(0, 100)).apply()
            refresh(context)
        }

        /** 是否正在朗讀（只存在記憶體中：App 重啟後一律視為未播放） */
        @Volatile private var playing = false

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /** 進入閱讀頁時記下目前的小說 */
        fun setCurrentNovel(context: Context, novelId: String, title: String, chapterTitle: String?) {
            val editor = prefs(context).edit()
                .putString(KEY_NOVEL_ID, novelId)
                .putString(KEY_NOVEL_TITLE, title)
            if (chapterTitle != null) editor.putString(KEY_CHAPTER_TITLE, chapterTitle)
            editor.apply()
            refresh(context)
        }

        /** 朗讀狀態或章節改變時呼叫 */
        fun setPlayback(context: Context, chapterTitle: String?, isPlaying: Boolean) {
            playing = isPlaying
            if (!chapterTitle.isNullOrBlank()) {
                prefs(context).edit().putString(KEY_CHAPTER_TITLE, chapterTitle).apply()
            }
            refresh(context)
        }

        /** App 啟動時重設為未播放 */
        fun resetPlayback(context: Context) {
            playing = false
            refresh(context)
        }

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = try {
                manager.getAppWidgetIds(ComponentName(context, NowPlayingWidget::class.java))
            } catch (_: Exception) {
                return
            }
            if (ids.isNotEmpty()) render(context, manager, ids)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val p = prefs(context)
            val novelId = p.getString(KEY_NOVEL_ID, null)
            val title = p.getString(KEY_NOVEL_TITLE, null)
            val chapter = p.getString(KEY_CHAPTER_TITLE, null)
            val readerOpen = ReadAloudService.listener != null
            val isPlaying = playing && readerOpen

            val views = RemoteViews(context.packageName, R.layout.widget_now_playing)
            val opacity = p.getInt(KEY_BG_OPACITY, DEFAULT_BG_OPACITY).coerceIn(0, 100)
            views.setInt(R.id.widget_bg, "setImageAlpha", opacity * 255 / 100)
            if (novelId == null || title.isNullOrBlank()) {
                views.setTextViewText(R.id.widget_title, "小說閱讀器")
                views.setTextViewText(R.id.widget_subtitle, "尚未閱讀小說")
            } else {
                views.setTextViewText(R.id.widget_title, title)
                val sub = when {
                    isPlaying -> "朗讀中・${chapter.orEmpty()}"
                    !chapter.isNullOrBlank() -> chapter
                    else -> "按播放開始朗讀"
                }
                views.setTextViewText(R.id.widget_subtitle, sub.trimEnd('・'))
            }
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (isPlaying) R.drawable.ic_tts_pause else R.drawable.ic_tts_play
            )
            views.setContentDescription(R.id.widget_play_pause, if (isPlaying) "暫停" else "播放")

            // 點文字：開啟閱讀頁（不自動朗讀）
            views.setOnClickPendingIntent(
                R.id.widget_info,
                PendingIntent.getActivity(
                    context, 1, openReaderIntent(context, novelId, false),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            // 播放鈕：閱讀頁開著就直接控制朗讀；否則開啟閱讀頁並開始朗讀
            val buttonIntent = if (readerOpen) {
                PendingIntent.getBroadcast(
                    context, 2,
                    Intent(context, NowPlayingWidget::class.java).setAction(ACTION_TOGGLE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getActivity(
                    context, 3, openReaderIntent(context, novelId, novelId != null),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            views.setOnClickPendingIntent(R.id.widget_play_pause, buttonIntent)

            manager.updateAppWidget(ids, views)
        }

        private fun openReaderIntent(context: Context, novelId: String?, autoRead: Boolean): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = if (autoRead) "com.novelreader.app.widget.READ_ALOUD" else "com.novelreader.app.widget.OPEN"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (novelId != null) {
                    putExtra(EXTRA_NOVEL_ID, novelId)
                    putExtra(EXTRA_AUTO_READ, autoRead)
                }
            }
    }
}
