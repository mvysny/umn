package com.gitlab.mvysny.umn.core

import org.junit.jupiter.api.Test
import java.util.*
import kotlin.test.assertFailsWith
import kotlin.test.expect

class LogRecordTest {
    private val stringType = AutoTypeResolver.toType(String::class)
    private val store = NodeStore.inMemory(JavaDocumentSerializer, AutoTypeResolver)
    private val umn = UMN.open(store)
    private fun LogRecord.roundTrip(): LogRecord? =
        LogRecord.fromByteArray(toByteArray(JavaDocumentSerializer), JavaDocumentSerializer, AutoTypeResolver)

    @Test fun `serialization round-trip`() {
        val id = UUID.randomUUID()
        listOf(LogRecord.DocumentCreated("kvak", stringType, id), LogRecord.DocumentUpdated("foo", stringType, id),
            LogRecord.DocumentDeleted(id)).forEach { record ->
            expect(record) { record.roundTrip() }
        }
        expect(null) { LogRecord.fromByteArray(null, JavaDocumentSerializer, AutoTypeResolver) }
    }

    @Test fun `DocumentCreated2 deserializes as DocumentCreated`() {
        val id = umn.create("kvak")
        val record = LogRecord.DocumentCreated2(store.documents.findSerialized(id)!!, id)
        expect(LogRecord.DocumentCreated("kvak", stringType, id)) { record.roundTrip() }
        assertFailsWith<IllegalStateException> { umn.applyPulled(record) }
    }

    @Test fun `unknown record type fails to deserialize`() {
        val bytes = serializeData { writeByte(25); writeLong(0L); writeLong(0L) }
        assertFailsWith<RuntimeException> { LogRecord.fromByteArray(bytes, JavaDocumentSerializer, AutoTypeResolver) }
    }

    @Test fun `applying records`() {
        val id = UUID.randomUUID()
        umn.applyPulled(LogRecord.DocumentCreated("kvak", stringType, id))
        expect("kvak") { umn.get(id, String::class) }
        umn.applyPulled(LogRecord.DocumentUpdated("foo", stringType, id))
        expect("foo") { umn.get(id, String::class) }
        umn.applyPulled(LogRecord.DocumentDeleted(id))
        expect(false) { umn.exists(id) }
        // an update of a deleted document must not resurrect it
        umn.applyPulled(LogRecord.DocumentUpdated("bar", stringType, id))
        expect(false) { umn.exists(id) }
    }
}
