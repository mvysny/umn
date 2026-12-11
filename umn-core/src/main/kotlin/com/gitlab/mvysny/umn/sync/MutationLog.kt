package com.gitlab.mvysny.umn.sync

import com.gitlab.mvysny.umn.core.*
import org.slf4j.LoggerFactory
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.reflect.KClass

/**
 * A [LogRecord]'s bytes, from [LogRecord.toByteArray]; plain bytes, no Java serialization.
 */
@Deprecated("Use ByteArray: the alias hid that a record is plain bytes", ReplaceWith("ByteArray"))
public typealias SerializedLogRecord = ByteArray

private object FailingSerializer : DocumentSerializer {
    override fun serialize(document: Any, dout: DataOutputStream) = throw RuntimeException("not expected to be called")
    override fun <T : Any> deserialize(clazz: KClass<T>, din: DataInputStream): T = throw RuntimeException("not expected to be called")
}

/**
 * Holds the mutation log of the UMN database, since the beginning of the database: each change made since is appended
 * through [onRecord].
 *
 * The log is MUTABLE. By reading, the log entries are removed from the log. This is intentional: this class
 * is intended to be used by the [Syncer] which pushes all changes to the server; pushed logs are no longer necessary
 * and may be deleted to reduce the database size.
 *
 * @param store the store whose documents a population records.
 * @param bufferName to which [UtilityMap] the mutation log will be stored.
 * @param serializer used to serialize documents to the log.
 * @param forceRepopulate if true, the [fifolog] will be destroyed and repopulated from the database. Use this when moving
 * sync to another sync server. Stored by the time the constructor returns; a kill before then may forget it.
 * @param onPopulate runs on every population, before the commit storing it: what it writes into [store] is stored before the
 * buffer counts as populated, and a kill mid-population runs it again on the next open (`D_refill_rewinds`).
 */
internal class MutationLog(
        private val store: NodeStore,
        bufferName: String,
        public val serializer: DocumentSerializer,
        public val forceRepopulate: Boolean,
        onPopulate: () -> Unit
) {
    constructor(store: NodeStore, bufferName: String, serializer: DocumentSerializer, forceRepopulate: Boolean) :
        this(store, bufferName, serializer, forceRepopulate, {})

    public val fifolog: AckFIFOBuffer<ByteArray>

    /**
     * How deep in [batch]es the current thread is.
     */
    private val batchDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    init {
        // buffer which stores the UMN mutation log.
        val map: UtilityMap<Long, ByteArray> = store.openUtilityMap(bufferName)
        val initialPopulationMarker = store.openUtilityMap<String, Boolean>("$bufferName-marker")
        fifolog = AckFIFOBuffer(map)
        val populated = initialPopulationMarker.find("isPopulated") != null
        if (forceRepopulate || !populated) {
            if (populated) {
                // stored before the clear: a kill mid-refill must leave no marker over a partial buffer
                initialPopulationMarker.put("isPopulated", null)
                store.commit()
            }
            fifolog.clear()

            // this UMN has not been synced yet. We need to "fake" the history by creating DocumentCreated
            // records for all existing documents.
            log.info("log history missing in $bufferName, creating fake from all current documents")
            check(map.isEmpty()) { "The FIFOBuffer was expected to be empty but it contains keys ${map.keyIterator(Long.MIN_VALUE..Long.MAX_VALUE).toList()}!!!" }
            var count = 0
            store.documents.getSequenceOfSerializedDocs().forEach {
                // the serializer is not going to be called by DocumentCreated2, we can pass in a dummy impl
                fifolog.append(LogRecord.DocumentCreated2(it.second, it.first).toByteArray(FailingSerializer))
                count++
            }
            onPopulate()
            // a stored marker must imply every record above; a kill before it repopulates on the next open
            store.commit()
            initialPopulationMarker.put("isPopulated", true)
            // else a kill within the auto-commit's second repopulates, pushing every document again
            store.commit()
            log.info("log history faked, FIFOBuffer should now have $count records")
        }
    }

    /**
     * Appends [logRecord], the record of a change already made, then commits, storing the two together before the change
     * returns (`D_commit_per_local_edit`); in a [batch], the batch commits instead.
     */
    fun onRecord(logRecord: LogRecord) {
        fifolog.append(logRecord.toByteArray(serializer))
        if (batchDepth.get() == 0) store.commit()
    }

    /**
     * Runs [block], [onRecord] committing nothing on this thread meanwhile; commits once as the outermost batch returns or
     * throws.
     */
    internal fun <T> batch(block: () -> T): T {
        batchDepth.set(batchDepth.get() + 1)
        try {
            return block()
        } finally {
            val depth = batchDepth.get() - 1
            if (depth == 0) {
                batchDepth.remove()
                store.commit()
            } else {
                batchDepth.set(depth)
            }
        }
    }

    /**
     * Empties this log. Warning! This operation is NOT atomic - if multiple threads call this, items are randomly drained to both
     * threads.
     */
    public fun drain(): List<LogRecord> =
        generateSequence { val item = fifolog.poll(); fifolog.ackLowest(); item }
            .map { LogRecord.fromByteArray(it, serializer, store.documents.typeToClassResolver)!! }
            .toList()

    public companion object {
        @JvmStatic
        private val log = LoggerFactory.getLogger(MutationLog::class.java)

        /**
         * Whether the buffer [bufferName] in [store] is populated, as a [MutationLog] leaves it once constructed; creates
         * no map.
         */
        internal fun isPopulated(store: NodeStore, bufferName: String): Boolean {
            val marker = "$bufferName-marker"
            return marker in store.utilityMapNames() && store.openUtilityMap<String, Boolean>(marker).find("isPopulated") != null
        }
    }
}
