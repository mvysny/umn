package com.gitlab.mvysny.umn.core

import org.h2.mvstore.MVMap
import org.h2.mvstore.MVStore
import org.slf4j.LoggerFactory
import java.io.*
import java.util.*
import kotlin.reflect.KClass

/**
 * Provides support for serializing/deserializing of objects. You can either use:
 * * The standard Java Serialization (by the means of [JavaDocumentSerializer])
 * * You can store the documents as JSON (say by using `Gson`)
 * * You can provide a completely custom serialization solution
 *
 * The document is always the last item of the stream, with no length in front of it, both in the store and in a
 * [LogRecord], whose bytes are frozen (`D_frozen_0_15_formats`). A format that doesn't mark its own end, ProtoBuf say,
 * reads the stream to its end; the README has a kotlinx.serialization example.
 */
public interface DocumentSerializer {
    /**
     * Serializes the [document] into the [dout] stream. Don't close the stream - it is automatically closed afterwards.
     * @param document the document to write to the stream.
     * @param dout write the document data here. Don't close. The stream is buffered or backed by a [ByteArrayOutputStream] so there is no
     * need to buffer it.
     */
    public fun serialize(document: Any, dout: DataOutputStream)

    /**
     * Deserializes the object of given [clazz] from given [din] input stream.
     * We need to know the class upfront: it is needed both by the JSON Serializer, and possibly by custom serializers.
     * @param din read the document data from here. No need to close. The stream is buffered or backed by a [ByteArrayInputStream] so
     * there is no need to buffer it.
     */
    public fun <T: Any> deserialize(clazz: KClass<T>, din: DataInputStream): T

    public fun serialize(document: Any): ByteArray = ByteArrayOutputStream().apply {
        serialize(document, DataOutputStream(this))
    }.toByteArray()

    public fun <T: Any> deserialize(clazz: KClass<T>, bytes: ByteArray): T = deserialize(clazz, DataInputStream(bytes.inputStream()))
}

/**
 * Uses standard Java Serialization to serialize/deserialize objects. **Do not use for production!**
 * * Unstable: The serialization format can change between different JVMs and between different JVM versions
 * * Slow
 * You should only be used for **testing** purposes.
 */
public object JavaDocumentSerializer : DocumentSerializer {
    override fun serialize(document: Any, dout: DataOutputStream) {
        ObjectOutputStream(dout).writeObject(document)
    }
    override fun <T : Any> deserialize(clazz: KClass<T>, din: DataInputStream): T = clazz.javaObjectType.cast(ObjectInputStream(din).readObject())
}

/**
 * A node's documents, the one map of its [NodeStore] that syncs: `ROOT2`, each document under its UUID, stored as its
 * [DocType], two bytes, then what [serializer] writes. [serializer] runs on every write and every read: nothing is cached.
 *
 * Thread-safe.
 *
 * @param store opens `ROOT2` in it.
 */
internal open class DocumentMap(store: MVStore, val serializer: DocumentSerializer, val typeToClassResolver: TypeToClassResolver) {
    private val map: MVMap<UUID, SerializedDocument> = store.openMap("ROOT2", MVMap.Builder<UUID, SerializedDocument>())

    init {
        // counted, not just found: the migration 0.18 and older ran left the map, emptied, in every store it migrated
        if (store.hasMap("ROOT")) {
            val v1Documents = store.openMap<UUID, ByteArray>("ROOT").size
            if (v1Documents > 0) {
                log.error("A UMN 0.8 store: its $v1Documents documents in the ROOT map stay unread, as no release since 0.19 " +
                        "migrates them; open the file with UMN 0.18 and call migrateV1V2() to read them")
            }
        }
    }

    private fun serialize(doc: Any): SerializedDocument = serializeData {
        val type = typeToClassResolver.toType(doc.javaClass.kotlin)
        writeShort(type.toInt())
        serializer.serialize(doc, this)
    }

    private fun deserialize(bytes: SerializedDocument): Pair<Any, Short> {
        val din = DataInputStream(ByteArrayInputStream(bytes))
        val type: DocType = din.readShort()
        return serializer.deserialize(typeToClassResolver.toClass(type), din) to type
    }

    fun create(document: Any): UUID {
        val id = UUID.randomUUID()
        map[id] = serialize(document)
        return id
    }

    /**
     * Puts [document] under [id], unless a document is there already: applies a synced record.
     * @return whether it put the document.
     */
    fun create(document: Any, id: UUID): Boolean
            = map.putIfAbsent(id, serialize(document)) == null

    fun <V : Any> find(id: UUID, clazz: KClass<V>): V? {
        val bytes = map[id]
        return if (bytes == null) null else clazz.javaObjectType.cast(deserialize(bytes).first)
    }

    /**
     * @throws IllegalArgumentException if there's no document [id].
     */
    fun <V : Any> get(id: UUID, clazz: KClass<V>): V = find(id, clazz) ?: throw IllegalArgumentException("No document with id $id")

    fun exists(id: UUID): Boolean = map.containsKey(id)

    fun update(id: UUID, document: Any) {
        map.computeIfPresent(id) { _, _ -> serialize(document) } ?: throw IllegalArgumentException("Document with $id does not exist" )
    }

    fun delete(id: UUID) {
        map.remove(id)
    }

    fun getSequenceOfIDs(): Sequence<UUID> = map.keyIterator(null).asSequence()

    fun findSerialized(id: UUID): SerializedDocument? = map[id]

    fun isEmpty(): Boolean = map.isEmpty()

    /**
     * Every document's ID and serialized form, read lazily, in no particular order; a document deleted while it is walked is
     * left out. Open for a test that kills the walk midway.
     */
    open fun getSequenceOfSerializedDocs(): Sequence<Pair<UUID, SerializedDocument>> = getSequenceOfIDs().mapNotNull { id ->
        val doc = findSerialized(id)
        if (doc == null) null else id to doc
    }

    private companion object {
        @JvmStatic
        private val log = LoggerFactory.getLogger(DocumentMap::class.java)
    }
}
