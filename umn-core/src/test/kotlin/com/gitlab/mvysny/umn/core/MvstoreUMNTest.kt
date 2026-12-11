package com.gitlab.mvysny.umn.core

import org.h2.mvstore.MVStore
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.expect

class MvstoreUMNTest {
    @Nested inner class InMemoryUtilityMaps : UtilityMapTestBattery() {
        override fun newStore(): MvstoreUMN = MvstoreUMN(MVStore.open(null), JavaDocumentSerializer, AutoTypeResolver)
    }

    @Nested inner class FileBasedUtilityMaps : UtilityMapTestBattery() {
        override fun newStore(): MvstoreUMN = createMvstoreUMN()
    }

    @Test fun `re-creating same document does nothing`() {
        MvstoreUMN.inMemory(JavaDocumentSerializer, AutoTypeResolver).use { store ->
            val id = store.create("testing document")
            expect(false) { store.create("foo", id) }
            expect("testing document") { store.get(id, String::class) }
        }
    }

    @Test fun `threads opening a new utility map at once all write into one map`() {
        MvstoreUMN(MVStore.open(null), JavaDocumentSerializer, AutoTypeResolver).use { umn ->
            repeat(20) { round ->
                val barrier = CyclicBarrier(8)
                List(8) { i ->
                    thread {
                        barrier.await()
                        umn.openUtilityMap<Int, String>("race$round").put(i, "foo")
                    }
                }.forEach { it.join() }
                expect(8, "round $round") { umn.openUtilityMap<Int, String>("race$round").keyCount() }
            }
        }
    }

    @Test fun `open() creates the store, and reopens it with its documents`(@TempDir dir: File) {
        val file = File(dir, "db")
        val id = MvstoreUMN.open(file, JavaDocumentSerializer, AutoTypeResolver).use { it.create("doc") }
        MvstoreUMN.open(file, JavaDocumentSerializer, AutoTypeResolver).use { expect("doc") { it.get(id, String::class) } }
    }

    @Nested inner class Umn08Store {
        /**
         * A store holding [documents] in UMN 0.8's `ROOT` map, as 0.8 wrote it, or as the migration left it emptied.
         */
        private fun storeWithRoot(documents: Int): MVStore = MVStore.open(null).apply {
            val root = openMap<UUID, ByteArray>("ROOT")
            repeat(documents) { root[UUID.randomUUID()] = byteArrayOf(1) }
        }

        /**
         * What [block] prints to `System.err`, which slf4j-simple looks up on every log call.
         */
        private fun stderrOf(block: () -> Unit): String {
            val original = System.err
            val captured = ByteArrayOutputStream()
            System.setErr(PrintStream(captured, true))
            try {
                block()
            } finally {
                System.setErr(original)
            }
            return captured.toString()
        }

        @Test fun `its documents are logged as unread, and stay in ROOT`() {
            val store = storeWithRoot(2)
            val err = stderrOf {
                MvstoreUMN(store, JavaDocumentSerializer, AutoTypeResolver).use { umn ->
                    expect(true) { umn.isEmpty() }
                    expect(2) { store.openMap<UUID, ByteArray>("ROOT").size }
                }
            }
            assertContains(err, "its 2 documents in the ROOT map stay unread")
        }

        @Test fun `a migrated store's emptied ROOT logs nothing`() {
            val err = stderrOf { MvstoreUMN(storeWithRoot(0), JavaDocumentSerializer, AutoTypeResolver).close() }
            expect(false) { "UMN 0.8 store" in err }
        }
    }
}
