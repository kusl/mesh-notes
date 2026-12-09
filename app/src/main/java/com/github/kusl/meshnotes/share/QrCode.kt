package com.github.kusl.meshnotes.share

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.github.kusl.meshnotes.core.QrPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object Qr {
    /** The QR modules for [text], or null when it is too long for one code. */
    fun matrix(text: String): BitMatrix? {
        if (!QrPayload.fits(text)) return null
        return try {
            QRCodeWriter().encode(
                text,
                BarcodeFormat.QR_CODE,
                0,
                0,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 2),
            )
        } catch (_: WriterException) {
            null
        }
    }
}

/** A QR code drawn module by module on a Compose canvas: dark on white, whatever the theme. */
@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) { Qr.matrix(text) } ?: return
    Canvas(modifier.aspectRatio(1f).semantics { contentDescription = "QR code" }) {
        drawRect(Color.White)
        val cell = size.minDimension / matrix.width
        for (y in 0 until matrix.height) {
            var x = 0
            while (x < matrix.width) {
                if (!matrix[x, y]) {
                    x++
                    continue
                }
                // Draw each horizontal run as one rectangle: fewer draw calls, no hairline gaps.
                val start = x
                while (x < matrix.width && matrix[x, y]) x++
                drawRect(Color.Black, Offset(start * cell, y * cell), Size((x - start) * cell + 0.5f, cell + 0.5f))
            }
        }
    }
}
