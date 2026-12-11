package com.gitlab.mvysny.umn.sync.tester

import com.gitlab.mvysny.umn.core.AutoTypeResolver
import com.gitlab.mvysny.umn.core.JavaDocumentSerializer
import com.gitlab.mvysny.umn.core.UMN
import com.gitlab.mvysny.umn.sync.GlobalLogClient
import com.gitlab.mvysny.umn.sync.InMemoryGlobalLog
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.io.TempDir
import java.io.File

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
}
