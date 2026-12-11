package com.gitlab.mvysny.umn.core

import com.gitlab.mvysny.umn.sync.InMemoryGlobalLog
import org.h2.mvstore.MVStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.test.expect

class UMNTest {
    private val idx = IndexDef.simple<String, String>("identity", { setOf(it) }, String::class)

    // the configurations an app opens
    private val idxHashCode = IndexDef.simple("identityHashCode", { doc -> setOf(System.identityHashCode(doc)) }, Any::class)
    private fun openOnFile(options: UMN.Options.() -> Unit): UMN =
        UMN.open(MVStore.open(File.createTempFile("tmp", null).absolutePath), JavaDocumentSerializer, AutoTypeResolver, options)
    @Nested inner class Store : GenericUmnTestBattery() {
        override fun newUmn(): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver)
    }
    @Nested inner class StoreOnFile : GenericUmnTestBattery() {
        override fun newUmn(): UMN = openOnFile {}
    }
    @Nested inner class Indexed : GenericUmnTestBattery() {
        override fun newUmn(): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { indices(idxHashCode) }
    }
    @Nested inner class Synced : GenericUmnTestBattery() {
        override fun newUmn(): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { sync { InMemoryGlobalLog().newClient() } }
    }
    @Nested inner class IndexedAndSynced : GenericUmnTestBattery() {
        override fun newUmn(): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) {
            indices(idxHashCode)
            sync { InMemoryGlobalLog().newClient() }
        }
    }
    @Nested inner class IndexedAndSyncedOnFile : GenericUmnTestBattery() {
        override fun newUmn(): UMN = openOnFile {
            indices(idxHashCode)
            sync { InMemoryGlobalLog().newClient() }
        }
    }

    @Nested inner class RecordsEachChange {
        private val umn = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { sync { InMemoryGlobalLog().newClient() } }
        private val stringType = AutoTypeResolver.toType(String::class)
        private fun recorded(): List<LogRecord> = umn.syncer.mutationLog.drain()
        @AfterEach fun closeUmn() { umn.close() }

        @Test fun `initially nothing`() {
            expect(listOf()) { recorded() }
        }
        @Test fun `a create`() {
            val id = umn.create("kvak")
            expect(listOf(LogRecord.DocumentCreated("kvak", stringType, id))) { recorded() }
        }
        @Test fun `a create and an update`() {
            val id = umn.create("kvak")
            umn.update(id, "foo")
            expect(listOf(LogRecord.DocumentCreated("kvak", stringType, id), LogRecord.DocumentUpdated("foo", stringType, id))) { recorded() }
        }
        @Test fun `a create and a delete, drained once`() {
            val id = umn.create("kvak")
            umn.delete(id)
            expect(listOf(LogRecord.DocumentCreated("kvak", stringType, id), LogRecord.DocumentDeleted(id))) { recorded() }
            expect(listOf()) { recorded() }
        }
        @Test fun `threads changing one document record it in the order they store it`() {
            val id = umn.create("kvak")
            val start = CyclicBarrier(2)
            repeat(1000) { round ->
                (0..1).map { t -> thread { start.await(); umn.update(id, "$round-$t") } }.forEach { it.join() }
                val last = recorded().last() as LogRecord.DocumentUpdated
                expect(umn.get(id, String::class), "round $round") { last.document }
            }
        }
    }

    @Test fun `a document pulled from another node reaches its indices`() {
        val log = InMemoryGlobalLog()
        fun node() = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) {
            indices(idx)
            sync { log.newClient() }
        }.apply { syncer.start() }
        node().use { a ->
            node().use { b ->
                val id = a.create("hello")
                expectAsync(id) { b.index(idx).findFirstID(For.Key("hello")) }
            }
        }
    }

    @Test fun `reopens a file with its documents and indices`(@TempDir dir: File) {
        val file = File(dir, "node.db")
        val id = UMN.open(file, JavaDocumentSerializer, AutoTypeResolver) { indices(idx) }.use { it.create("hello") }
        UMN.open(file, JavaDocumentSerializer, AutoTypeResolver) { indices(idx) }.use { umn ->
            expect("hello") { umn.get(id, String::class) }
            expect(id) { umn.index(idx).findFirstID(For.Key("hello")) }
        }
    }

    @Test fun `a second open of an open file fails`(@TempDir dir: File) {
        val file = File(dir, "node.db")
        UMN.open(file, JavaDocumentSerializer, AutoTypeResolver).use {
            assertFailsWith<IllegalStateException> { UMN.open(file, JavaDocumentSerializer, AutoTypeResolver) }
        }
    }

    @Test fun `index() fails for an index open wasn't given`() {
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver).use { umn ->
            assertFailsWith<IllegalStateException> { umn.index(idx) }
        }
        val other = IndexDef.simple<Int, String>("length", { setOf(it.length) }, String::class)
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { indices(idx) }.use { umn ->
            assertFailsWith<IllegalStateException> { umn.index(other) }
        }
    }

    @Nested inner class OnceSynced {
        @TempDir lateinit var dir: File
        private val file: File get() = File(dir, "node.db")
        private fun open(options: UMN.Options.() -> Unit = {}): UMN = UMN.open(file, JavaDocumentSerializer, AutoTypeResolver, options)
        private fun openSynced(): UMN = open { sync { InMemoryGlobalLog().newClient() } }

        @Test fun `an open without sync fails, and leaves the file closed`() {
            openSynced().close()
            assertFailsWith<IllegalStateException> { open() }
            openSynced().close()
        }

        @Test fun `a read-only open without sync reads`() {
            val id = openSynced().use { it.create("doc") }
            UMN.open(MVStore.Builder().fileName(file.path).readOnly().open(), JavaDocumentSerializer, AutoTypeResolver).use { umn ->
                expect("doc") { umn.get(id, String::class) }
            }
        }

        @Test fun `a first open with sync killed before it filled the buffer opens without sync`() {
            // the marker's map, created before the fill, its entry written after it
            NodeStore.open(file, JavaDocumentSerializer, AutoTypeResolver).use { it.openUtilityMap<String, Boolean>("OUTGOING_BUFFER-marker") }
            open().close()
        }
    }

    @Test fun `syncer fails when opened without sync`() {
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver).use { umn ->
            assertFailsWith<IllegalStateException> { umn.syncer }
        }
    }
}
