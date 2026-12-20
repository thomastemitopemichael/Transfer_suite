package com.example.transfer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/** Answers requests that arrive from the PC window (browse this phone, start a transfer, ...). */
class RemoteHandler(private val context: Context, private val transfers: TransferManager) {

    suspend fun handle(op: String, msg: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        when (op) {
            "list" -> FileOps.list(context, msg.optString("path")).toFields()
            "stat" -> FileOps.stat(context, msg.optString("path"))
            "mkdir" -> {
                FileOps.mkdir(context, msg.optString("path"), msg.optString("name"))
                JSONObject()
            }
            "rename" -> {
                FileOps.rename(context, msg.optString("path"), msg.optString("new_name"))
                JSONObject()
            }
            "delete" -> {
                FileOps.delete(context, msg.stringList("paths"))
                JSONObject()
            }
            "search" -> FileOps.search(context, msg.optString("path"), msg.optString("query")).toFields()
            "thumb" -> JSONObject().put("mime", "image/jpeg").put(
                "data", FileOps.thumbJpegBase64(context, msg.optString("path"), msg.optInt("size", 96).coerceIn(32, 256))
            )

            // The PC asks the phone to start a transfer; the phone then does the HTTP work itself.
            "fetch" -> {
                if (!FileOps.hasAccess(context)) throw IOException("Storage access has not been allowed on the phone")
                val paths = msg.stringList("paths")
                transfers.enqueueDownload(paths, FileOps.resolve(msg.optString("dest")).path)
                JSONObject().put("queued", paths.size)
            }
            "send" -> {
                if (!FileOps.hasAccess(context)) throw IOException("Storage access has not been allowed on the phone")
                val paths = msg.stringList("paths").map { FileOps.resolve(it).path }
                transfers.enqueueUpload(paths, msg.optString("dest"))
                JSONObject().put("queued", paths.size)
            }

            "t_pause" -> JSONObject().also { transfers.pause(msg.optLong("tid")) }
            "t_resume" -> JSONObject().also { transfers.resume(msg.optLong("tid")) }
            "t_cancel" -> JSONObject().also { transfers.cancel(msg.optLong("tid")) }
            "t_retry" -> JSONObject().also { transfers.retry(msg.optLong("tid")) }
            "t_clear" -> JSONObject().also { transfers.clearFinished() }
            else -> throw IOException("Unsupported operation")
        }
    }
}
