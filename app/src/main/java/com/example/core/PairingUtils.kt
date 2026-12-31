package com.example.core

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.security.SecureRandom

object PairingUtils {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val CODE_LENGTH = 6
    private const val QR_SCHEME = "officecam"
    private const val QR_HOST = "pair"
    private val secureRandom = SecureRandom()
    private val codeRegex = Regex("^[A-Z0-9]{6}$")

    fun generatePairingCode(): String = buildString(CODE_LENGTH) {
        repeat(CODE_LENGTH) {
            append(CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)])
        }
    }

    fun normalizeCode(input: String): String =
        input.uppercase().filter { it.isLetterOrDigit() }.take(CODE_LENGTH)

    fun isValidCode(code: String): Boolean = codeRegex.matches(code)

    /**
     * Builds a non-credential pairing URI encoded into the Camera Device QR code.
     * Contains only the 6-character rotating pairing code and device identifier —
     * never public video URLs, tokens, or user credentials.
     */
    fun buildQrPayload(deviceId: String, code: String): String =
        "$QR_SCHEME://$QR_HOST?deviceId=$deviceId&code=${normalizeCode(code)}"

    /**
     * Parses either a full `officecam://pair?...&code=XXXXXX` QR payload or a bare 6-char code.
     */
    fun parsePairingCode(rawQrText: String): String? {
        val trimmed = rawQrText.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("$QR_SCHEME://$QR_HOST")) {
            val query = trimmed.substringAfter("?", missingDelimiterValue = "")
            val codeParam = query.split("&")
                .mapNotNull { part ->
                    val kv = part.split("=", limit = 2)
                    if (kv.size == 2 && kv[0] == "code") kv[1] else null
                }
                .firstOrNull() ?: return null
            val normalized = normalizeCode(codeParam)
            return normalized.takeIf { isValidCode(it) }
        }
        val normalized = normalizeCode(trimmed)
        return normalized.takeIf { isValidCode(it) }
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
            )
            val bitMatrix = QRCodeWriter().encode(
                content,
                BarcodeFormat.QR_CODE,
                sizePx,
                sizePx,
                hints,
            )
            val pixels = IntArray(sizePx * sizePx)
            val dark = Color.parseColor("#080C10")
            val light = Color.WHITE
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (bitMatrix[x, y]) dark else light
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        } catch (_: Exception) {
            null
        }
    }
}
