package com.gitlab.mvysny.umn.core

import com.gitlab.mvysny.umn.sync.Backoff
import com.gitlab.mvysny.umn.sync.GlobalLogClient
import com.gitlab.mvysny.umn.sync.MutationLog
import com.gitlab.mvysny.umn.sync.Syncer
import org.h2.mvstore.MVStore
import java.io.Closeable
import java.io.File
import java.util.*
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.reflect.KClass

/**
 * A node's documents, keyed by generated UUIDs, with the indices and the sync [open] was given:
 *
 * ```
 * val umn = UMN.open(file, serializer, typeToClassResolver) {
 *     indices(idxSurname)
 *     sync { createProxyClient() }
 * }
 * val id = umn.create(Person("Martin", "Vysny"))
 * umn.index(idxSurname).findAllDocs(For.Key("Vysny"))
 * umn.syncer.start()
 * ```
 *
 * Open it the same way every time: an index left out has its entries cleared, and a store once opened with sync refuses
 * an open without it ([Options.sync]).
 *
 * Thread-safe.
 */
public class UMN private constructor(
    private val store: NodeStore,
    internal val indices: Indices,
    options: Options,
) : Closeable {
    /**
     * Held over each write, from reading the document it replaces to recording the change: threads changing one document
     * at once then store it, index it and record it in one order.
     */
    private val writeLock = ReentrantLock()

    private val documents: DocumentMap = store.documents

    private val sync: Syncer? = options.clientProvider?.let {
        Syncer(store, ::applyPulled, it, options.forceRestartSync, options.backoff)
    }

    /**
     * Records each change for the global log once the change is made: a record that fails to append throws, the change
     * kept.
     */
    private val log: MutationLog? = sync?.mutationLog

    /**
     * Stores [document] under a new ID, which it returns.
     */
    public fun create(document: Any): UUID = writeLock.withLock {
        val entriesFor = indices.prepare(document, null)
        val id = documents.create(document)
        // the value IDs need the ID the write assigns: one that fails takes the document back out
        val writeEntries = try {
            entriesFor(id)
        } catch (t: Throwable) {
            runCatching { documents.delete(id) }.exceptionOrNull()?.let { t.addSuppressed(it) }
            throw t
        }
        writeEntries()
        log?.onRecord(LogRecord.DocumentCreated(document, typeOf(document), id))
        id
    }

    /**
     * @param clazz only casts: the type stored with the document decides what it deserializes into.
     */
    public fun <V : Any> find(id: UUID, clazz: KClass<V>): V? = documents.find(id, clazz)

    /**
     * @param clazz only casts: the type stored with the document decides what it deserializes into.
     * @throws IllegalArgumentException if there's no document [id].
     */
    public fun <V : Any> get(id: UUID, clazz: KClass<V>): V = documents.get(id, clazz)

    public fun exists(id: UUID): Boolean = documents.exists(id)

    /**
     * @throws IllegalArgumentException if there's no document [id].
     */
    public fun update(id: UUID, document: Any): Unit = writeLock.withLock {
        replace(id, document)
        log?.onRecord(LogRecord.DocumentUpdated(document, typeOf(document), id))
    }

    /**
     * Deletes the document [id]; does nothing if there's none.
     */
    public fun delete(id: UUID): Unit = writeLock.withLock {
        remove(id)
        log?.onRecord(LogRecord.DocumentDeleted(id))
    }

    /**
     * Applies a record pulled from the global log, recording nothing: recorded, it would go back to the global log, and
     * come back again. Idempotent, as a node pulls its own records too: a create skips an existing document, an update a
     * missing one.
     */
    internal fun applyPulled(record: LogRecord): Unit = writeLock.withLock {
        when (record) {
            is LogRecord.DocumentCreated -> {
                val writeEntries = indices.prepare(record.document, null)(record.id)
                if (documents.create(record.document, record.id)) writeEntries()
            }
            is LogRecord.DocumentUpdated -> if (documents.exists(record.id)) replace(record.id, record.document)
            is LogRecord.DocumentDeleted -> remove(record.id)
            is LogRecord.DocumentCreated2 -> throw IllegalStateException("A record only an outgoing buffer holds: $record")
        }
    }

    /**
     * @throws IllegalArgumentException if there's no document [id].
     */
    private fun replace(id: UUID, document: Any) {
        if (indices.isEmpty()) return documents.update(id, document)
        val writeEntries = indices.prepare(document, documents.get(id, Any::class))(id)
        documents.update(id, document)
        writeEntries()
    }

    private fun remove(id: UUID) {
        if (indices.isEmpty()) return documents.delete(id)
        val old = documents.find(id, Any::class) ?: return
        val writeEntries = indices.prepare(null, old)(id)
        documents.delete(id)
        writeEntries()
    }

    private fun typeOf(document: Any): DocType = documents.typeToClassResolver.toType(document.javaClass.kotlin)

    /**
     * Every document's ID, in no particular order, read lazily. Documents may be changed or deleted while it is walked; it
     * doesn't see that, so it may return the ID of a document deleted meanwhile.
     */
    public fun getSequenceOfIDs(): Sequence<UUID> = documents.getSequenceOfIDs()

    public fun isEmpty(): Boolean = documents.isEmpty()

    /**
     * Runs [block], committing its changes once, as it returns, rather than each as it's made: for many changes in a row,
     * which with sync would pay a commit each (`D_commit_per_local_edit`).
     *
     * ```
     * umn.batch {
     *     notes.forEach { umn.update(it.id, it.copy(tags = it.tags + tag)) }
     * }
     * ```
     *
     * Not a transaction: a [block] that throws keeps the changes it made, committed as it throws. Until it returns, a kill may
     * lose them, and, rarely, keep a document without its outgoing record, never pushed (`R_mvstore_store_per_map`). Batches
     * nest, the outermost committing; changes other threads make meanwhile commit each. Without sync, [block] runs and then
     * commits.
     */
    public fun <T> batch(block: () -> T): T {
        log?.let { return it.batch(block) }
        try {
            return block()
        } finally {
            store.commit()
        }
    }

    /**
     * The index [def], to look documents up by its keys.
     * @throws IllegalStateException if [open] wasn't given [def].
     */
    public fun <K : Comparable<K>, D : Any, V : Any> index(def: IndexDef<K, D, V>): IndexImpl<K, D, V> =
        indices.getIndex(def)

    /**
     * Starts and stops the sync, and tells how far it got.
     * @throws IllegalStateException if [open] wasn't given a sync.
     */
    public val syncer: Syncer
        get() = checkNotNull(sync) { "This UMN was opened with no sync; pass UMN.open() a sync { }" }

    /**
     * Stops the sync, if any, then closes the store.
     */
    override fun close() {
        sync?.apply {
            close()
            awaitClose()
        }
        store.close()
    }

    /**
     * What [UMN.open] keeps beside the documents: indices, and a sync with a global log.
     */
    public class Options internal constructor() {
        internal var indices: Set<IndexDef<*, *, *>> = setOf()
        internal var clientProvider: (() -> GlobalLogClient)? = null
        internal var forceRestartSync: Boolean = false
        internal var backoff: Backoff = Backoff()

        /**
         * Keeps [indices] in step with every change, the synced ones included. [UMN.open] builds each one not built yet,
         * walking every document once, before it returns (`D_build_index_on_open`). An index once built is never rebuilt:
         * to change its [IndexDef.keyGetter] or key type, give it a new name. An index left out has its entries cleared, so
         * an open without this call clears every index the store holds.
         */
        public fun indices(indices: Set<IndexDef<*, *, *>>) {
            this.indices = indices
        }

        public fun indices(vararg indices: IndexDef<*, *, *>) {
            indices(indices.toSet())
        }

        /**
         * Records every change for the global log the clients of [clientProvider] reach; [UMN.syncer] starts the sync. A
         * store opened with sync for the first time records every document it holds as created.
         *
         * A change then commits before it returns, on the calling thread: a killed process keeps it, and its outgoing
         * record. A power cut may still lose it, as H2 doesn't sync the file to disk (`R_kill_vs_crash`). Many changes in a
         * row commit once with [UMN.batch].
         *
         * Once given, give it on every open: a store once opened with sync throws on an open without it, which would never
         * send the changes it made (`D_refuse_dropped_sync`). To pause syncing, leave [UMN.syncer] stopped: the changes wait
         * for it. A read-only store opens without it, as it can't change.
         *
         * @param clientProvider creates a client, not started yet, whenever the syncer connects: on [Syncer.start], and
         * after a failed connection, past a back-off. The syncer closes the client when it stops, or when its connection
         * fails. Called on the syncer's own thread, as are the client's methods.
         * @param forceRestartSync DANGEROUS: throws out this node's sync history, records every document anew, pushes it
         * all to the global log and pulls the global log from its start, which may duplicate records and overwrite data.
         * Only for moving the nodes to a new sync server. Stored by the time [UMN.open] returns: killed before then, the
         * node may forget the switch and pull the new server's log from the old one's position, skipping records for good,
         * so pass it on every start until an open with it has returned.
         */
        public fun sync(forceRestartSync: Boolean = false, clientProvider: () -> GlobalLogClient) {
            this.clientProvider = clientProvider
            this.forceRestartSync = forceRestartSync
        }
    }

    public companion object {
        /**
         * Opens the node's store in [file], creating it if there's none: compressed, with H2's defaults, which keep the
         * file small (`D_node_auto_compaction`).
         *
         * First rewrites the file into a copy without the pages H2 1.4.197 and 1.4.198 leaked into it, if it has any
         * (`D_drop_leaked_pages`). A leaked page keeps its chunk in the file for good, and keeps 1.4.200's background
         * writer rewriting the store for as long as it is open (`R_mvstore_197_meta_leak`). The first open of a file
         * walks every map's tree, and copies the file only if a page leaked; it then marks the file checked, so every
         * later open only reads that mark. On a desktop's cold start: 0.1 s for a clean file, 0.3–1 s for a copy of up
         * to 18 MB of live data, then a few ms; a phone takes several times that. A failed copy, or too little disk for
         * one, is logged and leaves the file as it was; a kill leaves the old file or the new one, whole.
         *
         * Blocks the calling thread, building new indices too ([Options.indices]).
         *
         * A store UMN 0.8 wrote opens empty: its untyped documents stay unread in the `ROOT` map, and every open logs an
         * ERROR.
         *
         * @throws IllegalStateException if H2 can't open the file, say another process holds its lock, or the store once
         * opened with sync and [options] give none ([Options.sync]).
         */
        public fun open(file: File, serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver,
                        options: Options.() -> Unit = {}): UMN {
            return open(NodeStore.open(file, serializer, typeToClassResolver), options)
        }

        /**
         * A node held in memory only, gone once closed: for tests, and for anything that needs no file. It serializes
         * documents and keys and orders keys exactly as a file-backed store does, so a document or an index key that
         * doesn't serialize fails here, not first in production.
         */
        public fun inMemory(serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver,
                            options: Options.() -> Unit = {}): UMN {
            return open(NodeStore.inMemory(serializer, typeToClassResolver), options)
        }

        /**
         * Opens a node over a [store] its caller opened, for tests and tools that open it their own way: read-only, with
         * tuned timers, or reading its maps raw. It skips what the [open] taking a file does before the store opens; a
         * store opened here keeps the default `autoCompactFillRate`, or its file only grows (`D_node_auto_compaction`).
         *
         * Never open two over one store: their syncers would share the outgoing buffer, and send every change twice.
         *
         * @param store closed by [close], or when this throws.
         * @throws IllegalStateException if [store] once opened with sync and [options] give none ([Options.sync]).
         */
        public fun open(store: MVStore, serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver,
                        options: Options.() -> Unit = {}): UMN {
            return open(NodeStore(store, serializer, typeToClassResolver), options)
        }

        /**
         * Opens a node over [store], which it closes if this throws.
         */
        internal fun open(store: NodeStore, options: Options.() -> Unit = {}): UMN = try {
            val opts = Options().apply(options)
            check(opts.clientProvider != null || store.isReadOnly || !Syncer.everOpenedOn(store)) {
                "This store once opened with sync, and its changes made without it would never be sent: pass UMN.open() " +
                        "its sync { }, and to pause syncing, leave the syncer stopped"
            }
            UMN(store, Indices(store, opts.indices), opts)
        } catch (t: Throwable) {
            // else the file stays locked until the JVM exits
            runCatching { store.close() }.exceptionOrNull()?.let { t.addSuppressed(it) }
            throw t
        }
    }
}

/**
 * Every document stored has a type associated. This resolver is able to provide a [KClass] for document type,
 * so that we can load and deserialize the document properly.
 */
public interface TypeToClassResolver {
    public fun toClass(type: DocType): KClass<*>
    public fun toType(clazz: KClass<*>): DocType
}

/**
 * The type of the document. [TypeToClassResolver] is used, to resolve type to class, which then is used by [DocumentSerializer]
 * to serialize/deserialize documents when they are sent to the global log. Every document must have a type.
 */
public typealias DocType = Short

/**
 * The serialized document itself. First two bytes are [DocType]; remaining bytes is the
 * serialized document itself, saved via the [DocumentSerializer].
 */
public typealias SerializedDocument = ByteArray

/**
 * A very simple key-value store. An internal API, used by various implementations of [UMN] to store stuff there. Should not be used by
 * [UMN] clients.
 *
 * Thread safety: to be decided, currently some implementors may be thread-unsafe.
 * @param K the type of the key, must be comparable so that the ranges can be looked up conveniently. Only a certain types of keys may
 * be supported by the underlying UMN storage type, check the storage documentation for details. Yet, at least [String] and [Long] must always
 * be supported.
 * @param V the value. Only a certain types of values may
 * be supported by the underlying UMN storage type, check the storage documentation for details. Yet, at least [String], [UUID], primitives
 * and sets/lists of primitives must always be supported.
 */
public interface UtilityMap<K: Comparable<K>, V> {
    /**
     * Finds a value under given [key]; returns null if nothing is stored there.
     */
    public fun find(key: K): V?

    /**
     * Puts [value] under given [key]; if the value is null the mapping is removed.
     */
    public fun put(key: K, value: V?)

    /**
     * Returns the smallest key currently stored in the map. Returns null if the map is empty.
     */
    public fun getSmallestKey(): K?

    /**
     * Returns the largest key currently stored in the map. Returns null if the map is empty.
     */
    public fun getLargestKey(): K?

    /**
     * Returns an iterator which walks over keys in given [range] in ascending order.
     *
     * The iterator must not throw [ConcurrentModificationException]
     * and must not be affected by any further modifications to the map.
     * @param range if null, all keys are enumerated.
     */
    public fun keyIterator(range: ClosedRange<K>? = null): Sequence<K>

    public fun containsKey(key: K): Boolean

    /**
     * Iterates over all values present in this map. The iteration follows the key order, ascending.
     *
     * The iterator must not throw [ConcurrentModificationException]
     * and must not be affected by any further modifications to the map.
     */
    public fun values(): Iterator<V>

    /**
     * Clears the map and removes all keys and values.
     */
    public fun clear()

    /**
     * Checks if there are no entries in the map.
     */
    public fun isEmpty(): Boolean

    /**
     * Get the largest key that is smaller than the given [key], or null if no
     * such key exists.
     */
    public fun lowerKey(key: K): K?

    /**
     * Returns the number of keys in this map.
     */
    public fun keyCount(): Int

    /**
     * Returns keys in given index range. O(log([keyCount]) + indexRange.size).
     * The range may exceed [keyCount], in such case fewer keys are returned.
     * @throws IllegalArgumentException if range includes negative indices.
     */
    public fun keyPage(indexRange: IntRange): List<K>
}
