package com.project.puk.player

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Pinned at build time; never executes an engine supplied by the control server. */
internal object BundledDlEngine {
    const val VERSION = "2026.12.06"
    const val SHA256 = "72dc239eb5d7706361f166198753981d5353ef2d44672d0a5034a57ce595b26d"
    // The SDK's destroyChildProcesses passes a UUID to pstree instead of a PID.
    // Isolate this Python invocation, then terminate its entire group on SIGTERM.
    // The checked upstream zip remains unmodified in yt-dlp.bundle.
    private val launcher = """
        import os, runpy, signal, threading, time
        parent = os.getppid()
        try:
            os.setsid()
        except PermissionError:
            if os.getpgrp() != os.getpid():
                raise
        def terminate(signum, frame):
            os.killpg(os.getpgrp(), signal.SIGKILL)
        signal.signal(signal.SIGTERM, terminate)
        signal.signal(signal.SIGINT, terminate)
        def watch_parent():
            while True:
                time.sleep(1)
                if os.getppid() != parent:
                    terminate(None, None)
        threading.Thread(target=watch_parent, daemon=True).start()
        runpy.run_path(os.path.join(os.path.dirname(__file__), 'yt-dlp.bundle'), run_name='__main__')
    """.trimIndent().plus("\n").toByteArray()

    fun installLauncher(destination: File) {
        if (destination.isFile && destination.length()==launcher.size.toLong() && destination.readBytes().contentEquals(launcher)) return
        val temp = File(destination.parentFile,"launcher.part")
        try {
            temp.outputStream().use {it.write(launcher);it.fd.sync()}
            check(temp.renameTo(destination))
        } finally {temp.delete()}
    }

    fun install(destination: File, source: () -> InputStream, expectedSha256: String = SHA256) {
        fun digest(file: File): String = file.inputStream().use { input ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
            hash.digest().joinToString("") { "%02x".format(it) }
        }
        if (destination.isFile && digest(destination) == expectedSha256) return
        check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
        val temp = File(destination.parentFile, "${destination.name}.pinned.part")
        try {
            source().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            if (digest(temp) != expectedSha256) throw IOException("Bundled engine checksum mismatch")
            if (!temp.renameTo(destination)) throw IOException("Cannot install bundled engine")
        } finally { temp.delete() }
    }
}
