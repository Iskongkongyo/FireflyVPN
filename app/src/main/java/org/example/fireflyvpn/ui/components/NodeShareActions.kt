package org.example.fireflyvpn.ui.components

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.ui.dialogs.LinkQrDialog
import org.example.fireflyvpn.util.copySensitiveText
import org.example.fireflyvpn.util.exportFileName
import org.example.fireflyvpn.util.writeExportText
import org.example.fireflyvpn.viewmodel.NodeExportContent

internal enum class NodeShareAction {
    SHOW_QR,
    COPY_LINK,
    COPY_CONFIG,
    SAVE_CONFIG
}

@Composable
internal fun NodeCardAction(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit, enabled: Boolean) {
    Icon(
        imageVector = icon,
        contentDescription = label,
        tint = tint,
        modifier = Modifier.size(32.dp).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(6.dp)
    )
}

@Composable
internal fun NodeShareMenu(
    nodeName: String,
    enabled: Boolean,
    onAction: (NodeShareAction) -> Unit
) {
    var expanded by remember { mutableStateOf<Boolean?>(null) }
    var showConfigOptions by remember { mutableStateOf(false) }

    fun submit(action: NodeShareAction) {
        expanded = false
        onAction(action)
    }

    Box {
        NodeCardAction(
            icon = Icons.Outlined.Share,
            label = "分享 $nodeName",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = {
                showConfigOptions = false
                expanded = true
            },
            enabled = enabled
        )
        // Initialize a card's popup after its first use. Keep its exit animation on subsequent closes.
        val menuExpanded = expanded ?: return@Box
        FixedActionMenu(menuExpanded, onDismiss = { expanded = false }) {
            if (showConfigOptions) {
                ActionMenuBack("返回节点菜单") { showConfigOptions = false }
                DropdownMenuItem(
                    text = { ActionMenuLabel("导出到剪贴板") },
                    onClick = { submit(NodeShareAction.COPY_CONFIG) }
                )
                DropdownMenuItem(
                    text = { ActionMenuLabel("导出到文件") },
                    onClick = { submit(NodeShareAction.SAVE_CONFIG) }
                )
            } else {
                DropdownMenuItem(
                    text = { ActionMenuLabel("显示二维码") },
                    onClick = { submit(NodeShareAction.SHOW_QR) }
                )
                DropdownMenuItem(
                    text = { ActionMenuLabel("导出到剪贴板") },
                    onClick = { submit(NodeShareAction.COPY_LINK) }
                )
                DropdownMenuItem(
                    text = { ActionMenuLabel("导出完整配置") },
                    onClick = { showConfigOptions = true },
                    trailingIcon = { Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null) }
                )
            }
        }
    }
}

@Composable
internal fun rememberNodeShareActions(
    loadText: suspend (String, NodeExportContent) -> String?
): (Node, NodeShareAction) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var qrLink by remember { mutableStateOf<String?>(null) }
    var pendingFileNodeId by rememberSaveable { mutableStateOf<String?>(null) }

    fun showMessage(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun readExport(nodeId: String, content: NodeExportContent, action: suspend (String) -> Unit) {
        scope.launch {
            try {
                val text = loadText(nodeId, content)
                if (text == null) showMessage("该节点无法分享或导出") else action(text)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showMessage("导出失败，请重试")
            }
        }
    }

    val createConfigFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val nodeId = pendingFileNodeId
        pendingFileNodeId = null
        if (uri != null && nodeId != null) {
            readExport(nodeId, NodeExportContent.CONFIG) { text ->
                writeExportText(context, uri, text)
                showMessage("配置已导出到文件")
            }
        }
    }

    qrLink?.let { link -> LinkQrDialog(listOf(link), "节点二维码") { qrLink = null } }

    return { node, action ->
        when (action) {
            NodeShareAction.SHOW_QR -> readExport(node.id, NodeExportContent.LINK) { qrLink = it }
            NodeShareAction.COPY_LINK -> readExport(node.id, NodeExportContent.LINK) { text ->
                copySensitiveText(context, "节点链接", text)
                showMessage("节点链接已复制到剪贴板")
            }
            NodeShareAction.COPY_CONFIG -> readExport(node.id, NodeExportContent.CONFIG) { text ->
                copySensitiveText(context, "sing-box 配置", text)
                showMessage("配置已复制到剪贴板")
            }
            NodeShareAction.SAVE_CONFIG -> readExport(node.id, NodeExportContent.CONFIG) {
                pendingFileNodeId = node.id
                createConfigFile.launch(exportFileName(node.getDisplayName(), "json"))
            }
        }
    }
}
