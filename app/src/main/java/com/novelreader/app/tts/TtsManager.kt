package com.novelreader.app.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 逐段朗讀。所有公開方法都要在主執行緒呼叫；語音引擎的回呼（來自其他執行緒）也一律轉回主執行緒處理，
 * 因此三個 callback 都保證在主執行緒執行。
 */
class TtsManager(
    private val context: Context,
    private val onChapterFinished: (() -> Unit)? = null,
    private val onParagraphStarted: ((Int) -> Unit)? = null,
    private val onError: ((String) -> Unit)? = null
) {
    private companion object {
        const val MAX_CONSECUTIVE_ERRORS = 3
        const val WATCHDOG_INTERVAL_MS = 5_000L
        const val WATCHDOG_STRIKES = 2
    }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var engineToken = 0
    private var engineFailed = false
    private var released = false

    var isInitialized by mutableStateOf(false)
        private set

    /** 正在朗讀（包含等待語音引擎準備好的時間） */
    var isSpeaking by mutableStateOf(false)
        private set

    /** 正在唸或暫停時停留的段落；整章唸完後為 -1 */
    var currentParagraphIndex by mutableStateOf(-1)
        private set

    private var currentParagraphs: List<String> = emptyList()
    private var lastSpeakableIndex = -1

    // 每次重新排入佇列就加一，用來忽略已停止的舊語音送來的回呼
    private var session = 0
    private var consecutiveErrors = 0
    private var reconnectTried = false
    private var watchdogStrikes = 0

    init {
        createEngine()
    }

    private fun createEngine() {
        val token = ++engineToken
        isInitialized = false
        engineFailed = false
        // 取得使用者系統設定中指定的預設 TTS 引擎（例如 Google 語音服務或三星 TTS）
        val defaultEngine = try {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.TTS_DEFAULT_SYNTH
            )
        } catch (e: Exception) {
            null
        }
        val initListener = TextToSpeech.OnInitListener { status ->
            main.post { if (!released && token == engineToken) handleInit(status) }
        }
        tts = if (!defaultEngine.isNullOrBlank()) {
            TextToSpeech(context.applicationContext, initListener, defaultEngine)
        } else {
            TextToSpeech(context.applicationContext, initListener)
        }
    }

    private fun handleInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            engineFailed = true
            fail("無法初始化語音引擎 (代碼: $status)")
            return
        }
        // 不執行任何 setLanguage() 或 setVoice()，完全繼承使用者在系統設定中的語音與發音人！
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = postEvent(utteranceId) { handleStart(it) }
            override fun onDone(utteranceId: String?) = postEvent(utteranceId) { handleDone(it) }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = postEvent(utteranceId) { handleError(it) }
        })
        isInitialized = true
        applyVoiceSettings()

        // 初始化完成前就按了播放：現在開始唸
        if (isSpeaking) speakParagraphs(currentParagraphs, currentParagraphIndex)
    }

    /** 語音片段編號：S{session}_{段落}_{是否為段落第一片}_{是否為段落最後一片} */
    private class Utterance(val paragraph: Int, val isFirst: Boolean, val isLast: Boolean)

    private fun postEvent(utteranceId: String?, handle: (Utterance) -> Unit) {
        val parts = utteranceId?.removePrefix("S")?.split('_') ?: return
        if (parts.size != 4) return
        val eventSession = parts[0].toIntOrNull() ?: return
        val paragraph = parts[1].toIntOrNull() ?: return
        val utterance = Utterance(paragraph, parts[2] == "1", parts[3] == "1")
        main.post {
            if (!released && isSpeaking && eventSession == session) {
                watchdogStrikes = 0
                handle(utterance)
            }
        }
    }

    private fun handleStart(u: Utterance) {
        currentParagraphIndex = u.paragraph
        if (u.isFirst) onParagraphStarted?.invoke(u.paragraph)
    }

    private fun handleDone(u: Utterance) {
        consecutiveErrors = 0
        reconnectTried = false
        if (u.isLast && u.paragraph == lastSpeakableIndex) finishChapter()
    }

    private fun handleError(u: Utterance) {
        // 單一段落失敗就跳過繼續唸；連續失敗才停下來
        consecutiveErrors++
        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            fail("語音朗讀發生錯誤，請檢查系統語音引擎設定。")
        } else if (u.isLast && u.paragraph == lastSpeakableIndex) {
            finishChapter()
        }
    }

    private fun finishChapter() {
        session++
        main.removeCallbacks(watchdog)
        isSpeaking = false
        currentParagraphIndex = -1
        onChapterFinished?.invoke()
    }

    /** 停止並回報錯誤；保留目前段落，之後按播放可從同一段再試 */
    private fun fail(message: String) {
        stop()
        consecutiveErrors = 0
        reconnectTried = false
        onError?.invoke(message)
    }

    /** 語音引擎斷線：重新連線一次並從目前段落接著唸，仍然失敗才回報 */
    private fun reconnect() {
        if (reconnectTried) {
            fail("語音引擎沒有回應，已停止朗讀，請再按一次播放。")
            return
        }
        reconnectTried = true
        session++
        main.removeCallbacks(watchdog)
        try {
            tts?.shutdown()
        } catch (_: Exception) { }
        createEngine() // 準備好後由 handleInit 接著唸
    }

    // 引擎中途被系統關掉時不會有任何回呼，定期確認它真的還在發聲
    private val watchdog = object : Runnable {
        override fun run() {
            if (released || !isSpeaking || !isInitialized) return
            val alive = try { tts?.isSpeaking == true } catch (_: Exception) { false }
            watchdogStrikes = if (alive) 0 else watchdogStrikes + 1
            if (watchdogStrikes >= WATCHDOG_STRIKES) {
                watchdogStrikes = 0
                reconnect()
            } else {
                main.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    var speechRateMultiplier by mutableStateOf(1.0f)
        private set

    fun updateSpeechRate(rate: Float) {
        speechRateMultiplier = rate
        applyVoiceSettings()
        if (isSpeaking && currentParagraphs.isNotEmpty()) {
            speakParagraphs(currentParagraphs, currentParagraphIndex.coerceAtLeast(0))
        }
    }

    private fun applyVoiceSettings() {
        val engine = tts ?: return
        if (!isInitialized) return

        // 嚴格採用系統預設語音與音色，僅調整使用者自訂的語速倍率
        engine.setSpeechRate(1.0f * speechRateMultiplier)
    }

    fun speakParagraphs(paragraphs: List<String>, startIndex: Int = 0) {
        stop()
        currentParagraphs = paragraphs
        lastSpeakableIndex = paragraphs.indexOfLast { it.isNotBlank() }
        if (released || startIndex !in paragraphs.indices || startIndex > lastSpeakableIndex) return

        isSpeaking = true
        currentParagraphIndex = startIndex

        if (!isInitialized) {
            // 還在初始化就等它完成；先前初始化失敗則重新連線
            if (engineFailed) createEngine()
            return
        }
        applyVoiceSettings()

        // 從 startIndex 開始依序加入 TTS 隊列（超過引擎單次上限的段落切成多片）
        val maxLength = (TextToSpeech.getMaxSpeechInputLength() - 100).coerceAtLeast(500)
        var queueMode = TextToSpeech.QUEUE_FLUSH
        for (i in startIndex..lastSpeakableIndex) {
            val text = paragraphs[i].trim()
            if (text.isBlank()) continue
            val chunks = text.chunked(maxLength)
            for ((c, chunk) in chunks.withIndex()) {
                val first = if (c == 0) 1 else 0
                val last = if (c == chunks.lastIndex) 1 else 0
                val result = tts?.speak(chunk, queueMode, null, "S${session}_${i}_${first}_${last}")
                if (result != TextToSpeech.SUCCESS) {
                    reconnect()
                    return
                }
                queueMode = TextToSpeech.QUEUE_ADD
            }
        }
        watchdogStrikes = 0
        main.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    /** 從暫停的段落繼續朗讀；沒有可接續的內容時回傳 false */
    fun resume(): Boolean {
        if (currentParagraphs.isEmpty() || currentParagraphIndex !in currentParagraphs.indices) return false
        speakParagraphs(currentParagraphs, currentParagraphIndex)
        return true
    }

    fun stop() {
        session++
        main.removeCallbacks(watchdog)
        tts?.stop()
        isSpeaking = false
    }

    fun release() {
        // 不重設 currentParagraphIndex：頁面關閉時仍要靠它判斷該不該覆蓋已存的朗讀位置
        released = true
        stop()
        tts?.shutdown()
        tts = null
        isInitialized = false
    }
}
