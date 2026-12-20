package com.example.transfer

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/** How a folder listing can be ordered. Folders always come first. */
enum class SortKey(val id: String, val label: String) {
    NameAsc("name", "Name (A\u2013Z)"),
    NameDesc("name-desc", "Name (Z\u2013A)"),
    Newest("new", "Newest first"),
    Oldest("old", "Oldest first"),
    Largest("big", "Largest first"),
    Smallest("small", "Smallest first"),
    Type("type", "Type");

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: NameAsc
    }
}

fun sortEntries(list: List<Entry>, key: SortKey): List<Entry> {
    val byName = compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
    val order: Comparator<Entry> = when (key) {
        SortKey.NameAsc -> byName
        SortKey.NameDesc -> byName.reversed()
        SortKey.Newest -> compareByDescending<Entry> { it.mtime }.then(byName)
        SortKey.Oldest -> compareBy<Entry> { it.mtime }.then(byName)
        SortKey.Largest -> compareByDescending<Entry> { it.size }.then(byName)
        SortKey.Smallest -> compareBy<Entry> { it.size }.then(byName)
        SortKey.Type -> compareBy<Entry> { it.name.substringAfterLast('.', "").lowercase() }.then(byName)
    }
    return list.sortedWith(compareByDescending<Entry> { it.dir }.then(order))
}

/**
 * The person's settings, kept on the phone and readable from anywhere (including the code that
 * answers the PC), plus the protected-folder guard that every file operation goes through.
 */
object AppPrefs {
    private lateinit var prefs: SharedPreferences

    var confirmClose by mutableStateOf(true)
        private set
    var hideDebug by mutableStateOf(true)
        private set
    var sortKey by mutableStateOf(SortKey.NameAsc)
        private set
    var blocked by mutableStateOf<List<String>>(emptyList())
        private set

    fun init(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        confirmClose = prefs.getBoolean("confirm_close", true)
        hideDebug = prefs.getBoolean("hide_debug", true)
        sortKey = SortKey.fromId(prefs.getString("sort", null))
        blocked = prefs.getStringSet("blocked", emptySet()).orEmpty().sorted()
    }

    fun changeConfirmClose(value: Boolean) {
        confirmClose = value
        prefs.edit().putBoolean("confirm_close", value).apply()
    }

    fun changeHideDebug(value: Boolean) {
        hideDebug = value
        prefs.edit().putBoolean("hide_debug", value).apply()
    }

    fun setSort(key: SortKey) {
        sortKey = key
        prefs.edit().putString("sort", key.id).apply()
    }

    private fun saveBlocked(list: List<String>) {
        blocked = list.sorted()
        prefs.edit().putStringSet("blocked", blocked.toSet()).apply()
    }

    /** Returns a message when the folder cannot be protected, or null when it was added. */
    fun block(path: String): String? {
        val root = Environment.getExternalStorageDirectory().canonicalFile
        val f = runCatching { File(path).canonicalFile }.getOrNull() ?: return "Cannot open that folder"
        if (!f.isDirectory) return "Choose a folder, not a file"
        if (f == root || !f.path.startsWith(root.path + File.separator)) return "Choose a folder inside the phone's storage"
        if (blocked.any { norm(it) == norm(f.path) }) return null
        saveBlocked(blocked + f.path)
        return null
    }

    fun unblock(path: String) {
        saveBlocked(blocked.filterNot { norm(it) == norm(path) })
    }

    private fun norm(p: String) = p.replace('\\', '/').trimEnd('/').lowercase()

    /** True when [f] is a protected folder or lies inside one. */
    fun isBlocked(f: File): Boolean {
        val list = blocked
        if (list.isEmpty()) return false
        val t = norm(f.absolutePath)
        return list.any { val b = norm(it); t == b || t.startsWith("$b/") }
    }

    /** True when [f] is inside a protected folder, or is a folder with one inside it. */
    fun touchesBlocked(f: File): Boolean {
        val list = blocked
        if (list.isEmpty()) return false
        val canon = runCatching { f.canonicalFile }.getOrDefault(f)
        val t = norm(canon.path)
        return list.any { val b = norm(it); t == b || t.startsWith("$b/") || b.startsWith("$t/") }
    }

    private val technical = Regex(
        "(?i)(exception|java\\.|javax\\.|failed to connect|connect failed|errno|eacces|eperm|econn|enetunreach|" +
            "ehostunreach|etimedout|ssl|socket|timed out|\\d{1,3}(\\.\\d{1,3}){3}|:\\d{4,5}\\b)"
    )

    /** Text safe to show: raw technical errors become a plain sentence while debug details are hidden. */
    fun display(message: String?, fallback: String = "Something went wrong. Please try again."): String {
        val m = message?.takeIf { it.isNotBlank() } ?: return fallback
        return if (hideDebug && technical.containsMatchIn(m)) fallback else m
    }
}
