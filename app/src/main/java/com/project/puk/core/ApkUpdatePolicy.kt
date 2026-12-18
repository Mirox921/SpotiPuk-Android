package com.project.puk.core

import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest

internal object ApkUpdatePolicy {
    const val PACKAGE = "com.project.puk"
    const val MAX_BYTES = 512L * 1024 * 1024
    fun trustedUrl(value: String) = runCatching {
        val u = URI(value)
        u.scheme == "https" && u.host == "spotipuk.stream" && u.port in setOf(-1,443) && u.rawUserInfo == null &&
            u.rawQuery == null && u.rawFragment == null && u.rawPath.startsWith("/downloads/") && u.rawPath.endsWith(".apk") &&
            Regex("/[A-Za-z0-9_./-]+").matches(u.rawPath) && u.rawPath.split('/').none { it == "." || it == ".." }
    }.getOrDefault(false)
    fun validHash(value: String?) = value != null && Regex("[a-fA-F0-9]{64}").matches(value)
    data class Package(val name: String, val version: Long, val signers: Set<String>)
    fun packageError(expectedVersion: Int, installed: Package, candidate: Package): Lang.Key? = when {
        installed.name != PACKAGE || candidate.name != installed.name -> Lang.Key.UPDATE_INVALID_APK
        candidate.version != expectedVersion.toLong() || candidate.version <= installed.version -> Lang.Key.UPDATE_OLD_VERSION
        installed.signers.isEmpty() || candidate.signers != installed.signers -> Lang.Key.UPDATE_SIGNATURE_FAILED
        else -> null
    }
    fun copyHash(input: InputStream, output: OutputStream, tick: () -> Unit = {}): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            tick()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= MAX_BYTES) { "APK exceeds size limit" }
            output.write(buffer,0,count); hash.update(buffer,0,count)
        }
        require(total > 0) { "Empty APK" }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
}
