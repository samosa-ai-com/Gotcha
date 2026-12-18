package com.gotcha.service

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.client.result.ResultParser
import com.google.zxing.client.result.TelParsedResult
import com.google.zxing.client.result.URIParsedResult
import com.google.zxing.client.result.WifiParsedResult
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ZXing barcode decoder for the F-Droid build: pure Java, no Play services.
 * Reads the bitmap's pixels through an [RGBLuminanceSource], tries for
 * several codes at once and falls back to a single decode, then maps the
 * structured [ResultParser] result into the library-neutral [ScannedCode].
 * Never throws: anything unreadable yields an empty list.
 */
object QrDecoder {

    suspend fun decode(bitmap: Bitmap): List<ScannedCode> = withContext(Dispatchers.Default) {
        try {
            decodeUncaught(bitmap)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decodeUncaught(bitmap: Bitmap): List<ScannedCode> {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return emptyList()
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val binary = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        val reader = MultiFormatReader()
        val results = try {
            GenericMultipleBarcodeReader(reader).decodeMultiple(binary, hints).toList()
        } catch (_: NotFoundException) {
            try {
                listOf(reader.decode(binary, hints))
            } catch (_: Exception) {
                emptyList()
            }
        }
        return results.mapNotNull { it.toScannedCode() }
    }

    private fun com.google.zxing.Result.toScannedCode(): ScannedCode? {
        val raw = text ?: return null
        val kind = when (val parsed = ResultParser.parseResult(this)) {
            is URIParsedResult -> ScannedCode.Kind.Url(parsed.getURI())
            is WifiParsedResult -> ScannedCode.Kind.Wifi(parsed.getSsid(), parsed.getPassword())
            is TelParsedResult -> ScannedCode.Kind.Phone(parsed.getNumber())
            else -> ScannedCode.Kind.Other
        }
        return ScannedCode(
            rawValue = raw,
            isQr = barcodeFormat == BarcodeFormat.QR_CODE,
            kind = kind
        )
    }
}
