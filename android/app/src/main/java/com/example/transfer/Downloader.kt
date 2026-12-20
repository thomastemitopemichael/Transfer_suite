package com.example.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Fetches a file from the PC with HTTP range requests, so an interrupted download resumes. */
class Downloader(private val conn: PcConnection) {

    private fun parts(rel: String): List<String> =
        rel.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }.map(FileOps::safeName)

    private fun folderFor(rel: String, destDir: File): File =
        parts(rel).dropLast(1).fold(destDir) { f, p -> File(f, p) }

    fun partFile(pcPath: String, size: Long, rel: String, destDir: File): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("$pcPath|$size".toByteArray())
        val id = digest.take(8).joinToString("") { "%02x".format(it) }
        return File(folderFor(rel, destDir), ".$id.part")
    }

    suspend fun download(
        pcPath: String,
        size: Long,
        rel: String,
        destDir: File,
        onProgress: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val ctx = coroutineContext
        val names = parts(rel).ifEmpty { listOf("file") }
        val folder = folderFor(rel, destDir)
        if (AppPrefs.isBlocked(folder)) throw IOException("This folder is protected in Transfer's settings")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create ${folder.name}")
        val part = partFile(pcPath, size, rel, destDir)

        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                fetch(ctx, pcPath, size, part, onProgress)
                if (part.length() != size) throw IOException("The file changed on the PC while downloading")
                val target = FileOps.uniqueFile(folder, names.last())
                if (!part.renameTo(target)) throw IOException("Cannot save ${target.name}")
                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                delay(1000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Download failed")
    }

    private fun fetch(
        ctx: kotlin.coroutines.CoroutineContext,
        pcPath: String,
        size: Long,
        part: File,
        onProgress: (Long) -> Unit
    ) {
        var offset = part.length()
        if (offset > size) {
            part.delete()
            offset = 0
        }
        if (size == 0L) {
            part.createNewFile()
            onProgress(0)
            return
        }
        if (offset == size) {
            onProgress(size)
            return
        }

        val p = conn.pairing ?: throw IOException("Not paired with a PC")
        val port = conn.uploadPort
        if (port <= 0) throw IOException("The PC did not offer file transfers")
        val base = conn.client ?: throw IOException("Not connected to the PC")
        val http = base.newBuilder()
            .pingInterval(0, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val encoded = URLEncoder.encode(pcPath, "UTF-8").replace("+", "%20")
        val builder = Request.Builder()
            .url("https://${p.host}:$port/download?path=$encoded")
            .header("Authorization", "Bearer ${p.key}")
        if (offset > 0) builder.header("Range", "bytes=$offset-")

        http.newCall(builder.build()).execute().use { resp ->
            val append = when (resp.code) {
                206 -> {
                    val range = resp.header("Content-Range").orEmpty() // bytes START-END/TOTAL
                    val start = range.substringAfter("bytes ", "").substringBefore('-').toLongOrNull()
                    val total = range.substringAfter('/', "").toLongOrNull()
                    if (start != offset || total != size) throw IOException("The file changed on the PC")
                    true
                }
                200 -> false // the PC ignored the range, so start again from the beginning
                else -> throw IOException("The PC refused the file (${resp.code})")
            }
            var sent = if (append) offset else 0L
            val body = resp.body ?: throw IOException("Empty response from the PC")
            FileOutputStream(part, append).use { out ->
                val input = body.byteStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    ctx.ensureActive() // pause and cancel stop the transfer here
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress(sent)
                }
            }
        }
    }
}
