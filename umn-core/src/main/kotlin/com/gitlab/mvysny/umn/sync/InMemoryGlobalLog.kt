package com.gitlab.mvysny.umn.sync

import com.gitlab.mvysny.umn.core.UMN
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A client of an [InMemoryGlobalLog]; [InMemoryGlobalLog.newClient] makes one.
 *
 * Thread-safe.
 */
public class InMemoryGlobalLogClient internal constructor(public val owner: InMemoryGlobalLog) : GlobalLogClient {
    override val isStarted: Boolean
        get() = started.get() && !closed.get()
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    internal var addCallback: () -> Unit = {}
    internal var receiveCallback: (record: ByteArray?) -> Unit = {}
    private var currentLogPointer: Long = 0L

    private fun checkNotClosed() {
        check(!closed.get()) { "Already closed" }
    }

    private fun checkNotStarted() {
        check(!started.get()) { "Already started" }
    }

    override fun start() {
        checkNotClosed()
        check(started.compareAndSet(false, true)) { "Already started" }
        owner.startClient(this, currentLogPointer)
    }

    override fun setAddCallback(callback: () -> Unit) {
        checkNotStarted()
        addCallback = callback
    }

    override fun setReceiverCallback(rewind: Long, callback: (record: ByteArray?) -> Unit) {
        require(rewind >= 0L) { "Parameter rewind: invalid value $rewind - must be 0 or greater" }
        checkNotStarted()
        currentLogPointer = rewind
        receiveCallback = callback
    }

    override fun addAsync(record: ByteArray) {
        check(started.get()) { "Not yet started" }
        checkNotClosed()
        owner.add(this, record)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            owner.close(this)
        }
    }

    @Synchronized
    internal fun onNewItem(record: ByteArray) {
        receiveCallback(record)
        currentLogPointer++
    }
}

/**
 * A global log held in memory, as a proxy server holds one user's, for tests: the nodes syncing through clients of one
 * log sync with each other, with no server, network or password.
 *
 * ```
 * val log = InMemoryGlobalLog()
 * fun node() = UMN.inMemory(serializer, typeToClassResolver) { sync { log.newClient() } }.apply { syncer.start() }
 * ```
 *
 * The README's "Testing Your App's Sync" has the whole test, and replays a recorded log.
 *
 * Thread-safe.
 * @param records the log's first records, each a [com.gitlab.mvysny.umn.core.LogRecord.toByteArray]: say a user's log
 * copied from a proxy server's file, which a node then pulls as a device would.
 */
public class InMemoryGlobalLog(records: Iterable<ByteArray> = listOf()) {
    private val clients = CopyOnWriteArrayList<InMemoryGlobalLogClient>()
    /**
     * Every record, in the order the log took them.
     */
    internal val log = CopyOnWriteArrayList<ByteArray>(records.toList())

    /**
     * How many records the log holds: a node has pulled them all once its [Syncer.pulledRecords] reaches this.
     */
    public val size: Long
        get() = log.size.toLong()

    public fun newClient() : GlobalLogClient = InMemoryGlobalLogClient(this)

    /**
     * Blocks until [nodes] are in step with this log: each has pushed every change made on it, and pulled every record
     * the log holds. Call it once the test's changes are made:
     *
     * ```
     * val id = phone.create(Person("Martin", "Vysny"))
     * log.awaitSettled(phone, tablet)
     * tablet.index(index).findFirstID(For.Key("Martin"))  // id
     * ```
     *
     * @param nodes each syncing through a client of this log, its syncer started.
     * @param timeoutMillis how long nothing may move: no record pushed or pulled by any of [nodes].
     * @throws LogRecordNotAppliedException as soon as a node stalls on a record it can't apply, naming the record.
     * @throws IllegalStateException if nothing moves for [timeoutMillis], say as a node's syncer isn't started.
     */
    public fun awaitSettled(vararg nodes: UMN, timeoutMillis: Long = 10_000) {
        var progress = listOf<Long>()
        var deadline = 0L
        while (true) {
            for (node in nodes) {
                val status = node.syncer.status
                if (status is SyncerStatus.Offline && status.cause is LogRecordNotAppliedException) throw status.cause
            }
            if (nodes.all { it.syncer.pendingChanges == 0L && it.syncer.pulledRecords == size }) return
            val now = nodes.flatMap { listOf(it.syncer.pendingChanges, it.syncer.pulledRecords) }
            if (now != progress) {
                progress = now
                deadline = System.nanoTime() + timeoutMillis * 1_000_000
            }
            check(System.nanoTime() < deadline) {
                "No sync progress in $timeoutMillis ms; the nodes' syncers: ${nodes.map { it.syncer.status }}"
            }
            Thread.sleep(10)
        }
    }

    /**
     * Replays the log from [retrieveLogFrom] to the [client], then announces new records to it.
     * Under the same lock as [add], so another client's record can neither break the replay nor
     * overtake it.
     */
    @Synchronized
    internal fun startClient(client: InMemoryGlobalLogClient, retrieveLogFrom: Long) {
        log.subList(retrieveLogFrom.toInt(), log.size).forEach { client.onNewItem(it) }
        clients.add(client)
    }

    internal fun close(client: InMemoryGlobalLogClient) {
        clients.remove(client)
    }

    @Synchronized
    internal fun add(client: InMemoryGlobalLogClient, record: ByteArray) {
        log.add(record)
        client.addCallback()
        clients.forEach { it.onNewItem(record) }
    }
}
