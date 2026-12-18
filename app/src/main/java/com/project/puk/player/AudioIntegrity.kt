package com.project.puk.player

import java.io.File
import java.security.MessageDigest

internal object AudioIntegrity {
    private val checked = object : LinkedHashMap<String, Boolean>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 256
    }
    fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
    fun valid(file: File, expected: String): Boolean {
        if (!expected.matches(Regex("[a-f0-9]{64}")) || !file.isFile) return false
        val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}:$expected"
        synchronized(checked) { checked[key]?.let { return it } }
        val valid = sha256(file) == expected
        synchronized(checked) { checked[key] = valid }
        return valid
    }
}
