package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class CacheDownloadStoreTest {
    private val a = "171rxWDjFvjPeFjSHF4WS5"
    private val b = "31R8eTyaTxfuhcdOi5r9q8"
    private fun job(account: String = "one") = CacheDownload(account,"spotify:playlist:3XO9gH0pd8jkDLR7klVFfd","Музика","",false,
        listOf(b,a,b), 20000000, "https://spotipuk.stream/v1/dl/", creator="Author",
        names=mapOf(a to "Пісня", b to "Track"), sizes=mapOf(a to 10000000,b to 10000000))
    @Test fun interruptedPlaylistRetainsApprovalOrderOwnershipAndPerTrackFailures() {
        val root=Files.createTempDirectory("download-journal").toFile()
        try {
            val file=File(root,"queue.json");val store=CacheDownloadStore(file)
            val request=job();store.change {it+request+job("two")}
            store.update(request.id) {it.copy(failures=listOf(CacheDownloadFailure("spotify:track:$a","Пісня","CACHE_API_HTTP",listOf("503"))))}
            val restored=CacheDownloadStore(file).entries()
            assertEquals(2,restored.size);assertEquals("one",restored[0].account)
            assertEquals(listOf(b,a,b),restored[0].expectedIds);assertEquals("Author",restored[0].creator)
            assertEquals(20000000L,restored[0].approvedBytes);assertEquals("Пісня",restored[0].names[a])
            assertFalse(restored[0].finished);assertEquals("CACHE_API_HTTP",restored[0].failures.single().key)
            assertEquals(listOf("503"),restored[0].failures.single().args)
            store.update(request.id) {it.copy(finished=true)}
            assertTrue(CacheDownloadStore(file).entries().first {it.id==request.id}.finished)
            store.remove(request.id)
            assertEquals("two",store.entries().single().account)
        } finally {root.deleteRecursively()}
    }
    @Test fun concurrentEnqueueAndProgressCheckpointDoNotLoseEntries() {
        val root=Files.createTempDirectory("download-concurrent").toFile()
        try {
            val store=CacheDownloadStore(File(root,"queue.json"));val gate=CountDownLatch(1)
            val workers=(1..8).map {n->thread {gate.await();store.change {it+job("account$n")}}}
            gate.countDown();workers.forEach {it.join()}
            assertEquals(8,store.entries().size)
            assertEquals(8,store.entries().map {it.id}.toSet().size)
        } finally {root.deleteRecursively()}
    }
    @Test fun corruptOrOverCapacityJournalCannotOverwriteAcceptedQueue() {
        val root=Files.createTempDirectory("download-bounds").toFile()
        try {
            val file=File(root,"queue.json");val store=CacheDownloadStore(file)
            store.change {List(16) {job()}}
            val accepted=file.readBytes()
            assertTrue(runCatching {store.change {it+job()}}.isFailure)
            assertArrayEquals(accepted,file.readBytes())
            file.writeText("{broken")
            assertTrue(runCatching {store.change {emptyList()}}.isFailure)
            assertEquals("{broken",file.readText())
        } finally {root.deleteRecursively()}
    }
}
