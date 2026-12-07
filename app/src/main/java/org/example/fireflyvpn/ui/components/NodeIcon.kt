package org.example.fireflyvpn.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import org.example.fireflyvpn.R
import org.example.fireflyvpn.data.model.Node

@Composable
fun NodeIcon(
    node: Node?,
    size: Dp,
    flagFontSize: TextUnit,
    modifier: Modifier = Modifier,
    fallbackPainter: Painter? = null
) {
    val flag = remember(node?.name, node?.country) { node?.getFlagEmojiOrNull() }
    if (flag != null) {
        Text(
            text = flag,
            fontSize = flagFontSize,
            modifier = modifier
        )
    } else {
        Image(
            painter = fallbackPainter ?: painterResource(id = R.mipmap.ic_launcher_foreground),
            contentDescription = null,
            modifier = modifier.size(size)
        )
    }
}
