package com.gotcha.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope

/**
 * The F-Droid build leaves the "Hey Gotcha" wake word out (no ONNX Runtime),
 * so the listener can never start. Same API as the GitHub [WakeWordDetector],
 * so [com.gotcha.service.AssistiveBallService] needs no channel branches:
 * [start] returns false and everything else is a no-op.
 */
class WakeWordDetector(
    context: Context,
    scope: CoroutineScope,
    sensitivityProvider: () -> Float,
    onStarted: () -> Unit = {},
    onDetected: () -> Unit,
    onError: (String) -> Unit = {},
    modelAssetDir: String = MODEL_ASSET_DIR,
    classifierModel: String = CLASSIFIER_MODEL
) {
    @Volatile
    var lastError: String? = null
        private set

    /** Always false: there is no wake-word model in this build. */
    fun start(): Boolean = false

    fun pause() {
        lastError = null
    }

    fun release() {
        lastError = null
    }

    fun isRunning(): Boolean = false

    companion object {
        const val WAKE_PHRASE = "hey gotcha"
        const val MODEL_ASSET_DIR = "openwakeword"
        const val CLASSIFIER_MODEL = "hey_gotcha.onnx"
        const val isAvailable = false
    }
}
