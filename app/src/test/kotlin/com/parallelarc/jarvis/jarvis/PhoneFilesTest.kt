package com.parallelarc.jarvis.jarvis

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private var allowed = true
    private val files = PhoneFiles({ mapOf("primary" to root.toPath()) }) { allowed }

    private fun list(query: String = "", folder: String = "primary") =
        files.list(JSONObject().put("directory", folder).put("query", query)).getJSONArray("items")

    private fun read(id: String, offset: Long = 0, size: Long = 1024) = runBlocking {
        var copy = byteArrayOf()
        files.read(id, offset, size) { input, receipt ->
            streamAsset(input, receipt) { _, bytes -> copy += bytes }
        }
        copy
    }

    @Test fun exactRangeAndEmptyFilesAreReadOnly() {
        val doc = root.resolve("笔记.txt").apply { writeText("abcdef") }
        val row = list(".TXT").getJSONObject(0)
        assertEquals("primary/笔记.txt", row.getString("path"))
        assertFalse(row.has("data"))
        val id = row.getString("fileId")
        assertEquals("cd", read(id, 2, 2).decodeToString())
        assertEquals("ef", read(id, 4, 200).decodeToString())
        assertThrows(MediaFailure::class.java) { read(id, 9, 1) }
        assertEquals("abcdef", doc.readText())
        root.resolve("empty").createNewFile()
        assertEquals(0, read(list("empty").getJSONObject(0).getString("fileId")).size)
    }

    @Test fun traversalSymlinkAndPrivateAndroidDataAreRejected() {
        val secret = temp.newFile("outside")
        Files.createSymbolicLink(root.resolve("link").toPath(), secret.toPath())
        for (dir in listOf("Android/data", "Android/obb", "android/Sandbox")) {
            root.resolve(dir).mkdirs()
            root.resolve("$dir/secret").writeText("test")
        }
        root.resolve("Android/media").mkdirs()
        root.resolve("Android/media/visible").writeText("ok")
        assertEquals(0, list("secret").length())
        assertEquals(0, list("link").length())
        assertEquals(1, list("visible").length())
        for (dir in listOf("primary/..", "primary/Android/data", "/etc", "primary//folder", "content://files", "primary/link")) {
            assertThrows(MediaFailure::class.java) { list(folder = dir) }
        }
        assertThrows(MediaFailure::class.java) { read(secret.path) }
    }

    @Test fun revokedChangedReplacedAndDisconnectedHandlesFail() {
        val doc = root.resolve("doc").apply { writeText("one") }
        val id = list().getJSONObject(0).getString("fileId")
        allowed = false
        assertThrows(MediaFailure::class.java) { read(id) }
        assertThrows(MediaFailure::class.java) { list() }
        allowed = true
        doc.writeText("two words")
        assertThrows(MediaFailure::class.java) { read(id) }
        val newId = list().getJSONObject(0).getString("fileId")
        val fresh = PhoneFiles({ mapOf("primary" to root.toPath()) }) { true }
        assertThrows(MediaFailure::class.java) { runBlocking { fresh.read(newId, 0, 8) { _, _ -> fail() } } }
        doc.delete()
        Files.createSymbolicLink(doc.toPath(), temp.newFile("other").toPath())
        assertThrows(java.io.IOException::class.java) { read(newId) }
    }

    @Test fun sortAndPaginationUseOnlyMatchingRows() {
        val dir = root.resolve("nested").apply { mkdir() }
        for (i in 1..4) dir.resolve("$i.txt").writeBytes(ByteArray(i))
        val request = JSONObject().put("sort","size").put("query",".txt").put("limit",1).put("offset",1)
        val result = files.list(request)
        assertEquals(2,result.getInt("nextOffset"))
        assertEquals(3,result.getJSONArray("items").getJSONObject(0).getInt("bytes"))
        request.put("untilMs",1)
        assertEquals(0, files.list(request).getJSONArray("items").length())
    }
}
