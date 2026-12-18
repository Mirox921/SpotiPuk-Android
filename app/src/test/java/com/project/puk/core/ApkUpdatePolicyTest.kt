package com.project.puk.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class ApkUpdatePolicyTest {
    private val installed = ApkUpdatePolicy.Package("com.project.puk",18,setOf("release-key"))
    @Test fun onlyTrustedHttpsApkPathsAreAccepted() {
        assertTrue(ApkUpdatePolicy.trustedUrl("https://spotipuk.stream/downloads/latest.apk"))
        for (u in listOf("http://spotipuk.stream/downloads/x.apk","https://spotipuk.stream.attacker.test/downloads/x.apk",
            "https://user@spotipuk.stream/downloads/x.apk","https://spotipuk.stream:444/downloads/x.apk",
            "https://spotipuk.stream/downloads/../x.apk","https://spotipuk.stream/downloads/%2e%2e/x.apk",
            "https://spotipuk.stream/downloads/x.apk?target=other","https://spotipuk.stream/downloads/x.apk#fragment"))
            assertFalse(u,ApkUpdatePolicy.trustedUrl(u))
    }
    @Test fun otherPackageDowngradeUnexpectedVersionAndChangedSignerAreRejected() {
        val valid=installed.copy(version=19)
        assertNull(ApkUpdatePolicy.packageError(19,installed,valid))
        assertEquals(Lang.Key.UPDATE_INVALID_APK,ApkUpdatePolicy.packageError(19,installed,valid.copy(name="other.app")))
        assertEquals(Lang.Key.UPDATE_OLD_VERSION,ApkUpdatePolicy.packageError(18,installed,installed))
        assertEquals(Lang.Key.UPDATE_OLD_VERSION,ApkUpdatePolicy.packageError(20,installed,valid))
        for (signers in listOf(emptySet(),setOf("debug-key"),setOf("release-key","other-key")))
            assertEquals(Lang.Key.UPDATE_SIGNATURE_FAILED,ApkUpdatePolicy.packageError(19,installed,valid.copy(signers=signers)))
    }
    @Test fun completeBytesAreCopiedAndSingleByteCorruptionChangesChecksum() {
        val original=ByteArray(180000) { (it%251).toByte() }
        val out=ByteArrayOutputStream()
        val hash=ApkUpdatePolicy.copyHash(original.inputStream(),out)
        assertArrayEquals(original,out.toByteArray())
        assertEquals(MessageDigest.getInstance("SHA-256").digest(original).joinToString("") {"%02x".format(it)},hash)
        original[90000]=(original[90000].toInt() xor 1).toByte()
        assertNotEquals(hash,ApkUpdatePolicy.copyHash(original.inputStream(),ByteArrayOutputStream()))
        assertTrue(runCatching { ApkUpdatePolicy.copyHash(byteArrayOf().inputStream(),out) }.isFailure)
        assertTrue(ApkUpdatePolicy.validHash(hash));assertFalse(ApkUpdatePolicy.validHash("ab12"));assertFalse(ApkUpdatePolicy.validHash(null))
    }
    @Test fun cancellationStopsCopyBeforeOpeningInstaller() {
        val failure=CancellationException("cancel")
        try { ApkUpdatePolicy.copyHash(ByteArray(100).inputStream(),ByteArrayOutputStream()) { throw failure };fail() }
        catch(e: CancellationException) {assertSame(failure,e)}
    }
}
