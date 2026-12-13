package com.gotcha.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.stringLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The library-neutral QR mapping in [QrCodeScanner]: a [ScannedCode] of each
 * recognized kind builds the same entity and actions whichever decoder
 * (ML Kit or ZXing) produced it. Chip labels are string resources, so this
 * runs on Robolectric's (English) ones.
 */
@RunWith(RobolectricTestRunner::class)
class QrCodeScannerTest {

    private val strings = ApplicationProvider.getApplicationContext<Context>().stringLookup()

    @Test
    fun `url code offers browse summarize and copy`() {
        val code = ScannedCode(
            rawValue = "https://example.com/help",
            isQr = true,
            kind = ScannedCode.Kind.Url("https://example.com/help")
        )

        val entity = QrCodeScanner.scannedCodeToEntity(code, strings)

        assertNotNull(entity)
        assertEquals(EntityType.QR_CODE, entity!!.type)
        assertEquals("https://example.com/help", entity.rawValue)
        assertTrue(entity.normalizedValue.contains("example.com"))
        val byType = entity.actions.associateBy { it.actionType }
        assertEquals(3, entity.actions.size)
        assertEquals(true, byType.getValue(ActionType.NATIVE_BROWSE).isPrimary)
        assertTrue(byType.containsKey(ActionType.LLM_SUMMARIZE))
        assertTrue(byType.containsKey(ActionType.NATIVE_COPY))
        val (viewType, viewPayload) = SmartActionDetector.decode(byType.getValue(ActionType.NATIVE_BROWSE).prompt)!!
        assertEquals(SmartActionDetector.TYPE_VIEW, viewType)
        assertEquals("https://example.com/help", viewPayload)
    }

    @Test
    fun `wifi code offers a primary copy of ssid and password`() {
        val code = ScannedCode(
            rawValue = "WIFI:S:Home;T:WPA;P:secret;;",
            isQr = true,
            kind = ScannedCode.Kind.Wifi(ssid = "Home", password = "secret")
        )

        val entity = QrCodeScanner.scannedCodeToEntity(code, strings)

        assertNotNull(entity)
        assertEquals(EntityType.QR_CODE, entity!!.type)
        assertEquals(1, entity.actions.size)
        val action = entity.actions.single()
        assertEquals(ActionType.NATIVE_COPY, action.actionType)
        assertTrue(action.isPrimary)
        assertTrue(action.label.contains("Home"))
        val (copyType, copyPayload) = SmartActionDetector.decode(action.prompt)!!
        assertEquals(SmartActionDetector.TYPE_COPY, copyType)
        assertTrue(copyPayload.contains("Home"))
        assertTrue(copyPayload.contains("secret"))
    }

    @Test
    fun `phone code offers a primary dial of the number`() {
        val code = ScannedCode(
            rawValue = "tel:+15551234567",
            isQr = true,
            kind = ScannedCode.Kind.Phone("+15551234567")
        )

        val entity = QrCodeScanner.scannedCodeToEntity(code, strings)

        assertNotNull(entity)
        assertEquals(EntityType.QR_CODE, entity!!.type)
        assertEquals(1, entity.actions.size)
        val action = entity.actions.single()
        assertEquals(ActionType.NATIVE_DIAL, action.actionType)
        assertTrue(action.isPrimary)
        val (dialType, dialPayload) = SmartActionDetector.decode(action.prompt)!!
        assertEquals(SmartActionDetector.TYPE_DIAL, dialType)
        assertEquals("+15551234567", dialPayload)
    }
}
