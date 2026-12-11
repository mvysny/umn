package com.gitlab.mvysny.umn.sync

import com.gitlab.mvysny.umn.core.*
import org.h2.mvstore.MVStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.expect

class MutationLogTest {
    @Nested inner class InMemory : MutationLogTestBattery() {
        override fun newStorage(): NodeStore = NodeStore.inMemory(JavaDocumentSerializer, AutoTypeResolver)
    }
    @Nested inner class OnMvstore : MutationLogTestBattery() {
        override fun newStorage(): NodeStore = createNodeStore()
    }

    @Nested inner class KillMidPopulation {
        @TempDir lateinit var dir: File
        private val file: File get() = File(dir, "node")

        /**
         * Creates 100 documents, then runs [populate] killed after the 50th document: a store, as MVStore's background writer
         * makes, then the kill.
         * @return the documents' IDs.
         */
        private fun killMidPopulation(populate: (NodeStore) -> Unit): List<UUID> {
            val store = MVStore.Builder().fileName(file.path).autoCommitDisabled().open()
            val node = NodeStore(store, KilledMidWalk(store, after = 50))
            val ids = (1..100).map { node.documents.create("doc $it") }
            node.commit()
            assertFailsWith<KilledException> { populate(node) }
            store.closeImmediately()
            return ids
        }

        private fun bufferedIds(forceRepopulate: Boolean = false): Set<UUID> = createNodeStore(file.path).use { reopened ->
            MutationLog(reopened, "OUTGOING_BUFFER", JavaDocumentSerializer, forceRepopulate).drain().map { it.id }.toSet()
        }

        @Test fun `the next open populates every document`() {
            val ids = killMidPopulation { MutationLog(it, "OUTGOING_BUFFER", JavaDocumentSerializer, false) }
            expect(ids.toSet()) { bufferedIds() }
        }

        @Test fun `the next open repopulates every document, after a kill mid-repopulation`() {
            createNodeStore(file.path).use { MutationLog(it, "OUTGOING_BUFFER", JavaDocumentSerializer, false).drain() }
            val ids = killMidPopulation { MutationLog(it, "OUTGOING_BUFFER", JavaDocumentSerializer, true) }
            expect(ids.toSet()) { bufferedIds() }
        }

        @Test fun `a kill right after the population keeps it`() {
            val store = MVStore.Builder().fileName(file.path).autoCommitDisabled().open()
            val node = NodeStore(store, JavaDocumentSerializer, AutoTypeResolver)
            node.documents.create("doc")
            MutationLog(node, "OUTGOING_BUFFER", JavaDocumentSerializer, false)
            store.closeImmediately()

            var populated = false
            createNodeStore(file.path).use { MutationLog(it, "OUTGOING_BUFFER", JavaDocumentSerializer, false) { populated = true } }
            expect(false) { populated }
        }
    }
}

internal class KilledException : RuntimeException("simulated kill")

/**
 * Documents whose walk commits the [store] after the [after]th, then throws [KilledException]:
 * `NodeStore(store, KilledMidWalk(store, after = 50))`.
 */
internal class KilledMidWalk(private val store: MVStore, private val after: Int) :
    DocumentMap(store, JavaDocumentSerializer, AutoTypeResolver) {
    override fun getSequenceOfSerializedDocs(): Sequence<Pair<UUID, SerializedDocument>> =
        super.getSequenceOfSerializedDocs().withIndex().map { (index, doc) ->
            if (index == after) {
                store.commit()
                throw KilledException()
            }
            doc
        }
}

/**
 * Tests the initial population of a [MutationLog]; run it like [GenericUmnTestBattery].
 */
abstract class MutationLogTestBattery {
    /**
     * Returns a new empty storage.
     */
    internal abstract fun newStorage(): NodeStore

    private lateinit var storage: NodeStore
    @BeforeEach fun createStorage() { storage = newStorage() }
    @AfterEach fun closeStorage() { storage.close() }
    private fun mutationLog(forceRepopulate: Boolean = false) =
        MutationLog(storage, "MUTATION_LOG", JavaDocumentSerializer, forceRepopulate)
    @Nested inner class InitialPopulation {
        @Test fun `initial population ignores deleted documents`() {
            storage.documents.delete(storage.documents.create("kvak"))
            val log = mutationLog()
            expect(listOf()) { log.drain() }
        }
        @Test fun `drain cleans the log`() {
            val id = storage.documents.create("kvak")
            storage.documents.update(id, "foo")
            val log = mutationLog()
            expect(listOf(LogRecord.DocumentCreated("foo", AutoTypeResolver.toType(String::class), id))) { log.drain() }
            expect(listOf()) { log.drain() }
        }
        @Test fun `initial population does not pick document updates`() {
            val id = storage.documents.create("kvak")
            storage.documents.update(id, "foo")
            val log = mutationLog()
            expect(listOf(LogRecord.DocumentCreated("foo", AutoTypeResolver.toType(String::class), id))) { log.drain() }
        }
        @Test fun `initial population runs only once`() {
            val id = storage.documents.create("kvak")
            var log = mutationLog()
            expect(listOf(LogRecord.DocumentCreated("kvak", AutoTypeResolver.toType(String::class), id))) { log.drain() }
            log = mutationLog()
            expect(listOf()) { log.drain() }
        }
        @Test fun `repopulation causes log to be populated two times`() {
            val id = storage.documents.create("kvak")
            var log = mutationLog()
            expect(listOf(LogRecord.DocumentCreated("kvak", AutoTypeResolver.toType(String::class), id))) { log.drain() }
            log = mutationLog(forceRepopulate = true)
            expect(listOf(LogRecord.DocumentCreated("kvak", AutoTypeResolver.toType(String::class), id))) { log.drain() }
        }
    }
}