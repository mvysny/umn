package com.gitlab.mvysny.umn.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.*
import kotlin.test.assertFailsWith
import kotlin.test.expect

/**
 * A generic test battery to test basic properties of a [UMN], whichever indices and sync it was opened with; run it as a
 * nested class:
 *
 * ```
 * @Nested inner class InMemory : GenericUmnTestBattery() {
 *     override fun newUmn(): UMN = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver)
 * }
 * ```
 *
 * The battery's own `@BeforeEach` calls [newUmn], before any `@BeforeEach` of a subclass:
 * set up what [newUmn] needs in an enclosing class.
 */
abstract class GenericUmnTestBattery {
    /**
     * Returns a new empty storage.
     */
    abstract fun newUmn(): UMN

    private lateinit var umn: UMN
    @BeforeEach fun createUmn() { umn = newUmn() }
    @AfterEach fun closeUmn() { umn.close() }

    @Test fun `document initially does not exist`() {
        val id = UUID.randomUUID()
        expect(false) { umn.exists(id) }
        expect(null) { umn.find(id, String::class) }
        expect(true) { umn.isEmpty() }
    }
    @Nested inner class Create {
        @Test fun `create of document should succeed`() {
            umn.create("testing document")
        }
        @Test fun `created document should exist`() {
            val id = umn.create("testing document")
            expect(true) { umn.exists(id) }
            expect(false) { umn.isEmpty() }
        }
    }
    @Test fun `re-reading of created document should succeed`() {
        val id = umn.create("testing document")
        expect("testing document") { umn.find(id, String::class)!! }
    }
    @Test fun `a boxed document reads back through its Kotlin primitive class`() {
        val id = umn.create(25L)
        expect(25L) { umn.get(id, Long::class) }
        expect(25L) { umn.find(id, Long::class) }
    }
    @Nested inner class Update {
        @Test fun `created document should be updatable`() {
            val id = umn.create("testing document")
            umn.update(id, "foo")
            expect("foo") { umn.get(id, String::class) }
        }
        @Test fun `update of non-existing document should fail`() {
            assertFailsWith<IllegalArgumentException> {
                umn.update(UUID.randomUUID(), "foo")
            }
        }
    }
    @Test fun `document no longer exists after delete`() {
        val id = umn.create("testing document")
        umn.delete(id)
        expect(false) { umn.exists(id) }
        expect(null) { umn.find(id, String::class) }
        expect(true) { umn.isEmpty() }
    }

    @Nested inner class GetSequenceOfIDs {
        @Test fun `initially it returns an empty value`() {
            expect(listOf()) { umn.getSequenceOfIDs().toList() }
        }
        @Test fun `creating document lists it in the sequence`() {
            val id = umn.create("any")
            expect(listOf(id)) { umn.getSequenceOfIDs().toList() }
        }
        @Test fun `creating+deleting document does not lists it in the sequence`() {
            val id = umn.create("any")
            umn.delete(id)
            expect(listOf()) { umn.getSequenceOfIDs().toList() }
        }
    }
}
