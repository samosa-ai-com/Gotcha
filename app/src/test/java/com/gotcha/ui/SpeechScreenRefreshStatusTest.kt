package com.gotcha.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.stringLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechScreenRefreshStatusTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `TTS error is preserved with isError true even when STT succeeds with replacement notice`() {
        val (status, isError) = formatAudioModelRefreshStatus(
            ttsError = "HTTP 502",
            sttError = null,
            ttsCount = 0,
            sttCount = 2,
            replacementNotices = listOf("STT model switched to whisper-tiny"),
            strings = app.stringLookup()
        )
        assertTrue(isError)
        assertTrue("expected TTS error in '$status'", status.contains("HTTP 502"))
        assertTrue("expected replacement notice in '$status'", status.contains("whisper-tiny"))
    }

    @Test
    fun `both TTS and STT errors remain visible together`() {
        val (status, isError) = formatAudioModelRefreshStatus(
            ttsError = "timeout",
            sttError = "401 unauthorized",
            ttsCount = 0,
            sttCount = 0,
            replacementNotices = emptyList(),
            strings = app.stringLookup()
        )
        assertTrue(isError)
        assertTrue(status.contains("timeout"))
        assertTrue(status.contains("401 unauthorized"))
    }

    @Test
    fun `no errors keeps replacement notice without marking error`() {
        val (status, isError) = formatAudioModelRefreshStatus(
            ttsError = null,
            sttError = null,
            ttsCount = 1,
            sttCount = 1,
            replacementNotices = listOf("TTS switched", "STT switched"),
            strings = app.stringLookup()
        )
        assertFalse(isError)
        assertEquals("TTS switched · STT switched", status)
    }

    @Test
    fun `clean refresh shows model counts`() {
        val (status, isError) = formatAudioModelRefreshStatus(
            ttsError = null,
            sttError = null,
            ttsCount = 3,
            sttCount = 2,
            replacementNotices = emptyList(),
            strings = app.stringLookup()
        )
        assertFalse(isError)
        assertTrue(status.contains("3"))
        assertTrue(status.contains("2"))
    }
}
