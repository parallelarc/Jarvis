package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun sharedVolumes(context: Context): Map<String, Path> {
    val volumes = context.getSystemService(StorageManager::class.java).storageVolumes
    return buildMap {
        for (volume in volumes) {
            if (volume.state != Environment.MEDIA_MOUNTED && volume.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
            val name = if (volume.isPrimary) "primary" else volume.uuid ?: continue
            val root = volume.directory ?: continue
            put(name, root.toPath().toRealPath())
        }
    }
}

// Per bridge connection. Only list() can mint a read handle. Never accept a path for a read.
internal class PhoneFiles(
    private val volumes: () -> Map<String, Path>,
    private val allowed: () -> Boolean,
) {
    private data class Entry(
        val path: Path, val relative: String, val directory: Boolean, val bytes: Long,
        val modified: Long, val identity: Any?,
    )

    private val handles = linkedMapOf<String, Entry>()

    @Synchronized private fun remember(entry: Entry): String {
        val token = UUID.randomUUID().toString()
        if (handles.size >= 512) handles.remove(handles.keys.first())
        handles[token] = entry
        return token
    }

    private fun checkAccess() {
        if (!allowed()) throw MediaFailure("PHONE_FILES_PERMISSION_REQUIRED")
    }

    private fun privatePath(parts: List<String>): Boolean =
        parts.size >= 2 && parts[0].equals("Android", true) &&
            listOf("data", "obb", "sandbox").any { parts[1].equals(it, true) }

    private fun directory(path: String, roots: Map<String, Path>): Path {
        val parts = path.split('/')
        val root = roots[parts.first()] ?: throw MediaFailure("INVALID_PHONE_DIRECTORY")
        val rest = parts.drop(1)
        if (privatePath(rest) || rest.any { it.isEmpty() || it == "." || it == ".." || '\u0000' in it || '\\' in it }) {
            throw MediaFailure("INVALID_PHONE_DIRECTORY")
        }
        var dir = root
        for (part in rest) {
            dir = dir.resolve(part)
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw MediaFailure("INVALID_PHONE_DIRECTORY")
        }
        if (dir.toRealPath() != dir) throw MediaFailure("INVALID_PHONE_DIRECTORY")
        return dir
    }

    private fun entry(path: Path, relative: String): Entry? {
        val attr = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attr.isDirectory && !attr.isRegularFile) return null
        return Entry(path, relative, attr.isDirectory, if (attr.isDirectory) 0 else attr.size(),
            attr.lastModifiedTime().toMillis(), attr.fileKey())
    }

    fun list(request: JSONObject): JSONObject {
        checkAccess()
        val roots = volumes()
        val folder = request.optString("directory")
        val query = request.optString("query")
        val recurse = request.optBoolean("recursive") || query.isNotBlank()
        val start = request.optLong("fromMs", 0)
        val end = request.optLong("untilMs", Long.MAX_VALUE)
        val offset = request.optInt("offset", 0).coerceAtLeast(0)
        val limit = request.optInt("limit", 10).coerceIn(1, 20)
        val matches = mutableListOf<Entry>()
        val pending = ArrayDeque<Pair<String, Path>>()
        if (folder.isEmpty()) {
            for ((name, root) in roots) {
                if (recurse) pending.add(name to root) else entry(root, name)?.let { matches.add(it) }
            }
        } else pending.add(folder to directory(folder, roots))
        var complete = true
        while (pending.isNotEmpty()) {
            checkAccess()
            val (name, dir) = pending.removeLast()
            try {
                if (dir.toRealPath() != dir) throw IOException()
                Files.newDirectoryStream(dir).use { files ->
                    for (file in files) {
                        val relative = "$name/${file.fileName}"
                        if (privatePath(relative.substringAfter('/').split('/', limit = 3))) continue
                        val item = try {
                            entry(file, relative)
                        } catch (_: IOException) {
                            complete = false
                            null
                        } ?: continue
                        if (item.directory && recurse) pending.add(relative to file)
                        if ((!recurse || !item.directory) && item.modified in start until end &&
                            file.fileName.toString().contains(query, ignoreCase = true)) matches.add(item)
                    }
                }
            } catch (_: IOException) {
                if (name == folder) throw MediaFailure("PHONE_DIRECTORY_UNAVAILABLE")
                complete = false
            }
        }
        checkAccess()
        val order = when (request.optString("sort")) {
            "size" -> compareByDescending<Entry> { it.bytes }
            "name" -> compareBy { it.relative }
            else -> compareByDescending { it.modified }
        }
        matches.sortWith(order.thenBy { it.relative })
        val items = JSONArray()
        for (item in matches.asSequence().drop(offset).take(limit)) {
            val row = JSONObject().put("path", item.relative).put("directory", item.directory).put("modifiedMs", item.modified)
            if (!item.directory) row.put("bytes", item.bytes).put("fileId", remember(item))
            items.put(row)
        }
        val next = offset + items.length()
        return JSONObject().put("ok", true).put("items", items).put("listingComplete", complete)
            .put("nextOffset", next.takeIf { it < matches.size })
    }

    private fun verify(item: Entry) {
        checkAccess()
        val parent = directory(item.relative.substringBeforeLast('/'), volumes())
        if (parent != item.path.parent || item.path.toRealPath() != item.path || entry(item.path, item.relative) != item) {
            throw MediaFailure("PHONE_FILE_CHANGED")
        }
    }

    suspend fun read(id: String, offset: Long, count: Long, send: suspend (InputStream, JSONObject) -> Unit): JSONObject {
        checkAccess()
        val item = synchronized(this) { handles[id] } ?: throw MediaFailure("PHONE_FILE_ID_EXPIRED")
        if (offset < 0 || offset > item.bytes || count <= 0 || offset == item.bytes && offset > 0) {
            throw MediaFailure("INVALID_FILE_RANGE")
        }
        val size = minOf(count, item.bytes - offset)
        val receipt = JSONObject().put("ok", true).put("captureId", id).put("offset", offset)
            .put("totalBytes", item.bytes).put("extension", item.path.fileName.toString().substringAfterLast('.', "").take(16))
        verify(item)
        FileChannel.open(item.path, READ, NOFOLLOW_LINKS).use { channel ->
            verify(item)
            channel.position(offset)
            val source = Channels.newInputStream(channel)
            val bounded = object : InputStream() {
                var remaining = size
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    checkAccess()
                    if (remaining == 0L) return -1
                    val n = source.read(buffer, off, minOf(remaining, len.toLong()).toInt())
                    if (n < 0) throw MediaFailure("PHONE_FILE_CHANGED")
                    remaining -= n
                    return n
                }
            }
            send(bounded, receipt)
            if (bounded.remaining != 0L) throw MediaFailure("INCOMPLETE_ASSET")
            verify(item)
        }
        return receipt
    }
}
