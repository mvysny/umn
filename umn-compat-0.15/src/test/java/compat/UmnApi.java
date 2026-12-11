package compat;

import com.gitlab.mvysny.umn.core.DocumentMap;
import com.gitlab.mvysny.umn.core.IndexDef;
import com.gitlab.mvysny.umn.core.IndexImpl;
import com.gitlab.mvysny.umn.core.NodeStore;
import com.gitlab.mvysny.umn.core.UMN;
import com.gitlab.mvysny.umn.sync.GlobalLogClient;
import kotlin.Unit;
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
 * {@code UserDataUMN}), Aedict's kinds of indices, and reaching an index and the syncer. This copy compiles against HEAD;
 * {@code src/old/java} holds 0.15's, with the same members.
 *
 * <pre>{@code
 * UmnApi api = new UmnApi(file, () -> new ProxyClient(http, request, user, pass));
 * api.umn.create(new Category("Work"));
 * api.index(UmnApi.CATEGORY_BY_NAME).findFirstID(new For.Key<>("Work"));
 * api.startSync();
 * }</pre>
 */
final class UmnApi {
    static final IndexDef<String, Category, Category> CATEGORY_BY_NAME =
            IndexDef.Companion.simple("c_name", (Category c) -> Collections.singleton(c.name), Schema.CATEGORY);

    /**
     * A category's items in order, as Aedict's {@code idxCategoryItems}: a custom {@link java.io.Serializable} key.
     */
    static final IndexDef<ItemKey, Item, Item> ITEMS_OF_CATEGORY =
            IndexDef.Companion.simple("c_items", (Item i) -> Collections.singleton(new ItemKey(i.categoryId, i.ordinal)), Schema.ITEM);

    /**
     * Indexes an item but finds its category, as Aedict's {@code idxEntryRefKeyToCategory}.
     */
    static final IndexDef<String, Item, Category> CATEGORY_OF_TEXT =
            new IndexDef<>("c_text", (Item i) -> Collections.singleton(i.text), Schema.ITEM, Schema.CATEGORY, (id, i) -> i.categoryId);

    private static final Set<IndexDef<?, ?, ?>> INDICES =
            new HashSet<>(Arrays.asList(CATEGORY_BY_NAME, ITEMS_OF_CATEGORY, CATEGORY_OF_TEXT));

    final MVStore store;
    final UMN umn;

    /**
     * @param clientProvider {@code null} opens the node without sync, so its changes queue nowhere
     */
    UmnApi(File file, Function0<GlobalLogClient> clientProvider) {
        store = new MVStore.Builder().fileName(file.getAbsolutePath()).compress().autoCommitBufferSize(256).open();
        umn = UMN.Companion.open(store, Schema.SERIALIZER, Schema.TYPES, options -> {
            options.indices(INDICES);
            if (clientProvider != null) {
                options.sync(false, clientProvider);
            }
            return Unit.INSTANCE;
        });
    }

    <K extends Comparable<K>, D, V> IndexImpl<K, D, V> index(IndexDef<K, D, V> def) {
        return umn.index(def);
    }

    /**
     * @throws IllegalStateException if opened without sync
     */
    void startSync() {
        umn.getSyncer().start();
    }

    /**
     * The bytes a node's store holds for {@code document}, as a {@code DocumentCreated2} record carries them.
     * {@code NodeStore} and {@code DocumentMap} are internal to HEAD's UMN, which Java doesn't enforce.
     */
    static byte[] serialized(Object document) {
        MVStore store = new MVStore.Builder().open();
        try {
            DocumentMap documents = new NodeStore(store, Schema.SERIALIZER, Schema.TYPES).getDocuments();
            UUID id = new UUID(0, 0);
            documents.create(document, id);
            return documents.findSerialized(id);
        } finally {
            store.close();
        }
    }
}
