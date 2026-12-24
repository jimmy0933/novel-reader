package com.novelreader.app

import android.content.Context
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.novelreader.app.tts.TtsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
class TtsManagerTest {
    private val started = mutableListOf<Int>()
    private val errors = mutableListOf<String>()
    private var finished = 0

    private fun create() = TtsManager(
        ApplicationProvider.getApplicationContext<Context>(),
        onChapterFinished = { finished++ },
        onParagraphStarted = { started.add(it) },
        onError = { errors.add(it) }
    )

    private fun engineReady(status: Int) {
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(status)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun speaksPendingTextWhenEngineBecomesReady() {
        val tts = create()
        tts.speakParagraphs(listOf("title", "one", "two"), 1)
        assertTrue(tts.isSpeaking)
        engineReady(TextToSpeech.SUCCESS)
        assertEquals(listOf(1, 2), started)
        assertEquals(1, finished)
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun pauseBeforeEngineReadyDoesNotStartLater() {
        val tts = create()
        tts.speakParagraphs(listOf("one"), 0)
        tts.stop()
        engineReady(TextToSpeech.SUCCESS)
        assertTrue(started.isEmpty())
        assertFalse(tts.isSpeaking)
    }

    @Test
    fun reportsInitFailureAndRetriesOnNextPlay() {
        val tts = create()
        tts.speakParagraphs(listOf("one", "two"), 1)
        engineReady(TextToSpeech.ERROR)
        assertEquals(1, errors.size)
        assertFalse(tts.isSpeaking)

        assertTrue(tts.resume())
        engineReady(TextToSpeech.SUCCESS)
        assertEquals(listOf(1), started)
        assertEquals(1, finished)
    }
}
