package compat;

import com.gitlab.mvysny.umn.core.IndexingUMN;
import com.gitlab.mvysny.umn.core.MvstoreUMN;
import com.gitlab.mvysny.umn.core.UMN;
import com.gitlab.mvysny.umn.sync.GlobalLogClient;
import com.gitlab.mvysny.umn.sync.SyncingUMN;
import com.gitlab.mvysny.umn.sync.SyncingUMNKt;
import kotlin.jvm.functions.Function0;
import org.h2.mvstore.MVStore;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * What {@link Node} needs that UMN 0.15 and HEAD spell differently: opening a node file the way Aedict does (aedict-common's
 * {@code UserDataUMN}), Aedict's kinds of indices, and reaching an index and the syncer. This copy compiles against 0.15;
 * {@code src/test/java} holds HEAD's, with the same members.
 *
 * <pre>{@code
 * UmnApi api = new UmnApi(file, () -> new ProxyClient(http, request, user, pass));
 * api.umn.create(new Category("Work"));
 * api.index(UmnApi.CATEGORY_BY_NAME).findFirstID(new For.Key<>("Work"));
 * api.startSync();
 * }</pre>
 */
final class UmnApi {
    static final IndexingUMN.IndexDef<String, Category, Category> CATEGORY_BY_NAME =
            IndexingUMN.IndexDef.Companion.simple("c_name", (Category c) -> Collections.singleton(c.name), Schema.CATEGORY);

    /**
     * A category's items in order, as Aedict's {@code idxCategoryItems}: a custom {@link java.io.Serializable} key.
     */
    static final IndexingUMN.IndexDef<ItemKey, Item, Item> ITEMS_OF_CATEGORY =
            IndexingUMN.IndexDef.Companion.simple("c_items", (Item i) -> Collections.singleton(new ItemKey(i.categoryId, i.ordinal)), Schema.ITEM);

    /**
     * Indexes an item but finds its category, as Aedict's {@code idxEntryRefKeyToCategory}.
     */
    static final IndexingUMN.IndexDef<String, Item, Category> CATEGORY_OF_TEXT =
            new IndexingUMN.IndexDef<>("c_text", (Item i) -> Collections.singleton(i.text), Schema.ITEM, Schema.CATEGORY, (id, i) -> i.categoryId);

    private static final Set<IndexingUMN.IndexDef<?, ?, ?>> INDICES =
            new HashSet<>(Arrays.asList(CATEGORY_BY_NAME, ITEMS_OF_CATEGORY, CATEGORY_OF_TEXT));

    final MVStore store;
    /**
     * The outermost wrapper, which every mutation goes through.
     */
    final UMN umn;
    private final IndexingUMN indexing;
    private final SyncingUMN syncing;

    /**
     * @param clientProvider {@code null} opens the node without the sync wrapper, so its changes queue nowhere
     */
    UmnApi(File file, Function0<GlobalLogClient> clientProvider) {
        store = new MVStore.Builder().fileName(file.getAbsolutePath()).compress().autoCommitBufferSize(256).open();
        indexing = new IndexingUMN(new MvstoreUMN(store, Schema.SERIALIZER, Schema.TYPES), INDICES);
        if (clientProvider == null) {
            syncing = null;
            umn = indexing;
        } else {
            syncing = SyncingUMNKt.syncing(indexing, clientProvider, Schema.SERIALIZER, false, false);
            umn = syncing;
        }
    }

    <K extends Comparable<K>, D, V> IndexingUMN.IndexImpl<K, D, V> index(IndexingUMN.IndexDef<K, D, V> def) {
        return indexing.getIndex(def);
    }

    /**
     * @throws IllegalStateException if opened without sync
     */
    void startSync() {
        if (syncing == null) {
            throw new IllegalStateException("opened without sync");
        }
        syncing.getSyncer().start();
    }

    /**
     * The bytes a node's store holds for {@code document}, as a {@code DocumentCreated2} record carries them.
     */
    static byte[] serialized(Object document) {
        MVStore store = new MVStore.Builder().open();
        try {
            MvstoreUMN umn = new MvstoreUMN(store, Schema.SERIALIZER, Schema.TYPES);
            UUID id = new UUID(0, 0);
            umn.create(document, id);
            return umn.findSerialized(id);
        } finally {
            store.close();
        }
    }
}
