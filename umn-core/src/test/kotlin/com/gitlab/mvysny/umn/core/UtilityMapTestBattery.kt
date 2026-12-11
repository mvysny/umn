package com.gitlab.mvysny.umn.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.expect

/**
 * Tests the [UtilityMap]s of an [MvstoreUMN]; run it like [GenericUmnTestBattery].
 */
abstract class UtilityMapTestBattery {
    /**
     * Returns a new empty store.
     */
    internal abstract fun newStore(): MvstoreUMN

    private lateinit var store: MvstoreUMN
    private lateinit var map: UtilityMap<Long, String>
    @BeforeEach fun openMap() {
        store = newStore()
        map = store.openUtilityMap("testing")
    }
    @AfterEach fun closeStore() { store.close() }

    @Test fun `the utility maps' names list the maps opened, not those dropped`() {
        store.openUtilityMap<Long, String>("other")
        expect(setOf("testing", "other")) { store.utilityMapNames() intersect setOf("testing", "other", "never opened") }
        store.dropUtilityMap("other")
        expect(setOf("testing")) { store.utilityMapNames() intersect setOf("testing", "other") }
    }

    @Test fun `The map is initially empty`() {
        expect(null) { map.getLargestKey() }
        expect(null) { map.getSmallestKey() }
        expect(true) { map.isEmpty() }
        expect(listOf()) { map.keyIterator().toList() }
        expect(listOf()) { map.keyPage(0..10000).toList() }
        expect(listOf()) { map.keyPage(IntRange.EMPTY).toList() }
        (0..1000).forEach { key ->
            expect(null) { map.find(key.toLong()) }
        }
        expect(listOf()) { map.keyIterator(0L..10000L).asSequence().toList() }
        expect(0) { map.keyCount() }
    }

    @Test fun `Adding one item`() {
        map.put(10L, "Hello world")
        expect(10L) { map.getLargestKey() }
        expect(10L) { map.getSmallestKey() }
        expect(listOf(10L)) { map.keyIterator().toList() }
        expect(listOf(10L)) { map.keyPage(0..10000).toList() }
        expect(listOf()) { map.keyPage(IntRange.EMPTY).toList() }
        (0..1000).forEach { key ->
            expect(if (key == 10) "Hello world" else null) { map.find(key.toLong()) }
        }
        expect(listOf(10L)) { map.keyIterator(0L..10000L).asSequence().toList() }
        expect(false) { map.isEmpty() }
        expect(1) { map.keyCount() }
    }

    @Test fun `Adding one item and removing it falls back to empty map`() {
        map.put(10L, "Hello world")
        map.put(10L, null)
        expect(null) { map.getLargestKey() }
        expect(null) { map.getSmallestKey() }
        expect(listOf()) { map.keyIterator(0L..10000L).asSequence().toList() }
        expect(listOf()) { map.keyIterator().toList() }
        expect(listOf()) { map.keyPage(0..10000).toList() }
        expect(listOf()) { map.keyPage(IntRange.EMPTY).toList() }
        expect(0) { map.keyCount() }
    }

    @Test fun `values() returns all values`() {
        map.put(10L, "Hello world")
        map.put(20L, "Goodbye world")
        expect(listOf("Goodbye world", "Hello world")) { map.values().asSequence().toList().sorted() }
        expect(2) { map.keyCount() }
        expect(listOf(10L, 20L)) { map.keyPage(0..10000).toList() }
        expect(listOf()) { map.keyPage(IntRange.EMPTY).toList() }
    }

    @Test fun `values() is empty for an empty map`() {
        expect(listOf()) { map.values().asSequence().toList() }
    }

    @Test fun `clearing the map removes all keys`() {
        map.put(10L, "Hello world")
        map.clear()
        expect(null) { map.getLargestKey() }
        expect(null) { map.getSmallestKey() }
        expect(true) { map.isEmpty() }
        expect(listOf()) { map.keyIterator().toList() }
        expect(listOf()) { map.keyPage(0..10000).toList() }
        expect(listOf()) { map.keyPage(IntRange.EMPTY).toList() }
        expect(0) { map.keyCount() }
    }

    @Test fun `iterating values works even if the mappings are meanwhile deleted`() {
        (0..10L).forEach { map.put(it, "$it") }
        val encountered = mutableSetOf<Long>()
        for (value in map.values()) {
            encountered.add(value.toLong())
            (0..10L).forEach { map.put(it, null) }
        }
        expect(null) { map.getLargestKey() }
        expect(null) { map.getSmallestKey() }
        expect((0..10L).toList()) { encountered.toList() }
    }

    @Test fun `lowerKey()`() {
        (0..9L).forEach { map.put(it, "$it") }
        expect(7) { map.lowerKey(8) }
        expect(8) { map.lowerKey(9) }
        expect(1) { map.lowerKey(2) }
        expect(0) { map.lowerKey(1) }
        expect(null) { map.lowerKey(0) }
    }
}
