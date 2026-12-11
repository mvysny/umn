package com.gitlab.mvysny.umn.core

import org.h2.mvstore.MVMap
import org.h2.mvstore.MVStore
import org.h2.mvstore.WriteBuffer
import org.h2.mvstore.type.DataType
import org.h2.mvstore.type.ObjectDataType
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer

/**
 * A node's one [MVStore]: its [documents], the map that syncs, and the node-local [UtilityMap]s where [Indices] and the sync
 * keep their state. A [commit] stores every write made before it, in every map, so a document, its index entries and its
 * outgoing record, committed after all three, are stored together (`R_mvstore_store_per_map`); node-local state kept in a
 * second MVStore would be committed apart from them. Its maps' names and encodings are the disk format
 * `D_frozen_0_15_formats` freezes.
 *
 * Thread-safe.
 *
 * @param mvStore closed by [close].
 * @property documents must be over [mvStore], or a commit misses them.
 */
internal class NodeStore(private val mvStore: MVStore, val documents: DocumentMap) : Closeable {
    constructor(mvStore: MVStore, serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver) :
        this(mvStore, DocumentMap(mvStore, serializer, typeToClassResolver))

    /**
     * Stores every write so far; see [MVStore.commit].
     */
    fun commit() {
        mvStore.commit()
    }

    override fun close() {
        mvStore.close()
    }

    val isReadOnly: Boolean get() = mvStore.isReadOnly

    /**
     * Guards [openUtilityMap] and [dropUtilityMap]: MVStore's `openMap()` isn't atomic while the map doesn't exist yet. Two
     * threads creating one map get a map each, and what is written through the one whose name binding loses is orphaned.
     */
    private val utilityMapLock = Any()

    /**
     * Opens the utility map [name], creating it if there's none: a node-local map, never synced, where UMN keeps its own
     * state:
     *
     * ```
     * private val indexState: UtilityMap<String, Boolean> = store.openUtilityMap("INDEX_STATE")
     * ```
     *
     * Taken names: `INDEX_STATE` and every `INDEX2_…` ([Indices], which drops an `INDEX2_` map whose index it isn't
     * passed), `CURRENT_LOG_PTR`, `OUTGOING_BUFFER` and `OUTGOING_BUFFER-marker` (the sync).
     *
     * A key or value that is a primitive, its wrapper, `String`, `UUID`, `Date`, `BigInteger`, `BigDecimal` or an array of
     * these is stored natively, as H2's `ObjectDataType` does; anything else through Java serialization, slow and tied to the
     * class's name, unless the map gets its own [keyType] and [valueType].
     */
    fun <K : Comparable<K>, V> openUtilityMap(name: String, keyType: DataType? = null, valueType: DataType? = null): UtilityMap<K, V> =
        synchronized(utilityMapLock) { MvstoreUtilityMap(mvStore, name, keyType, valueType) }

    /**
     * Frees a utility map's entries and forgets the map: the next [openUtilityMap] of [name] starts empty. Decodes none of
     * its keys or values, so it works when a class they name is gone. Does nothing when there's no such map.
     *
     * A [UtilityMap] opened on it before must not be used after.
     *
     * ## Implementation notes
     *
     * `removeMap(map)` clears the map, freeing its pages (`R_mvstore_removemap_leaks`), and needs it open. A map not open
     * yet is opened with [OpaqueDataType] (`R_mvstore_clear_reads_no_key`), as `removeMap(name)` would open it with
     * `ObjectDataType`, reading its keys; an open one is removed as it is, since `openMap()` would return it, asserting
     * the types match (`R_mvstore_object_array_keys`).
     */
    fun dropUtilityMap(name: String) {
        synchronized(utilityMapLock) {
            val mapName = "$UTILITY_MAP_PREFIX$name"
            // MVStore's own lookup, private there
            val id = mvStore.metaMap["name.$mapName"]?.toInt(16) ?: return
            val map: MVMap<Any, Any> = mvStore.getMap(id)
                ?: mvStore.openMap(mapName, MVMap.Builder<Any, Any>().keyType(OpaqueDataType).valueType(OpaqueDataType))
            mvStore.removeMap(map)
        }
    }

    /**
     * The names of the stored utility maps, as [openUtilityMap] and [dropUtilityMap] take them, whichever process or release
     * opened them.
     */
    fun utilityMapNames(): Set<String> =
        mvStore.mapNames.filter { it.startsWith(UTILITY_MAP_PREFIX) }.map { it.removePrefix(UTILITY_MAP_PREFIX) }.toSet()

    companion object {
        /**
         * The store [UMN.inMemory] opens.
         */
        fun inMemory(serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver): NodeStore =
            NodeStore(MVStore.open(null), serializer, typeToClassResolver)

        /**
         * The store [UMN.open] opens in [file].
         */
        fun open(file: File, serializer: DocumentSerializer, typeToClassResolver: TypeToClassResolver): NodeStore {
            LeakedPages.drop(file)
            return NodeStore(MVStore.Builder().compress().fileName(file.path).open(), serializer, typeToClassResolver)
        }
    }
}

/**
 * Starts the MVStore map name of each utility map, telling it from the documents' map.
 */
private const val UTILITY_MAP_PREFIX = "__"

/**
 * Obtain one through [NodeStore.openUtilityMap]: two constructors racing on a map not created yet split it in two.
 *
 * Thread-safe.
 */
internal class MvstoreUtilityMap<K: Comparable<K>, V>(store: MVStore, name: String, keyType: DataType?, valueType: DataType?) : UtilityMap<K, V> {
    override fun keyCount(): Int = map.size

    override fun keyPage(indexRange: IntRange): List<K> {
        if (indexRange.isEmpty()) return listOf()
        require(indexRange.start >= 0) { "$indexRange contains negative indices" }
        val startingKey = map.getKey(indexRange.first.toLong()) ?: return listOf()
        val length = minOf(indexRange.last.toLong() - indexRange.first + 1, Int.MAX_VALUE.toLong()).toInt()
        return map.keyIterator(startingKey).asSequence().take(length).toList()
    }

    override fun containsKey(key: K): Boolean = map.containsKey(key)

    override fun keyIterator(range: ClosedRange<K>?): Sequence<K> {
        if (range == null) return map.keyIterator(null).asSequence()
        if (range.isEmpty()) return emptySequence()
        val keySequence = map.keyIterator(range.start).asSequence()
        return keySequence.takeWhile { key -> key in range }
    }

    private val map: MVMap<K, V> = store.openMap("$UTILITY_MAP_PREFIX$name", MVMap.Builder<K, V>().keyType(keyType).valueType(valueType))
    override fun find(key: K): V? = map[key]
    override fun put(key: K, value: V?) {
        // here, not at serialization: MVStore serializes later, on its background writer thread
        require(key !is CompositeKey || !key.isRangeBound) { "$key is a range bound, not a key" }
        map.putOrRemove(key, value)
    }
    override fun getSmallestKey(): K? = map.firstKey()
    override fun getLargestKey(): K? = map.lastKey()

    override fun values(): Iterator<V> = map.values.iterator()

    override fun clear() {
        map.clear()
    }

    override fun isEmpty(): Boolean = map.isEmpty()

    override fun lowerKey(key: K): K? = map.lowerKey(key)
}

/**
 * Reads a page's keys, or a leaf's values, as one opaque blob: the rest of the page. For [NodeStore.dropUtilityMap],
 * whose `clear()` needs an inner page's child positions alone, which come before its keys (`R_mvstore_clear_reads_no_key`),
 * and for [LeakedPages]' walk, which needs only those. Never writes, never compares.
 *
 * A copy of H2's `MVStoreTool.GenericDataType`, package-private there.
 */
internal object OpaqueDataType : DataType {
    override fun compare(a: Any?, b: Any?): Int = throw UnsupportedOperationException("opaque, can't compare")

    override fun getMemory(obj: Any?): Int = (obj as ByteArray?)?.size ?: 0

    override fun write(buff: WriteBuffer, obj: Any?): Unit = throw UnsupportedOperationException("opaque, read-only")

    override fun write(buff: WriteBuffer, obj: Array<out Any?>, len: Int, key: Boolean): Unit =
        throw UnsupportedOperationException("opaque, read-only")

    override fun read(buff: ByteBuffer): Any? =
        if (buff.hasRemaining()) ByteArray(buff.remaining()).also { buff.get(it) } else null

    override fun read(buff: ByteBuffer, obj: Array<Any?>, len: Int, key: Boolean) {
        for (i in 0 until len) obj[i] = read(buff)
    }
}

/**
 * An index map's key type: [ObjectDataType], which also stores a [CompositeKey] as its `Object[]` of parts. Writes the same
 * bytes as a plain [ObjectDataType], which MVStore 1.4 doesn't record in the file (`R_mvstore_object_array_keys`), so
 * indices written before, and by 0.15, read unchanged.
 *
 * Only index maps: code reading a utility map with a raw `MVStore.openMap()`, such as `umn-compat-0.15`'s for the sync
 * maps, opens it with a plain [ObjectDataType], and one open map takes one key type.
 */
internal class CompositeKeyDataType : DataType {
    private val delegate = ObjectDataType()

    private fun toStorage(obj: Any?): Any? = if (obj is CompositeKey) obj.toStorage() else obj

    override fun compare(a: Any?, b: Any?): Int =
        if (a is CompositeKey && b is CompositeKey) a.compareTo(b) else delegate.compare(toStorage(a), toStorage(b))

    override fun getMemory(obj: Any?): Int = delegate.getMemory(toStorage(obj))

    override fun write(buff: WriteBuffer, obj: Any?) {
        delegate.write(buff, toStorage(obj))
    }

    override fun write(buff: WriteBuffer, obj: Array<out Any?>, len: Int, key: Boolean) {
        for (i in 0 until len) write(buff, obj[i])
    }

    // K is Comparable, so an array read back can only be a CompositeKey's parts
    override fun read(buff: ByteBuffer): Any? = delegate.read(buff).let { if (it is Array<*>) CompositeKey.fromStorage(it) else it }

    override fun read(buff: ByteBuffer, obj: Array<Any?>, len: Int, key: Boolean) {
        for (i in 0 until len) obj[i] = read(buff)
    }
}
