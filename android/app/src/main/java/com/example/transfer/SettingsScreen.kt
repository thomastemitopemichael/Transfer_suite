package com.example.transfer

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

/** "primary:Download/Private" from the system folder picker becomes a real path, or null if it is not on main storage. */
private fun treeUriToPath(uri: Uri): String? {
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    val parts = id.split(":", limit = 2)
    if (parts.size != 2 || parts[0] != "primary" || parts[1].isEmpty()) return null
    return File(Environment.getExternalStorageDirectory(), parts[1]).path
}

@Composable
private fun CheckRow(label: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Column(Modifier.padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
fun SettingsScreen(hasAccess: Boolean, version: String, onAllowAccess: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val root = Environment.getExternalStorageDirectory().path
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = treeUriToPath(uri)
        val problem = if (path == null) "Pick a folder inside the phone's main storage" else AppPrefs.block(path)
        if (problem != null) Toast.makeText(ctx, problem, Toast.LENGTH_LONG).show()
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text("Done") }
        }

        CheckRow(
            "Ask before closing the app", "Shows a question when you press Back to leave Transfer.",
            AppPrefs.confirmClose, AppPrefs::changeConfirmClose
        )
        CheckRow(
            "Hide technical (debug) messages", "Shows plain sentences instead of addresses, ports and error codes.",
            AppPrefs.hideDebug, AppPrefs::changeHideDebug
        )

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("File access", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (hasAccess) "Allowed. Transfer can browse and send files on this phone." else "Not allowed yet.",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium
            )
            if (!hasAccess) Button(onClick = onAllowAccess) { Text("Allow") }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Protected folders", style = MaterialTheme.typography.titleMedium)
        Text(
            "A protected folder and everything inside it is hidden and cannot be opened, sent, received, renamed or deleted through Transfer, " +
                "from this phone or from the PC. The PC has its own list in its Settings.",
            style = MaterialTheme.typography.bodySmall
        )
        if (AppPrefs.blocked.isEmpty()) {
            Text("No protected folders.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
        }
        AppPrefs.blocked.forEach { path ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    path.removePrefix(root).trimStart('/').ifEmpty { path },
                    Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = { AppPrefs.unblock(path) }) { Text("Remove") }
            }
        }
        OutlinedButton(onClick = { picker.launch(null) }) { Text("Protect a folder\u2026") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        if (version.isNotEmpty()) Text("Transfer v$version", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
    }
}
