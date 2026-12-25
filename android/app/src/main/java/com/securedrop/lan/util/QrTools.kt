package com.securedrop.lan.util

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter

data class WifiQrCredentials(
    val ssid: String,
    val password: String,
    val authType: String = "WPA",
)

object QrTools {

    fun encodeQrMatrix(content: String, size: Int = 45): BitMatrix? {
        if (content.isBlank()) return null
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        } catch (_: Throwable) {
            null
        }
    }

    fun decodeQrFromBitmap(bitmap: Bitmap): String? {
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
            val bb = BinaryBitmap(HybridBinarizer(source))
            MultiFormatReader().decode(bb).text
        } catch (_: Throwable) {
            null
        }
    }

    fun parseWifiQr(raw: String): WifiQrCredentials? {
        if (!raw.startsWith("WIFI:", ignoreCase = true)) return null
        val body = raw.substring(5)
        var ssid = ""
        var pass = ""
        var auth = "WPA"
        body.split(";").forEach { part ->
            when {
                part.startsWith("S:") -> ssid = part.substring(2)
                part.startsWith("P:") -> pass = part.substring(2)
                part.startsWith("T:") -> auth = part.substring(2)
            }
        }
        return if (ssid.isNotBlank()) WifiQrCredentials(ssid, pass, auth) else null
    }
}

@Composable
fun QrCodeCanvas(
    content: String,
    size: Dp = 180.dp,
    modifier: Modifier = Modifier,
) {
    val matrix = remember(content) { QrTools.encodeQrMatrix(content, 41) }
    Canvas(
        modifier = modifier
            .size(size)
            .background(Color.White, RoundedCornerShape(12.dp))
            .padding(10.dp)
    ) {
        if (matrix == null) return@Canvas
        val mw = matrix.width
        val mh = matrix.height
        val cellW = this.size.width / mw
        val cellH = this.size.height / mh
        for (y in 0 until mh) {
            for (x in 0 until mw) {
                if (matrix.get(x, y)) {
                    drawRect(
                        color = Color(0xFF090D16),
                        topLeft = Offset(x * cellW, y * cellH),
                        size = Size(cellW + 0.6f, cellH + 0.6f),
                    )
                }
            }
        }
    }
}
