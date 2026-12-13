package com.gotcha.service

import android.graphics.Bitmap

/**
 * The F-Droid build leaves Lens OCR out (it needs ML Kit's text
 * recognition), so the "Copy" chip is hidden and this never runs.
 */
object ScreenTextRecognizer {

    val isAvailable: Boolean = false

    suspend fun recognize(bitmap: Bitmap): String {
        throw UnsupportedOperationException("Text recognition is not available in this build.")
    }
}
