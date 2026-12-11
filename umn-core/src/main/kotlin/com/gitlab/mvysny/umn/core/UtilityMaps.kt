package com.gitlab.mvysny.umn.core

import org.h2.mvstore.type.DataType

/**
 * The store's node-local maps, never synced, where UMN's wrappers keep their state. A wrapper opens its own through
 * its [delegate][UMN.delegate] chain:
 *
 * ```
 * private val indexState: UtilityMap<String, Boolean> = delegate.utilityMaps.open("INDEX_STATE")
 * ```
 *
 * Taken names: `INDEX_STATE` and every `INDEX2_…` ([IndexingUMN], which drops an `INDEX2_` map whose index it isn't
 * passed), `CURRENT_LOG_PTR`, `OUTGOING_BUFFER` and `OUTGOING_BUFFER-marker` (the sync).
 *
 * On [MvstoreUMN], a key or value that is a primitive, its wrapper, `String`, `UUID`, `Date`, `BigInteger`,
 * `BigDecimal` or an array of these is stored natively, as H2's `ObjectDataType` does; anything else through Java
 * serialization, slow and tied to the class's name, unless the map gets its own [DataType]s.
 *
 * Thread-safe.
 */
internal interface UtilityMaps {
    /**
     * Opens the map [name], creating it if there's none.
     *
     * @param keyType null stores keys as described above.
     * @param valueType null stores values as described above.
     */
    fun <K : Comparable<K>, V> open(name: String, keyType: DataType? = null, valueType: DataType? = null): UtilityMap<K, V>

    /**
     * Frees a map's entries and forgets the map: the next [open] of [name] starts empty. Decodes none of its keys or
     * values, so it works when a class they name is gone. Does nothing when there's no such map.
     *
     * A [UtilityMap] opened on it before must not be used after.
     */
    fun drop(name: String)

    /**
     * The names of the stored maps, as [open] and [drop] take them, whichever process or release opened them.
     */
    fun names(): Set<String>
}

/**
 * The utility maps of the store at the end of this [delegate][UMN.delegate] chain.
 *
 * @throws IllegalStateException if that store is neither [MvstoreUMN] nor [InMemoryUMN].
 */
@Suppress("DEPRECATION")
internal val UMN.utilityMaps: UtilityMaps
    get() = when (val store = generateSequence(this) { it.delegate }.last()) {
        is MvstoreUMN -> store.utilityMaps
        is InMemoryUMN -> store.utilityMaps
        else -> throw IllegalStateException("$store keeps no utility maps: end the UMN chain in an MvstoreUMN")
    }
