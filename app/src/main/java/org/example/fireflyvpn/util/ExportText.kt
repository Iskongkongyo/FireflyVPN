package org.example.fireflyvpn.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val unsafeFileNameCharacters = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

internal fun copySensitiveText(context: Context, label: String, text: String) {
    val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}

internal suspend fun writeExportText(context: Context, uri: Uri, text: String) = withContext(Dispatchers.IO) {
    checkNotNull(context.contentResolver.openOutputStream(uri, "wt"))
        .bufferedWriter(Charsets.UTF_8).use { it.write(text) }
}

internal fun exportFileName(name: String, extension: String): String {
    val base = name.replace(unsafeFileNameCharacters, "_").trim().trimEnd('.').take(60)
    return "${base.ifBlank { "节点" }}.$extension"
}
