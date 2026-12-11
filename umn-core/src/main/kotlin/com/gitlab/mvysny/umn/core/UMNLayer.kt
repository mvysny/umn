package com.gitlab.mvysny.umn.core

import java.io.Closeable
import java.util.*
import kotlin.reflect.KClass

/**
 * One layer of the stack behind the [UMN] facade: the [MvstoreUMN] store at the bottom, an [IndexingUMN] or
 * [AnnouncingUMN] wrapping the layer below and adding to its writes. A write to a lower layer bypasses those above it.
 */
internal interface UMNLayer : Closeable {
    /**
     * Puts a new [document] into the database, returning a new generated unique ID for the document.
     */
    public fun create(document: Any): UUID

    /**
     * Finds a document with given [id] and converts it to given [clazz]. If there is no such document or it has been deleted, returns null.
     * @param clazz only used for casting purposes - the actual document type is stored in the database.
     */
    public fun <V : Any> find(id: UUID, clazz: KClass<V>): V?

    /**
     * Low-level API, don't use. Finds a document with given [id] and returns its serialized form. If there is no such document or it has been deleted, returns null.
     */
    public fun findSerialized(id: UUID): SerializedDocument?

    /**
     * Checks whether a document with given [id] exists.
     */
    public fun exists(id: UUID): Boolean

    /**
     * Retrieves a document with given [id], failing if no such document exists.
     * @param clazz only used for casting purposes - the actual document type is stored in the database.
     * @throws IllegalArgumentException if no document with given ID exists.
     */
    public fun <V : Any> get(id: UUID, clazz: KClass<V>): V = find(id, clazz) ?: throw IllegalArgumentException("No document with id $id")

    /**
     * Overwrites a [document] with given [id]. The document must exist!
     * @throws IllegalArgumentException if no document with given ID exists.
     */
    public fun update(id: UUID, document: Any)

    /**
     * Deletes the document with given [id]. Does nothing if the document does not exist.
     */
    public fun delete(id: UUID)

    /**
     * INTERNAL USE ONLY. Puts a [document] with given [id] to the database.
     * Does nothing if there already is a document with given ID.
     *
     * Never use directly! Only used by [com.gitlab.mvysny.umn.sync.SyncingUMN] to apply changes. This function breaks the guarantee that a document
     * delete with given id is permanent and irreversible. @todo mavi why is this guarantee important and what would breaking of this cause?
     * @return true if the document was non-existent and was created, false if it already existed and nothing was done
     */
    public fun create(document: Any, id: UUID): Boolean

    /**
     * UMN employs the delegate pattern, e.g. [IndexingUMN] allows you to have document indices but it uses delegate [UMN]
     * to store those documents. Having delegate in the API allows you to find particular UMN wrapper in the chain of delegates.
     */
    public val delegate: UMNLayer?

    /**
     * Resolves [DocType] to Class so that [find]/[get] can deserialize document properly from the storage. Also used by [IndexingUMN.delete]
     * since it needs to load the document first, to properly remove indices.
     */
    public val typeToClassResolver: TypeToClassResolver

    /**
     * Returns a lazily evaluated sequence of all document IDs. No specific order is imposed.
     *
     * This function is faster than [getSequenceOfSerializedDocs] since it doesn't load the documents.
     *
     * It is safe to modify the UMN database (e.g. deleting documents) while iterating.
     * The sequence must not reflect further modifications; the sequence may thus return IDs of documents that were meanwhile deleted.
     */
    public fun getSequenceOfIDs(): Sequence<UUID>

    /**
     * Returns a lazily evaluated sequence of documents and their IDs present in the UMN. The documents are returned in no specific order.
     *
     * This function is slower than [getSequenceOfIDs] since it doesn't load the documents.
     *
     * It is safe to modify the UMN (e.g. deleting documents) while iterating.
     * The sequence must not reflect further modifications; however the sequence will only return documents that are still available.
     * @return a sequence of pairs; [Pair.first] is the document ID, [Pair.second] is the serialized document.
     */
    public fun getSequenceOfSerializedDocs(): Sequence<Pair<UUID, SerializedDocument>> = getSequenceOfIDs().mapNotNull { id ->
        val doc = findSerialized(id)
        if (doc == null) null else id to doc
    }

    /**
     * If true, the UMN is empty (there are no documents).
     */
    public fun isEmpty(): Boolean = getSequenceOfIDs().none()
}
