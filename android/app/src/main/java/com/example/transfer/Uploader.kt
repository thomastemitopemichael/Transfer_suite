package com.example.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

data class UriMeta(val name: String, val size: Long)

fun readUriMeta(context: Context, uri: Uri): UriMeta {
    var name = uri.lastPathSegment ?: "file"
    var size = -1L
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (ni >= 0) c.getString(ni)?.let { name = it }
            val si = c.getColumnIndex(OpenableColumns.SIZE)
            if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
        }
    }
    if (size < 0) {
        size = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    }
    if (size < 0) throw IOException("Cannot read the size of $name")
    return UriMeta(name, size)
}

/**
 * Streams one file to the PC. The PC keeps a partial file, so after a drop we ask how many
 * bytes it already has (begin_upload) and continue from there instead of starting over.
 */
class Uploader(private val conn: PcConnection) {
    companion object {
        /** Same file and destination give the same id, which is how a retry finds its partial copy. */
        fun idFor(seed: String, size: Long): String {
            val digest = MessageDigest.getInstance("SHA-256").digest("$seed|$size".toByteArray())
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    /** [relName] may contain folders ("Trip/day1/a.jpg"); [destPc] is a PC folder or "" for the default. */
    suspend fun send(
        open: () -> InputStream,
        relName: String,
        size: Long,
        destPc: String,
        uploadId: String,
        onProgress: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val ctx = coroutineContext
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                val offset = conn.beginUpload(uploadId, relName, size, destPc)
                onProgress(offset)
                put(ctx, open, uploadId, offset, size, onProgress)
                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                delay(1000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Upload failed")
    }

    private fun put(
        ctx: CoroutineContext,
        open: () -> InputStream,
        id: String,
        offset: Long,
        size: Long,
        onProgress: (Long) -> Unit
    ) {
        val p = conn.pairing ?: throw IOException("Not paired with a PC")
        val port = conn.uploadPort
        if (port <= 0) throw IOException("The PC did not offer file uploads")
        val base = conn.client ?: throw IOException("Not connected to the PC")
        val http = base.newBuilder()
            .pingInterval(0, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val remaining = size - offset
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = remaining
            override fun writeTo(sink: BufferedSink) {
                open().use { input ->
                    var toSkip = offset
                    while (toSkip > 0) {
                        val skipped = input.skip(toSkip)
                        if (skipped > 0) {
                            toSkip -= skipped
                        } else {
                            if (input.read() == -1) throw IOException("The file is shorter than expected")
                            toSkip--
                        }
                    }
                    val buf = ByteArray(64 * 1024)
                    var sent = offset
                    var left = remaining
                    while (left > 0) {
                        ctx.ensureActive() // pause and cancel stop the transfer here
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw IOException("The file changed while sending")
                        sink.write(buf, 0, n)
                        left -= n
                        sent += n
                        onProgress(sent)
                    }
                }
            }
        }

        val request = Request.Builder()
            .url("https://${p.host}:$port/upload/$id")
            .header("Authorization", "Bearer ${p.key}")
            .header("X-Offset", offset.toString())
            .put(body)
            .build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException(
                    if (resp.code == 409) "The PC was at a different point, retrying"
                    else "The PC refused the file (${resp.code})"
                )
            }
        }
    }
}
