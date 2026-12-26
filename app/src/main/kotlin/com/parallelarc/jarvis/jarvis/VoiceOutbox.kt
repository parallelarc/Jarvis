package com.parallelarc.jarvis.jarvis

import java.io.File
import java.io.FileOutputStream

/** Finished uploads stay on the phone until the hub acknowledges their exact ID. */
internal class VoiceOutbox(private val directory: File) {
    private fun file(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,40}")))
        return File(directory, "$id.json")
    }

    @Synchronized
    fun enqueue(id: String, payload: String) {
        val target = file(id)
        if (target.isFile) {
            require(target.readText() == payload)
            return
        }
        directory.mkdirs()
        val tmp = File.createTempFile("upload", ".part", directory)
        try {
            FileOutputStream(tmp).use {
                it.write(payload.toByteArray())
                it.fd.sync()
            }
            check(tmp.renameTo(target))
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun pending(): List<File> = directory.listFiles().orEmpty()
        .filter { it.isFile && it.extension == "json" }
        .sortedBy { it.lastModified() }

    @Synchronized
    fun acknowledge(id: String) {
        if (id.matches(Regex("[A-Za-z0-9_-]{1,40}"))) file(id).delete()
    }
}
