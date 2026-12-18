package com.gotcha.service

import android.graphics.Bitmap
import com.gotcha.R
import com.gotcha.i18n.StringLookup

/**
 * One decoded barcode or QR code, free of any scanning library's types.
 *
 * The per-channel [QrDecoder] (ML Kit in the GitHub build, ZXing in the
 * F-Droid one) produces these from a bitmap; this file turns them into
 * [DetectedEntity]/[SmartAction]s, so the mapping is shared by both builds.
 */
data class ScannedCode(
    val rawValue: String,
    val isQr: Boolean,
    val kind: Kind
) {
    /** What the decoder recognized the code's content as. Anything else is [Other]. */
    sealed interface Kind {
        data class Url(val url: String) : Kind
        data class Wifi(val ssid: String?, val password: String?) : Kind
        data class Phone(val number: String?) : Kind
        data object Other : Kind
    }
}

/**
 * On-device visual QR code and barcode detector for screen snapshots.
 */
object QrCodeScanner {

    /**
     * Scans [bitmap] for QR codes and 1D/2D barcodes with the build's decoder.
     */
    suspend fun scanBitmap(bitmap: Bitmap, strings: StringLookup): List<DetectedEntity> {
        return try {
            QrDecoder.decode(bitmap).mapNotNull { scannedCodeToEntity(it, strings) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun scannedCodeToEntity(code: ScannedCode, strings: StringLookup): DetectedEntity? {
        val rawValue = code.rawValue
        if (rawValue.isBlank()) return null

        val type = if (code.isQr) EntityType.QR_CODE else EntityType.BARCODE
        val actions = mutableListOf<SmartAction>()

        val displayTitle = buildQrActions(code, rawValue, actions, strings)

        return DetectedEntity(
            type = type,
            rawValue = rawValue,
            normalizedValue = displayTitle,
            span = 0..rawValue.length,
            confidence = 0.98f,
            actions = actions
        )
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun buildQrActions(
        code: ScannedCode,
        rawValue: String,
        actions: MutableList<SmartAction>,
        strings: StringLookup
    ): String {
        val clean = rawValue.trim()

        // 1. Recognized URL
        val urlKind = code.kind as? ScannedCode.Kind.Url
        if (urlKind != null) {
            val url = urlKind.url
            val domain = runCatching { android.net.Uri.parse(url).host }.getOrNull()
                ?.ifBlank { null } ?: SmartActionDetector.snippet(url, 24)
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_open_qr_link, domain),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, url),
                    actionType = ActionType.NATIVE_BROWSE,
                    isPrimary = true
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_summarize),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_FETCH, url),
                    actionType = ActionType.LLM_SUMMARIZE
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_copy_url),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, url),
                    actionType = ActionType.NATIVE_COPY
                )
            )
            return strings(R.string.qr_qr_link, domain)
        }

        // 2. Recognized Wi-Fi
        val wifiKind = code.kind as? ScannedCode.Kind.Wifi
        if (wifiKind != null) {
            val ssid = wifiKind.ssid ?: "Wi-Fi"
            val pwd = wifiKind.password ?: ""
            val info = "SSID: $ssid, Password: $pwd"
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_wi_fi, ssid),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, info),
                    actionType = ActionType.NATIVE_COPY,
                    isPrimary = true
                )
            )
            return strings(R.string.qr_wi_fi_qr, ssid)
        }

        // 3. Recognized Phone
        val phoneKind = code.kind as? ScannedCode.Kind.Phone
        if (phoneKind != null) {
            val phone = phoneKind.number ?: clean
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_call, SmartActionDetector.snippet(phone, 16)),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_DIAL, phone),
                    actionType = ActionType.NATIVE_DIAL,
                    isPrimary = true
                )
            )
            return strings(R.string.qr_qr_phone, phone)
        }

        // 4. UPI Payment scheme (upi://pay?pa=...)
        if (clean.startsWith("upi://", ignoreCase = true)) {
            val paMatch = Regex("pa=([^&]+)", RegexOption.IGNORE_CASE).find(clean)
            val payee = paMatch?.groupValues?.getOrNull(1)
                ?.let { android.net.Uri.decode(it) } ?: SmartActionDetector.snippet(clean, 20)
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_pay_via_upi, payee),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, clean),
                    actionType = ActionType.NATIVE_BROWSE,
                    isPrimary = true
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_copy_upi_link),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, clean),
                    actionType = ActionType.NATIVE_COPY
                )
            )
            return strings(R.string.qr_upi_payment, payee)
        }

        // 5. Generic URI scheme (e.g. intent://, paytm://, phonepe://, geo:, mailto:, smsto:, market://)
        val hasScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(clean) ||
            Regex("^(geo|mailto|tel|smsto|intent|market):", RegexOption.IGNORE_CASE).containsMatchIn(clean)

        if (hasScheme) {
            val schemeName = clean.substringBefore("://").substringBefore(":").lowercase()
            val displayDomain = runCatching { android.net.Uri.parse(clean).host }.getOrNull()
                ?.ifBlank { null } ?: schemeName
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_open_qr_link, displayDomain),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, clean),
                    actionType = ActionType.NATIVE_BROWSE,
                    isPrimary = true
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_copy_link),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, clean),
                    actionType = ActionType.NATIVE_COPY
                )
            )
            return strings(R.string.qr_qr_link, displayDomain)
        }

        // 6. Web URL without scheme (e.g. www.example.com/page, domain.com, sub.domain.org/path)
        val domainPattern = Regex(
            "^(www\\.|[a-zA-Z0-9-]+\\.(com|org|net|io|dev|app|co|in|uk|ca|au|de|fr|ai|me|info|gov|edu))(/[\\S]*)?$",
            RegexOption.IGNORE_CASE
        )
        if (domainPattern.matches(clean) || clean.startsWith("www.", ignoreCase = true)) {
            val fullUrl = if (clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true)
            ) {
                clean
            } else {
                "https://$clean"
            }
            val domain = runCatching { android.net.Uri.parse(fullUrl).host }.getOrNull()
                ?: SmartActionDetector.snippet(clean, 20)
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_open_qr_link, domain),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, fullUrl),
                    actionType = ActionType.NATIVE_BROWSE,
                    isPrimary = true
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_summarize),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_FETCH, fullUrl),
                    actionType = ActionType.LLM_SUMMARIZE
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_copy_link),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, fullUrl),
                    actionType = ActionType.NATIVE_COPY
                )
            )
            return strings(R.string.qr_qr_link, domain)
        }

        // 7. If 1D Barcode
        if (!code.isQr) {
            val searchUrl = "https://www.google.com/search?q=${android.net.Uri.encode(clean)}"
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_search_barcode, SmartActionDetector.snippet(clean, 16)),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, searchUrl),
                    actionType = ActionType.NATIVE_BROWSE,
                    isPrimary = true
                )
            )
            actions.add(
                SmartAction(
                    label = strings(R.string.qr_copy_barcode),
                    prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, clean),
                    actionType = ActionType.NATIVE_COPY
                )
            )
            return strings(R.string.qr_barcode, SmartActionDetector.snippet(clean, 20))
        }

        // 8. General QR content fallback:
        // ALWAYS provide "🌐 Open QR Link" via TYPE_VIEW as PRIMARY action!
        val searchUrl = if (clean.startsWith("http://") || clean.startsWith("https://")) {
            clean
        } else {
            "https://www.google.com/search?q=${android.net.Uri.encode(clean)}"
        }
        actions.add(
            SmartAction(
                label = strings(R.string.qr_open_qr_link, SmartActionDetector.snippet(clean, 18)),
                prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_VIEW, searchUrl),
                actionType = ActionType.NATIVE_BROWSE,
                isPrimary = true
            )
        )
        actions.add(
            SmartAction(
                label = strings(R.string.qr_ask_assistant),
                prompt = "Here is the content of a QR code detected on screen:\n\n$clean\n\n" +
                    "Please process or act on this QR code content.",
                actionType = ActionType.LLM_GENERAL
            )
        )
        actions.add(
            SmartAction(
                label = strings(R.string.qr_copy_qr_content),
                prompt = SmartActionDetector.encode(SmartActionDetector.TYPE_COPY, clean),
                actionType = ActionType.NATIVE_COPY
            )
        )
        return strings(R.string.qr_qr, SmartActionDetector.snippet(clean, 20))
    }
}
