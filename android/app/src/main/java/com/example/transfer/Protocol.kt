package com.example.transfer

import org.json.JSONArray
import org.json.JSONObject

/** What the PC shows in its QR code. */
data class Pairing(
    val host: String,
    val port: Int,
    val key: String,
    val fp: String,
    val name: String,
    /** Every address the PC offered; the phone uses whichever one answers. */
    val hosts: List<String> = listOf(host),
) {
    fun toJson(): String = JSONObject()
        .put("v", 1).put("host", host).put("hosts", hosts.toJsonArray()).put("port", port)
        .put("key", key).put("fp", fp).put("name", name)
        .toString()

    companion object {
        fun parse(text: String): Pairing? = try {
            val o = JSONObject(text)
            if (o.optInt("v") != 1) null
            else Pairing(
                host = o.getString("host"),
                hosts = (listOf(o.getString("host")) + o.optJSONArray("hosts").let { a ->
                    if (a == null) emptyList() else List(a.length()) { a.getString(it) }
                }).distinct(),
                port = o.getInt("port"),
                key = o.getString("key"),
                fp = o.getString("fp").lowercase(),
                name = o.optString("name", "PC"),
            )
        } catch (e: Exception) {
            null
        }
    }
}

data class Entry(val name: String, val path: String, val dir: Boolean, val size: Long, val mtime: Long)

data class Listing(val path: String, val parent: String?, val entries: List<Entry>)

fun Listing.toFields(): JSONObject {
    val arr = JSONArray()
    for (e in entries) {
        arr.put(
            JSONObject().put("name", e.name).put("path", e.path)
                .put("dir", e.dir).put("size", e.size).put("mtime", e.mtime)
        )
    }
    return JSONObject().put("path", path).put("parent", parent ?: JSONObject.NULL).put("entries", arr)
}

fun List<String>.toJsonArray(): JSONArray = JSONArray().also { a -> forEach { a.put(it) } }

fun JSONObject.stringList(key: String): List<String> {
    val a = optJSONArray(key) ?: return emptyList()
    return (0 until a.length()).map { a.getString(it) }
}

fun JSONObject.toListing(): Listing {
    val arr = getJSONArray("entries")
    val entries = (0 until arr.length()).map {
        val e = arr.getJSONObject(it)
        Entry(e.getString("name"), e.getString("path"), e.getBoolean("dir"), e.getLong("size"), e.optLong("mtime"))
    }
    return Listing(getString("path"), if (isNull("parent")) null else getString("parent"), entries)
}

fun errorJson(id: Long, message: String): JSONObject =
    JSONObject().put("t", "res").put("id", id).put("ok", false).put("error", message)
