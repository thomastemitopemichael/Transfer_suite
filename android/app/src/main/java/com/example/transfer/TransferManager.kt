package com.example.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class Dir { Up, Down }

enum class TStatus { Queued, Sending, Paused, Done, Failed, Canceled }

data class TransferItem(
    val id: Long,
    val name: String,
    val dir: Dir,
    val size: Long,
    val sent: Long,
    val status: TStatus,
    val error: String? = null,
    /** Bytes per second, smoothed. */
    val speed: Long = 0,
    /** Seconds left, or -1 when unknown. */
    val eta: Long = -1,
    val files: Int = 1
)

sealed interface Source {
    data class FromUri(val uri: Uri) : Source
    /** Phone files or folders going to a PC folder ("" means the PC's Downloads/Transfer). */
    data class FromPhone(val path: String, val destPc: String) : Source
    /** PC files or folders going to a phone folder. */
    data class FromPc(val path: String, val destPhone: String) : Source
}

private class FileTask(
    val key: String,
    val rel: String,
    val size: Long,
    val exec: suspend (onProgress: (Long) -> Unit) -> Unit,
    val cleanup: suspend () -> Unit = {}
)

private class Meter {
    var lastTick = 0L
    var lastBytes = 0L
    var ema = 0.0
}

/**
 * The transfer queue. One transfer runs at a time. A transfer can be a single file or a whole
 * folder. Pause keeps what was already sent so Resume continues; Cancel throws it away.
 */
class TransferManager(context: Context, private val conn: PcConnection) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val uploader = Uploader(conn)
    private val downloader = Downloader(conn)
    private val lock = Mutex()
    private val nextId = AtomicLong(1)

    private val sources = ConcurrentHashMap<Long, Source>()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val cancelRequested = ConcurrentHashMap.newKeySet<Long>()
    private val doneKeys = ConcurrentHashMap<Long, MutableSet<String>>()
    private val currentTask = ConcurrentHashMap<Long, FileTask>()
    private val meters = ConcurrentHashMap<Long, Meter>()

    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items.asStateFlow()

    // ------------------------------------------------------------ adding work

    fun enqueueUris(list: List<Uri>) {
        for (uri in list) add(uri.lastPathSegment ?: "file", Dir.Up, Source.FromUri(uri))
    }

    /** Send phone files or folders to a PC folder. */
    fun enqueueUpload(paths: List<String>, destPc: String) {
        for (p in paths) add(File(p).name.ifEmpty { p }, Dir.Up, Source.FromPhone(p, destPc))
    }

    /** Fetch PC files or folders into a phone folder. */
    fun enqueueDownload(paths: List<String>, destPhone: String) {
        for (p in paths) add(p.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { p }, Dir.Down, Source.FromPc(p, destPhone))
    }

    private fun add(name: String, dir: Dir, source: Source) {
        val id = nextId.getAndIncrement()
        sources[id] = source
        _items.update { it + TransferItem(id, name, dir, 0, 0, TStatus.Queued) }
        start(id)
    }

    // ------------------------------------------------------------ controls

    fun pause(id: Long) {
        val item = find(id) ?: return
        if (item.status == TStatus.Queued || item.status == TStatus.Sending) jobs[id]?.cancel()
    }

    fun resume(id: Long) {
        val item = find(id) ?: return
        if (item.status == TStatus.Paused || item.status == TStatus.Failed || item.status == TStatus.Canceled) {
            if (!sources.containsKey(id)) return
            cancelRequested.remove(id)
            change(id) { it.copy(status = TStatus.Queued, error = null) }
            start(id)
        }
    }

    fun retry(id: Long) = resume(id)

    fun cancel(id: Long) {
        val item = find(id) ?: return
        if (item.status == TStatus.Done || item.status == TStatus.Canceled) return
        cancelRequested.add(id)
        val job = jobs[id]
        if (job != null) {
            job.cancel()
        } else {
            cancelRequested.remove(id)
            change(id) { it.copy(status = TStatus.Canceled, speed = 0, eta = -1) }
        }
        // Throw away whatever was already sent, shortly after the transfer has stopped.
        scope.launch {
            delay(400)
            currentTask.remove(id)?.let { runCatching { it.cleanup() } }
            doneKeys.remove(id)
        }
    }

    fun clearFinished() {
        val gone = _items.value.filter { it.status == TStatus.Done || it.status == TStatus.Canceled }.map { it.id }
        gone.forEach { sources.remove(it); doneKeys.remove(it); currentTask.remove(it); meters.remove(it) }
        _items.update { l -> l.filter { it.id !in gone } }
    }

    // ------------------------------------------------------------ running

    private fun find(id: Long) = _items.value.firstOrNull { it.id == id }

    private fun change(id: Long, f: (TransferItem) -> TransferItem) {
        _items.update { l -> l.map { if (it.id == id) f(it) else it } }
    }

    private fun startService() {
        runCatching {
            ContextCompat.startForegroundService(appContext, Intent(appContext, TransferService::class.java))
        } // Android may refuse this while the app is in the background; the transfer still runs.
    }

    private fun start(id: Long) {
        startService()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                lock.withLock { runJob(id) }
            } catch (e: CancellationException) {
                val status = if (cancelRequested.remove(id)) TStatus.Canceled else TStatus.Paused
                change(id) { it.copy(status = status, speed = 0, eta = -1) }
                throw e
            } finally {
                if (self != null) jobs.remove(id, self)
            }
        }
        jobs[id] = job
        job.start()
    }

    private suspend fun runJob(id: Long) {
        val src = sources[id] ?: return
        change(id) { it.copy(status = TStatus.Sending, error = null) }
        meters.remove(id)
        try {
            withTimeoutOrNull(10_000) { conn.state.first { s -> s is ConnState.Connected } }
                ?: throw IOException("Cannot reach the PC. Is the PC app open?")

            val tasks = expand(src)
            if (src is Source.FromUri && tasks.isNotEmpty()) change(id) { it.copy(name = tasks[0].rel) }
            val total = tasks.sumOf { it.size }
            val done = doneKeys.getOrPut(id) { ConcurrentHashMap.newKeySet() }
            var base = tasks.filter { it.key in done }.sumOf { it.size }
            change(id) { it.copy(size = total, files = tasks.size, sent = base) }

            for (t in tasks) {
                if (t.key in done) continue
                currentTask[id] = t
                val startBase = base
                t.exec { fileSent -> report(id, startBase + fileSent, total, false) }
                done.add(t.key)
                base += t.size
                report(id, base, total, true)
            }
            currentTask.remove(id)
            change(id) { it.copy(sent = total, status = TStatus.Done, speed = 0, eta = -1) }
            doneKeys.remove(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            change(id) { it.copy(status = TStatus.Failed, error = e.message ?: "Transfer failed", speed = 0, eta = -1) }
        }
    }

    /** Update progress, speed and time left. Called often, so it only publishes a few times a second. */
    private fun report(id: Long, sent: Long, total: Long, force: Boolean) {
        val m = meters.getOrPut(id) { Meter() }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - m.lastTick < 400) return
        if (m.lastTick != 0L && now > m.lastTick) {
            val inst = (sent - m.lastBytes) * 1000.0 / (now - m.lastTick)
            m.ema = if (m.ema == 0.0) inst else m.ema * 0.7 + inst * 0.3
        }
        m.lastTick = now
        m.lastBytes = sent
        val speed = m.ema.toLong().coerceAtLeast(0)
        val eta = if (speed > 0 && total > sent) (total - sent) / speed else -1
        change(id) { it.copy(sent = sent, speed = speed, eta = eta) }
    }

    // ------------------------------------------------------------ turning a source into files

    private suspend fun expand(src: Source): List<FileTask> = when (src) {
        is Source.FromUri -> {
            val meta = readUriMeta(appContext, src.uri)
            listOf(
                uploadTask(
                    key = src.uri.toString(), rel = meta.name, size = meta.size, destPc = "",
                    seed = src.uri.toString(),
                    open = { appContext.contentResolver.openInputStream(src.uri) ?: throw IOException("Cannot open the file") }
                )
            )
        }
        is Source.FromPhone -> expandPhone(src)
        is Source.FromPc -> expandPc(src)
    }

    private fun expandPhone(src: Source.FromPhone): List<FileTask> {
        val root = FileOps.resolve(src.path)
        if (!root.exists()) throw IOException("${root.name} no longer exists")
        val files = if (root.isDirectory) root.walkTopDown().onEnter { !AppPrefs.isBlocked(it) }.filter { it.isFile && !AppPrefs.isBlocked(it) }.toList() else listOf(root)
        return files.map { f ->
            val rel = if (root.isDirectory) root.name + "/" + f.relativeTo(root).path.replace(File.separatorChar, '/') else f.name
            uploadTask(
                key = f.path, rel = rel, size = f.length(), destPc = src.destPc,
                seed = f.path + "|" + f.lastModified() + "|" + src.destPc,
                open = { FileInputStream(f) }
            )
        }
    }

    private fun uploadTask(
        key: String, rel: String, size: Long, destPc: String, seed: String,
        open: () -> java.io.InputStream
    ): FileTask {
        val uid = Uploader.idFor(seed, size)
        return FileTask(
            key = key, rel = rel, size = size,
            exec = { p -> uploader.send(open, rel, size, destPc, uid, p) },
            cleanup = { conn.call("abort_upload") { put("upload_id", uid) } }
        )
    }

    private suspend fun expandPc(src: Source.FromPc): List<FileTask> {
        val dest = FileOps.resolve(src.destPhone)
        if (!dest.isDirectory) throw IOException("The destination folder does not exist")
        val st = conn.call("stat") { put("path", src.path) }
        val name = st.getString("name")
        val out = ArrayList<FileTask>()
        if (!st.getBoolean("dir")) {
            out += downloadTask(src.path, name, st.getLong("size"), dest)
        } else {
            walkPc(src.path, name, dest, out, 0)
        }
        return out
    }

    private suspend fun walkPc(path: String, rel: String, dest: File, out: MutableList<FileTask>, depth: Int) {
        if (depth > 20) return
        for (e in conn.listPc(path).entries) {
            if (e.dir) walkPc(e.path, rel + "/" + e.name, dest, out, depth + 1)
            else out += downloadTask(e.path, rel + "/" + e.name, e.size, dest)
        }
    }

    private fun downloadTask(pcPath: String, rel: String, size: Long, dest: File) = FileTask(
        key = pcPath, rel = rel, size = size,
        exec = { p -> downloader.download(pcPath, size, rel, dest, p) },
        cleanup = { downloader.partFile(pcPath, size, rel, dest).delete() }
    )
}
