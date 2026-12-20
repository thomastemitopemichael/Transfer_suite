package com.example.transfer

import android.content.Context
import android.graphics.Bitmap
import android.text.format.Formatter
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The file operations a browser tab needs, either on this phone or on the PC. */
interface FsOps {
    suspend fun list(path: String): Listing
    suspend fun search(path: String, query: String): Listing
    suspend fun mkdir(parent: String, name: String)
    suspend fun rename(path: String, newName: String)
    suspend fun delete(paths: List<String>)
}

class LocalFs(private val ctx: Context) : FsOps {
    override suspend fun list(path: String) = withContext(Dispatchers.IO) { FileOps.list(ctx, path) }
    override suspend fun search(path: String, query: String) = withContext(Dispatchers.IO) { FileOps.search(ctx, path, query) }
    override suspend fun mkdir(parent: String, name: String) = withContext(Dispatchers.IO) { FileOps.mkdir(ctx, parent, name) }
    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) { FileOps.rename(ctx, path, newName) }
    override suspend fun delete(paths: List<String>) = withContext(Dispatchers.IO) { FileOps.delete(ctx, paths) }
}

class PcFs(private val conn: PcConnection) : FsOps {
    override suspend fun list(path: String) = conn.listPc(path)
    override suspend fun search(path: String, query: String) =
        conn.call("search") { put("path", path); put("query", query) }.toListing()
    override suspend fun mkdir(parent: String, name: String) {
        conn.call("mkdir") { put("path", parent); put("name", name) }
    }
    override suspend fun rename(path: String, newName: String) {
        conn.call("rename") { put("path", path); put("new_name", newName) }
    }
    override suspend fun delete(paths: List<String>) {
        conn.call("delete") { put("paths", paths.toJsonArray()) }
    }
}

class BrowserState {
    /** What to list next. Empty means the starting folder. */
    var path by mutableStateOf("")
    /** The real path of the folder on screen, used for the path bar, search and paste. */
    var dirPath by mutableStateOf("")
    var listing by mutableStateOf<Listing?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var selected by mutableStateOf<Set<String>>(emptySet())
    var searching by mutableStateOf(false)
    var queryText by mutableStateOf("")
    var query by mutableStateOf("")
    var grid by mutableStateOf(false)
    var version by mutableIntStateOf(0)

    fun go(p: String) {
        path = p
        query = ""
        queryText = ""
        searching = false
        selected = emptySet()
        version++
    }

    fun reload() {
        version++
    }

    fun toggle(p: String) {
        selected = if (p in selected) selected - p else selected + p
    }
}

private sealed interface Dlg {
    data object NewFolder : Dlg
    data class Rename(val entry: Entry) : Dlg
    data class Delete(val paths: List<String>, val label: String) : Dlg
}

/** Small in-memory cache so scrolling back does not decode images again. */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 16).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    fun peek(path: String): Bitmap? = cache.get(path)

    fun load(path: String, px: Int): Bitmap? {
        cache.get(path)?.let { return it }
        val b = FileOps.thumbBitmap(path, px) ?: return null
        cache.put(path, b)
        return b
    }
}

private fun crumbs(path: String): List<Pair<String, String>> {
    if (path.isEmpty()) return emptyList()
    val sep = if (path.contains('\\')) '\\' else '/'
    val parts = path.split(sep).filter { it.isNotEmpty() }
    val out = ArrayList<Pair<String, String>>()
    if (sep == '/') out.add("/" to "/")
    var acc = ""
    parts.forEachIndexed { i, p ->
        acc = when {
            sep == '/' -> acc.trimEnd('/') + "/" + p
            i == 0 -> "$p\\"
            else -> acc.trimEnd('\\') + "\\" + p
        }
        out.add(p to acc)
    }
    return out
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileBrowser(
    state: BrowserState,
    fs: FsOps,
    remote: Boolean,
    enabled: Boolean,
    waitingText: String,
    thumbs: Boolean,
    app: TransferApp,
    minPath: String?,
    onPaste: (Clip, String) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<Dlg?>(null) }
    val clip = app.clip

    LaunchedEffect(enabled, state.path, state.query, state.version) {
        if (!enabled) return@LaunchedEffect
        state.loading = true
        state.error = null
        try {
            val l = if (state.query.isBlank()) fs.list(state.path)
            else fs.search(state.dirPath.ifEmpty { state.path }, state.query)
            state.listing = l
            if (state.query.isBlank()) state.dirPath = l.path
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.error = e.message ?: "Could not open this folder"
        } finally {
            state.loading = false
        }
    }

    fun run(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(ctx, e.message ?: "That did not work", Toast.LENGTH_LONG).show()
            }
            state.selected = emptySet()
            state.reload()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (!enabled) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) { Text(waitingText) }
            return@Column
        }
        val listing = state.listing

        // Path bar and tools
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { listing?.parent?.let { state.go(it) } },
                enabled = listing?.parent != null && state.query.isBlank(),
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) { Text("\u2191") }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                val visible = crumbs(state.dirPath).filter { minPath == null || it.second.startsWith(minPath) }
                visible.forEachIndexed { i, c ->
                    if (i > 0) Text("\u203A", Modifier.padding(horizontal = 2.dp))
                    Text(
                        if (minPath != null && c.second == minPath) "Phone" else c.first,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        modifier = Modifier.clickable { state.go(c.second) }.padding(horizontal = 4.dp, vertical = 8.dp)
                    )
                }
            }
            if (state.loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            val tight = PaddingValues(horizontal = 8.dp)
            TextButton(
                onClick = {
                    state.searching = !state.searching
                    if (!state.searching) { state.queryText = ""; state.query = "" }
                },
                contentPadding = tight
            ) { Text("Search") }
            TextButton(onClick = { state.grid = !state.grid }, contentPadding = tight) { Text(if (state.grid) "List" else "Grid") }
            TextButton(onClick = { dialog = Dlg.NewFolder }, contentPadding = tight) { Text("New") }
        }

        if (state.searching) {
            OutlinedTextField(
                value = state.queryText,
                onValueChange = { state.queryText = it; if (it.isEmpty()) state.query = "" },
                singleLine = true,
                placeholder = { Text("Search in this folder") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { state.query = state.queryText.trim(); state.selected = emptySet() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
            )
        }

        // Selection actions, or the paste bar
        val selEntries = listing?.entries.orEmpty().filter { it.path in state.selected }
        if (state.selected.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${state.selected.size} selected", Modifier.weight(1f))
                TextButton(onClick = {
                    app.clip = Clip(remote, state.selected.toList())
                    Toast.makeText(ctx, "Copied. Switch tab and tap Paste.", Toast.LENGTH_SHORT).show()
                    state.selected = emptySet()
                }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Copy") }
                if (selEntries.size == 1) {
                    TextButton(onClick = { dialog = Dlg.Rename(selEntries[0]) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Rename") }
                }
                TextButton(onClick = {
                    val label = if (selEntries.size == 1) selEntries[0].name else "${state.selected.size} items"
                    dialog = Dlg.Delete(state.selected.toList(), label)
                }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Delete") }
                TextButton(onClick = { state.selected = emptySet() }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Cancel") }
            }
        } else if (clip != null && clip.fromRemote != remote && listing != null) {
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Paste ${clip.paths.size} item${if (clip.paths.size == 1) "" else "s"} here", Modifier.weight(1f))
                Button(onClick = { onPaste(clip, state.dirPath); app.clip = null }) { Text("Paste") }
                TextButton(onClick = { app.clip = null }) { Text("Clear") }
            }
        }

        // The folder itself
        val err = state.error
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                err != null -> Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                listing == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                listing.entries.isEmpty() ->
                    Text(if (state.query.isNotBlank()) "No matches." else "This folder is empty.", Modifier.padding(16.dp))
                state.grid -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(96.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(8.dp)
                ) {
                    items(listing.entries, key = { it.path }) { e ->
                        EntryCell(
                            e, e.path in state.selected, thumbs,
                            onClick = { if (state.selected.isNotEmpty()) state.toggle(e.path) else if (e.dir) state.go(e.path) },
                            onLong = { state.toggle(e.path) }
                        )
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(listing.entries, key = { it.path }) { e ->
                        EntryRow(
                            e, e.path in state.selected, thumbs, showPath = state.query.isNotBlank(),
                            onClick = { if (state.selected.isNotEmpty()) state.toggle(e.path) else if (e.dir) state.go(e.path) },
                            onLong = { state.toggle(e.path) }
                        )
                    }
                }
            }
        }
    }

    when (val d = dialog) {
        null -> {}
        Dlg.NewFolder -> TextDialog("New folder", "", "Create", onDismiss = { dialog = null }) { name ->
            dialog = null
            run { fs.mkdir(state.dirPath, name) }
        }
        is Dlg.Rename -> TextDialog("Rename", d.entry.name, "Rename", onDismiss = { dialog = null }) { name ->
            dialog = null
            run { fs.rename(d.entry.path, name) }
        }
        is Dlg.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Delete ${d.label}?") },
            text = { Text("This cannot be undone.") },
            confirmButton = { TextButton(onClick = { dialog = null; run { fs.delete(d.paths) } }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun TextDialog(title: String, initial: String, action: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { if (text.isNotBlank()) onOk(text.trim()) }) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun Thumb(path: String, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(Thumbs.peek(path), path) {
        if (value == null) value = withContext(Dispatchers.IO) { Thumbs.load(path, 160) }
    }
    val b = bmp
    if (b != null) {
        Image(b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier)
    } else {
        Box(modifier, contentAlignment = Alignment.Center) { Text("\uD83D\uDDBC\uFE0F", fontSize = 20.sp) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(e: Entry, selected: Boolean, thumbs: Boolean, showPath: Boolean, onClick: () -> Unit, onLong: () -> Unit) {
    val ctx = LocalContext.current
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = onClick, onLongClick = onLong)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (thumbs && !e.dir && FileOps.isMedia(e.name)) {
            Thumb(e.path, Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)))
        } else {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Text(if (e.dir) "\uD83D\uDCC1" else "\uD83D\uDCC4", fontSize = 24.sp)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (showPath) Text(e.path, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
        if (!e.dir) Text(Formatter.formatShortFileSize(ctx, e.size), style = MaterialTheme.typography.bodySmall)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryCell(e: Entry, selected: Boolean, thumbs: Boolean, onClick: () -> Unit, onLong: () -> Unit) {
    Column(
        Modifier.padding(4.dp).clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = onClick, onLongClick = onLong)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val box = Modifier.size(84.dp).clip(RoundedCornerShape(8.dp))
        if (thumbs && !e.dir && FileOps.isMedia(e.name)) {
            Thumb(e.path, box)
        } else {
            Box(box.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                Text(if (e.dir) "\uD83D\uDCC1" else "\uD83D\uDCC4", fontSize = 36.sp)
            }
        }
        Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, textAlign = TextAlign.Center)
    }
}
