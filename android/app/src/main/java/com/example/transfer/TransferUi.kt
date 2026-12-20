package com.example.transfer

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Simple mode: one big button, plus the list of what has been sent. */
@Composable
fun SimpleHome(app: TransferApp) {
    val items by app.transfers.items.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) app.transfers.enqueueUris(uris)
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = { picker.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().height(96.dp)
        ) {
            Text("Send to PC", fontSize = 22.sp)
        }
        Text(
            "Tip: in Gallery or Files, tap Share and choose Transfer to send straight from there.",
            style = MaterialTheme.typography.bodySmall
        )
        if (items.any { it.status == TStatus.Done || it.status == TStatus.Canceled }) {
            TextButton(onClick = { app.transfers.clearFinished() }) { Text("Clear finished") }
        }
        TransferList(items, app.transfers, modifier = Modifier.weight(1f))
    }
}

@Composable
fun TransferList(list: List<TransferItem>, manager: TransferManager, modifier: Modifier = Modifier) {
    if (list.isEmpty()) {
        Text("No transfers yet. Files you send or receive show up here with their progress.", modifier = modifier.padding(8.dp))
        return
    }
    LazyColumn(modifier.fillMaxWidth()) {
        items(list.asReversed(), key = { it.id }) { t -> TransferRow(t, manager) }
    }
}

private fun formatEta(seconds: Long): String {
    if (seconds < 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "${h}h ${m}m left" else "%d:%02d left".format(m, s)
}

@Composable
private fun TransferRow(t: TransferItem, manager: TransferManager) {
    val ctx = LocalContext.current
    fun size(n: Long) = Formatter.formatShortFileSize(ctx, n)
    val direction = if (t.dir == Dir.Up) "To PC" else "From PC"
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                t.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f)
            )
            when (t.status) {
                TStatus.Queued, TStatus.Sending -> {
                    TextButton(onClick = { manager.pause(t.id) }) { Text("Pause") }
                    TextButton(onClick = { manager.cancel(t.id) }) { Text("Cancel") }
                }
                TStatus.Paused -> {
                    TextButton(onClick = { manager.resume(t.id) }) { Text("Resume") }
                    TextButton(onClick = { manager.cancel(t.id) }) { Text("Cancel") }
                }
                TStatus.Failed -> {
                    TextButton(onClick = { manager.retry(t.id) }) { Text("Retry") }
                    TextButton(onClick = { manager.cancel(t.id) }) { Text("Cancel") }
                }
                TStatus.Canceled -> TextButton(onClick = { manager.retry(t.id) }) { Text("Retry") }
                TStatus.Done -> {}
            }
        }
        when (t.status) {
            TStatus.Queued -> Text("$direction \u00B7 Waiting", style = MaterialTheme.typography.bodySmall)
            TStatus.Sending, TStatus.Paused -> {
                val fraction = if (t.size > 0) (t.sent.toFloat() / t.size).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                val detail = buildString {
                    append(direction).append(" \u00B7 ")
                    append(size(t.sent)).append(" of ").append(size(t.size))
                    if (t.status == TStatus.Paused) append(" \u00B7 Paused")
                    else {
                        if (t.speed > 0) append(" \u00B7 ").append(size(t.speed)).append("/s")
                        val eta = formatEta(t.eta)
                        if (eta.isNotEmpty()) append(" \u00B7 ").append(eta)
                    }
                    if (t.files > 1) append(" \u00B7 ${t.files} files")
                }
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            TStatus.Done -> Text(
                "$direction \u00B7 Done \u00B7 ${size(t.size)}" + if (t.files > 1) " \u00B7 ${t.files} files" else "",
                style = MaterialTheme.typography.bodySmall
            )
            TStatus.Failed -> Text(
                AppPrefs.display(t.error, "Failed. Tap Retry."), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
            TStatus.Canceled -> Text("$direction \u00B7 Canceled", style = MaterialTheme.typography.bodySmall)
        }
    }
}
