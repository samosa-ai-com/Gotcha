package com.gotcha.service

import android.graphics.Bitmap
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.tasks.await

/**
 * ML Kit barcode decoder for the GitHub build. Maps what ML Kit recognized
 * into the library-neutral [ScannedCode]; [QrCodeScanner] builds the
 * entities and actions from there.
 */
object QrDecoder {

    private val scanner by lazy {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
            .build()
        BarcodeScanning.getClient(options)
    }

    /**
     * Scans [bitmap] for QR codes and 1D/2D barcodes using ML Kit on-device recognition.
     */
    suspend fun decode(bitmap: Bitmap): List<ScannedCode> {
        val image = InputImage.fromBitmap(bitmap, 0)
        return scanner.process(image).await().mapNotNull { it.toScannedCode() }
    }

    private fun Barcode.toScannedCode(): ScannedCode? {
        val raw = rawValue ?: displayValue ?: return null
        return ScannedCode(
            rawValue = raw,
            isQr = format == Barcode.FORMAT_QR_CODE,
            kind = when (valueType) {
                Barcode.TYPE_URL -> ScannedCode.Kind.Url(url?.url ?: raw.trim())
                Barcode.TYPE_WIFI -> ScannedCode.Kind.Wifi(wifi?.ssid, wifi?.password)
                Barcode.TYPE_PHONE -> ScannedCode.Kind.Phone(phone?.number)
                else -> ScannedCode.Kind.Other
            }
        )
    }
}
