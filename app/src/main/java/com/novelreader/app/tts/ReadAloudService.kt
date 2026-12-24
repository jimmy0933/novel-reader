package com.novelreader.app.tts

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.novelreader.app.R

/**
 * 朗讀時的前景服務：
 * - 在通知列與鎖定畫面顯示「上一章 / 播放‧暫停 / 下一章 / 關閉」按鈕
 * - 讓 App 在鎖屏或切到背景時不被系統凍結，可以自動接著唸下一章
 *
 * 實際朗讀仍由閱讀頁的 [TtsManager] 負責；按鈕事件透過 [Listener] 轉回閱讀頁。
 */
class ReadAloudService : Service() {

    /** 通知按鈕的動作，由閱讀頁實作 */
    interface Listener {
        fun onPlay()
        fun onPause()
        fun onNext()
        fun onPrevious()
        fun onClose()
    }

    private lateinit var session: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var hasAudioFocus = false
    /** 因來電等短暫佔用而暫停，對方結束後要自動接著唸 */
    private var resumeOnFocusGain = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (resumeOnFocusGain) dispatch(ACTION_PLAY)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (isPlaying) {
                    resumeOnFocusGain = true
                    dispatch(ACTION_PAUSE, byFocus = true)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                if (isPlaying) dispatch(ACTION_PAUSE)
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK（通知音等短音效）：繼續唸，避免每則通知都中斷重唸一段
        }
    }

    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
            .build()
    }

    /** 拔掉耳機或藍牙斷線：暫停，避免突然從喇叭播出 */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            // 通話中拔耳機：通話結束後也不要自動從喇叭播出
            resumeOnFocusGain = false
            if (isPlaying) dispatch(ACTION_PAUSE)
        }
    }

    private fun updateAudioFocus(playing: Boolean) {
        if (playing) {
            resumeOnFocusGain = false
            if (hasAudioFocus) return
            hasAudioFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            // 通話中等情況拿不到音訊：暫停
            if (!hasAudioFocus) Handler(Looper.getMainLooper()).post { if (isPlaying) dispatch(ACTION_PAUSE) }
        } else if (!resumeOnFocusGain) {
            abandonAudioFocus()
        }
    }

    private fun abandonAudioFocus() {
        resumeOnFocusGain = false
        hasAudioFocus = false
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        session = MediaSessionCompat(this, "NovelReaderReadAloud").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = dispatch(ACTION_PLAY)
                override fun onPause() = dispatch(ACTION_PAUSE)
                override fun onSkipToNext() = dispatch(ACTION_NEXT)
                override fun onSkipToPrevious() = dispatch(ACTION_PREV)
                override fun onStop() = dispatch(ACTION_CLOSE)
            })
            launchPendingIntent()?.let { setSessionActivity(it) }
            isActive = true
        }
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 每次啟動都先進入前景，避免系統因逾時未呼叫 startForeground 而終止 App
        refresh()
        if (pendingDismiss) {
            // 服務還在啟動時閱讀頁就已關閉
            pendingDismiss = false
            stopSelfAndNotification()
            return START_NOT_STICKY
        }
        val action = intent?.action
        if (action != null && action != ACTION_SHOW) dispatch(action)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (instance === this) instance = null
        releaseWakeLock()
        abandonAudioFocus()
        unregisterReceiver(noisyReceiver)
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 使用者從最近使用清單滑掉 App：停止朗讀並移除通知
        dispatch(ACTION_CLOSE)
        super.onTaskRemoved(rootIntent)
    }

    private fun dispatch(action: String, byFocus: Boolean = false) {
        // 使用者自己操作過，就不再因為通話結束而自動播放
        if (!byFocus) resumeOnFocusGain = false
        val l = listener
        if (l == null) {
            // 閱讀頁已關閉，沒有可控制的朗讀，直接收起通知
            stopSelfAndNotification()
            return
        }
        when (action) {
            ACTION_PLAY -> l.onPlay()
            ACTION_PAUSE -> l.onPause()
            ACTION_TOGGLE -> if (isPlaying) l.onPause() else l.onPlay()
            ACTION_NEXT -> l.onNext()
            ACTION_PREV -> l.onPrevious()
            ACTION_CLOSE -> {
                l.onClose()
                isPlaying = false
                com.novelreader.app.widget.NowPlayingWidget.setPlayback(this, null, false)
                stopSelfAndNotification()
            }
        }
    }

    private fun stopSelfAndNotification() {
        if (instance === this) instance = null
        releaseWakeLock()
        abandonAudioFocus()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 依目前狀態更新通知、媒體工作階段與喚醒鎖 */
    internal fun refresh() {
        val playing = isPlaying
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapterTitle.ifBlank { bookTitle })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, bookTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, bookTitle)
                .build()
        )
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP
                )
                .setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    1f
                )
                .build()
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tts_notification)
            .setContentTitle(chapterTitle.ifBlank { bookTitle })
            .setContentText(if (playing) bookTitle else "$bookTitle（已暫停）")
            .setContentIntent(launchPendingIntent())
            .setDeleteIntent(actionPendingIntent(ACTION_CLOSE))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(playing)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(R.drawable.ic_tts_prev, "上一章", actionPendingIntent(ACTION_PREV))
            .addAction(
                if (playing) R.drawable.ic_tts_pause else R.drawable.ic_tts_play,
                if (playing) "暫停" else "播放",
                actionPendingIntent(ACTION_TOGGLE)
            )
            .addAction(R.drawable.ic_tts_next, "下一章", actionPendingIntent(ACTION_NEXT))
            .addAction(R.drawable.ic_tts_close, "關閉", actionPendingIntent(ACTION_CLOSE))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            )
        } catch (e: Exception) {
            // 系統不允許進入前景時，至少照常顯示通知
            com.novelreader.app.utils.AppLog.log(this, "ReadAloudService", "startForeground failed: ${e.message}")
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }

        if (playing) acquireWakeLock() else releaseWakeLock()
        updateAudioFocus(playing)
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelReader:ReadAloud")
            .also { it.setReferenceCounted(false); wakeLock = it }
        // 每次狀態更新（例如換章）都續期，避免持有過久
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "朗讀控制", NotificationManager.IMPORTANCE_LOW).apply {
                description = "朗讀小說時顯示播放、暫停按鈕"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun launchPendingIntent(): PendingIntent? {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            // 與從桌面點圖示相同：回到原本的畫面（閱讀頁），不重新開一個
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return null
        return PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionPendingIntent(action: String): PendingIntent {
        val intent = Intent(this, ReadAloudService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val CHANNEL_ID = "read_aloud"
        private const val NOTIFICATION_ID = 7301
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        private const val ACTION_SHOW = "com.novelreader.app.tts.SHOW"
        private const val ACTION_PLAY = "com.novelreader.app.tts.PLAY"
        private const val ACTION_PAUSE = "com.novelreader.app.tts.PAUSE"
        private const val ACTION_TOGGLE = "com.novelreader.app.tts.TOGGLE"
        private const val ACTION_NEXT = "com.novelreader.app.tts.NEXT"
        private const val ACTION_PREV = "com.novelreader.app.tts.PREV"
        private const val ACTION_CLOSE = "com.novelreader.app.tts.CLOSE"

        @Volatile private var instance: ReadAloudService? = null

        /** 目前接收通知按鈕事件的閱讀頁 */
        @Volatile var listener: Listener? = null

        private var bookTitle: String = ""
        private var chapterTitle: String = ""
        private var isPlaying: Boolean = false
        private var pendingDismiss: Boolean = false

        /**
         * 更新通知內容；正在朗讀而通知尚未顯示時會啟動前景服務。
         * 必須在主執行緒呼叫。
         */
        fun update(context: Context, book: String, chapter: String, playing: Boolean) {
            bookTitle = book
            chapterTitle = chapter
            isPlaying = playing
            if (playing) pendingDismiss = false
            com.novelreader.app.widget.NowPlayingWidget.setPlayback(context, chapter, playing)
            val running = instance
            if (running != null) {
                running.refresh()
            } else if (playing) {
                try {
                    ContextCompat.startForegroundService(
                        context.applicationContext,
                        Intent(context.applicationContext, ReadAloudService::class.java).setAction(ACTION_SHOW)
                    )
                } catch (e: Exception) {
                    com.novelreader.app.utils.AppLog.log(context, "ReadAloudService", "start failed: ${e.message}")
                }
            }
        }

        /** 收起通知並停止服務（離開閱讀頁時呼叫） */
        fun dismiss(context: Context) {
            isPlaying = false
            com.novelreader.app.widget.NowPlayingWidget.setPlayback(context, null, false)
            val running = instance
            if (running != null) {
                running.stopSelfAndNotification()
            } else {
                // 服務可能正在啟動中：等它進入前景後再自行停止，避免系統判定未呼叫 startForeground
                pendingDismiss = true
            }
        }
    }
}
