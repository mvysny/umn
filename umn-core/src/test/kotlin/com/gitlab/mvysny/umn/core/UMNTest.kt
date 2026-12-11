package com.gitlab.mvysny.umn.core

import com.gitlab.mvysny.umn.sync.InMemoryGlobalLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFailsWith
import kotlin.test.expect

class UMNTest {
    private val idx = IndexDef.simple<String, String>("identity", { setOf(it) }, String::class)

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

    @Test fun `syncer fails when opened without sync`() {
        UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver).use { umn ->
            assertFailsWith<IllegalStateException> { umn.syncer }
        }
    }
}
