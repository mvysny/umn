package com.gitlab.mvysny.umn.sync.tester

import com.gitlab.mvysny.umn.core.AutoTypeResolver
import com.gitlab.mvysny.umn.core.For
import com.gitlab.mvysny.umn.core.IndexDef
import com.gitlab.mvysny.umn.core.JavaDocumentSerializer
import com.gitlab.mvysny.umn.core.LogRecord
import com.gitlab.mvysny.umn.core.UMN
import com.gitlab.mvysny.umn.core.serializeData
import com.gitlab.mvysny.umn.sync.GlobalLogClient
import com.gitlab.mvysny.umn.sync.InMemoryGlobalLog
import com.gitlab.mvysny.umn.sync.LogRecordNotAppliedException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.expect

class InMemoryGlobalLogTest {
    private lateinit var log: InMemoryGlobalLog
    @BeforeEach fun createLog() { log = InMemoryGlobalLog() }

    @Nested inner class GlobalLogClientTests : GlobalLogClientTestBattery() {
        override fun newClient(): GlobalLogClient = log.newClient()
    }

    @Nested inner class WriterReaderOnInMemory : WriterReaderTestBattery(3) {
        override fun openNode(options: UMN.Options.() -> Unit): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver, options)
        override fun newClient(): GlobalLogClient = log.newClient()
    }

    @Nested inner class WriterReaderOnFile : WriterReaderTestBattery(3) {
        @TempDir lateinit var dir: File
        private var nodes = 0
        override fun openNode(options: UMN.Options.() -> Unit): UMN =
            UMN.open(File(dir, "node${nodes++}.db"), JavaDocumentSerializer, AutoTypeResolver, options)
        override fun newClient(): GlobalLogClient = log.newClient()
    }

    @Nested inner class Sync : SyncTestBattery(3) {
        override fun newClient(): GlobalLogClient = log.newClient()
    }

    // the README's "Testing Your App's Sync"
    private val idxSurname = IndexDef.simple<String, String>("surname", { setOf(it) }, String::class)
    private val stringType = AutoTypeResolver.toType(String::class)

    @Test fun `nodes sync through one log`() {
        fun node() = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) {
            indices(idxSurname)
            sync { log.newClient() }
        }.apply { syncer.start() }

        node().use { phone ->
            node().use { tablet ->
                val id = phone.create("Vysny")
                log.awaitSettled(phone, tablet)
                expect(id) { tablet.index(idxSurname).findFirstID(For.Key("Vysny")) }
            }
        }
    }

    @Test fun `a node pulls the records a log starts with`() {
        val id = UUID.randomUUID()
        val records = listOf(LogRecord.DocumentCreated("Vysny", stringType, id), LogRecord.DocumentUpdated("Vysna", stringType, id))
        val log = InMemoryGlobalLog(records.map { it.toByteArray(JavaDocumentSerializer) })
        expect(2L) { log.size }
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { sync { log.newClient() } }.use { umn ->
            umn.syncer.start()
            log.awaitSettled(umn)
            expect("Vysna") { umn.get(id, String::class) }
        }
    }

    @Test fun `a record that fails to apply stalls the pull at its index`() {
        fun created(doc: String) = LogRecord.DocumentCreated(doc, stringType, UUID.randomUUID()).toByteArray(JavaDocumentSerializer)
        val unknownType = serializeData { writeByte(25); writeLong(0L); writeLong(0L) }
        val log = InMemoryGlobalLog(listOf(created("a"), unknownType, created("b")))
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { sync { log.newClient() } }.use { umn ->
            umn.syncer.start()
            expect(1L) { assertFailsWith<LogRecordNotAppliedException> { log.awaitSettled(umn) }.logIndex }
            expect(1L) { umn.syncer.pulledRecords }
        }
    }

    @Test fun `awaitSettled fails once nothing moves`() {
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) { sync { log.newClient() } }.use { umn ->
            umn.create("never pushed: the syncer isn't started")
            assertFailsWith<IllegalStateException> { log.awaitSettled(umn, timeoutMillis = 200) }
        }
    }
}
