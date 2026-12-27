package com.gotcha.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/** Shared store and controller setup for [VoiceInputControllerTest] and [VoiceInputControllerRestoreAndRetryTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
abstract class VoiceInputControllerTestBase {

    protected val application: Application = ApplicationProvider.getApplicationContext()
    protected lateinit var root: File
    protected lateinit var store: VoiceRecordingStore
    protected lateinit var settings: Settings

    @Before
    fun setUp() {
        root = File(application.filesDir, "voice_controller_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
        settings = Settings()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    protected fun controller(scope: CoroutineScope) = VoiceInputController(
        store = store,
        settingsProvider = { settings },
        stringLookup = { application.stringLookup() },
        scope = scope
    )

    protected fun newCapture(controller: VoiceInputController): VoiceCapture {
        val capture = controller.beginCapture(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(8192) { 3 })
        return capture
    }
}
