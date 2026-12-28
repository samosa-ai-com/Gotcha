package com.gotcha.testsupport

import android.telephony.SmsManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSmsManager

/**
 * Robolectric's [SmsManager] records what is sent, but splitting a text asks a system service it
 * does not have. This one splits by length alone, or throws [refusal] as a phone that takes no text.
 */
@Implements(SmsManager::class)
class ShadowSplittingSmsManager : ShadowSmsManager() {

    @Implementation
    fun divideMessage(text: String): ArrayList<String> =
        refusal?.let { throw it } ?: ArrayList(if (text.length <= SINGLE) listOf(text) else text.chunked(PART))

    companion object {
        var refusal: SecurityException? = null
        private const val SINGLE = 160
        private const val PART = 153
    }
}
