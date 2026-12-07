package org.example.fireflyvpn.ui.dialogs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.floor

@Composable
internal fun LinkQrDialog(links: List<String>, title: String, onDismiss: () -> Unit) {
    var selected by remember(links) { mutableIntStateOf(0) }
    val link = links.getOrNull(selected) ?: return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                key(link) { LinkQrImage(link, "${title}图像") }
                if (links.size > 1) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { selected-- }, enabled = selected > 0) {
                            Icon(Icons.Filled.KeyboardArrowLeft, contentDescription = "上一个$title")
                        }
                        Text("${selected + 1} / ${links.size}")
                        IconButton(onClick = { selected++ }, enabled = selected < links.lastIndex) {
                            Icon(Icons.Filled.KeyboardArrowRight, contentDescription = "下一个$title")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
private fun LinkQrImage(link: String, description: String) {
    val result by produceState<Result<BitMatrix>?>(initialValue = null, key1 = link) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                QRCodeWriter().encode(
                    link,
                    BarcodeFormat.QR_CODE,
                    0,
                    0,
                    mapOf(
                        EncodeHintType.CHARACTER_SET to "UTF-8",
                        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L
                    )
                )
            }
        }
    }
    val qrArea = Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f)
    val encoded = result
    val matrix = encoded?.getOrNull()
    if (matrix == null) {
        Box(qrArea, contentAlignment = Alignment.Center) {
            if (encoded == null) {
                CircularProgressIndicator()
            } else {
                Text("无法生成二维码，请复制链接。")
            }
        }
    } else {
        Canvas(qrArea.semantics { contentDescription = description }) {
            drawRect(Color.White)
            val scale = size.minDimension / matrix.width
            val moduleSize = if (scale >= 1f) floor(scale) else scale
            val insetX = floor((size.width - matrix.width * moduleSize) / 2f)
            val insetY = floor((size.height - matrix.height * moduleSize) / 2f)
            val module = Size(moduleSize, moduleSize)
            for (y in 0 until matrix.height) {
                for (x in 0 until matrix.width) {
                    if (matrix[x, y]) {
                        drawRect(Color.Black, Offset(insetX + x * moduleSize, insetY + y * moduleSize), module)
                    }
                }
            }
        }
    }
}
