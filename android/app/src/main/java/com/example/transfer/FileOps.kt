package com.example.transfer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Everything the phone does with its own files. All paths are confined to shared storage. */
object FileOps {
    private val IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")
    private val VIDEOS = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp")

    private val AUDIO = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus")
    private val DOCS = setOf("doc", "docx", "txt", "rtf", "odt", "md")
    private val SHEETS = setOf("xls", "xlsx", "csv", "ods")
    private val SLIDES = setOf("ppt", "pptx", "odp")
    private val ARCHIVES = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")
    private val CODE = setOf("json", "xml", "html", "css", "js", "ts", "kt", "java", "py", "rs", "c", "cpp", "sh", "yml", "yaml")

    /** One emoji that tells the kind of file at a glance. */
    fun iconFor(name: String, dir: Boolean): String {
        if (dir) return "\uD83D\uDCC1"
        return when (name.substringAfterLast('.', "").lowercase()) {
            in IMAGES -> "\uD83D\uDDBC\uFE0F"
            in VIDEOS -> "\uD83C\uDFAC"
            in AUDIO -> "\uD83C\uDFB5"
            "pdf" -> "\uD83D\uDCD5"
            in DOCS -> "\uD83D\uDCDD"
            in SHEETS -> "\uD83D\uDCCA"
            in SLIDES -> "\uD83D\uDCFD\uFE0F"
            in ARCHIVES -> "\uD83D\uDDDC\uFE0F"
            "apk" -> "\uD83E\uDD16"
            in CODE -> "\uD83E\uDDFE"
            else -> "\uD83D\uDCC4"
        }
    }

    fun isMedia(name: String): Boolean {
        val e = name.substringAfterLast('.', "").lowercase()
        return e in IMAGES || e in VIDEOS
    }

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            fun granted(p: String) =
                ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
            granted(Manifest.permission.READ_EXTERNAL_STORAGE) &&
                granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

    private fun root(): File = Environment.getExternalStorageDirectory().canonicalFile

    /** An empty [path] means the root of shared storage. Anything outside it is refused. */
    fun resolve(path: String): File {
        val root = root()
        val f = (if (path.isBlank()) root else File(path)).canonicalFile
        if (f != root && !f.path.startsWith(root.path + File.separator)) {
            throw IOException("That location is outside shared storage")
        }
        if (AppPrefs.isBlocked(f)) throw IOException("This folder is protected in Transfer's settings")
        return f
    }

    private fun requireAccess(context: Context) {
        if (!hasAccess(context)) throw IOException("Storage access has not been allowed on the phone")
    }

    fun safeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.map { if (it.isISOControl() || it in "<>:\"|?*") '_' else it }
            .joinToString("").trim('.', ' ').take(150)
        return cleaned.ifEmpty { "file" }
    }

    private fun entry(f: File) =
        Entry(f.name, f.path, f.isDirectory, if (f.isDirectory) 0L else f.length(), f.lastModified())

    private fun sorted(list: List<Entry>) =
        list.sortedWith(compareByDescending<Entry> { it.dir }.thenBy { it.name.lowercase() })

    fun list(context: Context, path: String): Listing {
        requireAccess(context)
        val dir = resolve(path)
        val children = (dir.listFiles() ?: throw IOException("Cannot read this folder"))
            .filterNot { AppPrefs.isBlocked(it) } // protected folders are hidden completely
        val parent = if (dir == root()) null else dir.parentFile?.path
        return Listing(dir.path, parent, sorted(children.map { entry(it) }))
    }

    fun stat(context: Context, path: String): JSONObject {
        requireAccess(context)
        val f = resolve(path)
        if (!f.exists()) throw IOException("Not found")
        return JSONObject().put("name", f.name).put("path", f.path).put("dir", f.isDirectory)
            .put("size", if (f.isDirectory) 0L else f.length()).put("mtime", f.lastModified())
    }

    fun mkdir(context: Context, parent: String, name: String) {
        requireAccess(context)
        val target = File(resolve(parent), safeName(name))
        if (target.exists()) throw IOException("A file or folder with that name already exists")
        if (!target.mkdir()) throw IOException("Cannot create the folder")
    }

    fun rename(context: Context, path: String, newName: String) {
        requireAccess(context)
        val src = resolve(path)
        if (src == root()) throw IOException("Cannot rename this folder")
        if (AppPrefs.touchesBlocked(src)) throw IOException("This item is, or contains, a protected folder")
        val dst = File(src.parentFile, safeName(newName))
        if (dst.exists()) throw IOException("A file or folder with that name already exists")
        if (!src.renameTo(dst)) throw IOException("Cannot rename")
    }

    fun delete(context: Context, paths: List<String>) {
        requireAccess(context)
        for (p in paths) {
            val f = resolve(p)
            if (f == root()) throw IOException("Refusing to delete the storage root")
            if (AppPrefs.touchesBlocked(f)) throw IOException("This item is, or contains, a protected folder")
            if (!f.deleteRecursively()) throw IOException("Could not delete ${f.name}")
        }
    }

    fun search(context: Context, path: String, query: String): Listing {
        requireAccess(context)
        val q = query.trim().lowercase()
        val start = resolve(path)
        val out = ArrayList<Entry>()
        if (q.isNotEmpty()) {
            val stack = ArrayDeque<Pair<File, Int>>()
            stack.add(start to 0)
            while (stack.isNotEmpty() && out.size < 300) {
                val (dir, depth) = stack.removeLast()
                for (f in dir.listFiles().orEmpty()) {
                    if (AppPrefs.isBlocked(f)) continue
                    if (f.name.lowercase().contains(q)) out.add(entry(f))
                    if (out.size >= 300) break
                    if (f.isDirectory && depth < 10) stack.add(f to depth + 1)
                }
            }
        }
        return Listing(start.path, null, sorted(out))
    }

    fun uniqueFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        for (i in 1 until 10_000) {
            val f = File(dir, if (ext.isEmpty()) "$stem ($i)" else "$stem ($i).$ext")
            if (!f.exists()) return f
        }
        return File(dir, "$stem-${System.currentTimeMillis()}" + if (ext.isEmpty()) "" else ".$ext")
    }

    // ---- thumbnails ----

    fun thumbBitmap(path: String, px: Int): Bitmap? {
        val f = File(path)
        val ext = f.extension.lowercase()
        return try {
            when {
                Build.VERSION.SDK_INT >= 29 && ext in IMAGES -> ThumbnailUtils.createImageThumbnail(f, Size(px, px), null)
                Build.VERSION.SDK_INT >= 29 && ext in VIDEOS -> ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null)
                ext in IMAGES -> decodeSampled(path, px)
                ext in VIDEOS -> legacyVideoThumb(path)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyVideoThumb(path: String): Bitmap? =
        ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)

    private fun decodeSampled(path: String, px: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    fun thumbJpegBase64(context: Context, path: String, px: Int): String {
        requireAccess(context)
        resolve(path)
        val bmp = thumbBitmap(path, px) ?: throw IOException("No preview available")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
