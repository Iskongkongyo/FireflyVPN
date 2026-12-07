package org.example.fireflyvpn.ui.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun FixedActionMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(184.dp),
        content = content
    )
}

@Composable
internal fun ActionMenuLabel(label: String) {
    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ActionMenuBack(description: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { ActionMenuLabel("返回") },
        leadingIcon = { Icon(Icons.Filled.KeyboardArrowLeft, contentDescription = null) },
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = description }
    )
}
