# Decisions

Why this project is the way it is and not otherwise — FAQ-shaped: each entry is a question and
its current answer. Rewrite the answer when it changes; delete the entry when nobody asks any
more. An entry is earned by what it would cost to reverse — half the code base — or by research
the next person would otherwise redo (cited as its `R_`). Not an entry: windows → panels
"because that's the trend", this red over that red, `get_foo` over `is_foo?`, the testing library,
the CI host, a version bump — a comment at the site of the choice, or nothing; nothing about
`design/` itself. Cite by slug, `D_<slug>`, never by position; `grep '^## D_' design/decisions.md`
is the index. An entry is as long as its question needs: every road not taken keeps all of its
losing reasons. When you have written an entry, re-read it against the one above for consistency,
and open the doc comments it touches and delete what they already say.

---

## D_three_op_log — Why a UUID → blob map with three mutations rather than a queryable store?

UMN was built for the Aedict dictionary on Android, where it must be fast and must sync across
a user's devices. {UMN} is a map from UUID to a serialized document, mutated only by `create`,
`update` and `delete`; MVStore appends each write to its copy-on-write log. Three mutations mean
three {LogRecord} types, so the change history is a log the proxy server stores without reading
it and any node can replay in global order — that is the whole sync design. Indices and sync are
layers over that map, each keeping its own state in node-local utility maps, which {UMN.open}
stacks behind the one facade (`D_one_facade`). Why not SQL or sqlite: 10-100× slower than MVStore, and a query
language has no replayable shape. Why not JSON documents: binary serialization is faster on a
phone, so the format is the caller's {DocumentSerializer}. The cost we carry: no transactions,
no query planner, and a changed index definition takes a new index name (`D_build_index_on_open`).

## D_frozen_0_15_formats — Why freeze the 0.15 wire format both ways but the disk format one way?

Installed Aedict apps never all update, and a proxy server upgrades on its own schedule, so any
release may sync with any other, 0.15 included; a wire migration never helps, the other side
can't run it. Frozen both ways: the {LogRecord} bytes, the proxy {AbstractMessage} bytes, headers
and close codes, and the admin REST paths and JSON. A new capability may add a node-local map,
never a record or message type: 0.15 throws on an unknown type byte, and its sync stops for good.
A file only moves forward: Aedict and Aedict-Reader each keep their own, a cloud restore or a
device transfer lands it under the latest app, and Android won't install an older app over a
newer one. So a release opens every file 0.9 or later wrote — the MVStore format, the map names
(`ROOT2`, `__OUTGOING_BUFFER`, `__CURRENT_LOG_PTR`, `__INDEX2_*`, `users`, `{user}__log`) and
their key/value encodings — migrating it in place if they changed, losing nothing (Reader syncs
nowhere, so its file is the only copy); older code never opens the result. Nor does an older proxy
server: its owner fixes a bad release forward, and H2 relies on that, as 1.4.200 trusts a
clean-shutdown flag that 1.4.198, writing in between, leaves stale
(`R_mvstore_clean_flag_handover`). Why not both ways on disk, as through 0.18: it pins H2 to 1.4.x
for good (`R_h2_reads_one_format`), to guard a hand-back that doesn't happen. The cost: H2 brings no migration, so leaving 1.4.x ships a
relocated 1.4 reader for as long as an install may jump from a 1.4-era release, and a proxy
server's only way back from a bad release is forward. The API may change freely: adapting the app
is easy, while a sync or storage mismatch shows up as silently diverging data.
`umn-compat-0.15`'s tests hold HEAD to it.

## D_own_sync_engine — Why our own store and sync rather than an off-the-shelf sync database?

Aedict synced through Couchbase Lite before UMN: buggy, and a sync sometimes took a couple of
hours. UMN began in June 2018, two months after Couchbase Lite 2.0 replaced the replicator Aedict
was most likely running (`R_couchbase_lite`). The products have moved on since, but the installed
base now keeps UMN (`D_frozen_0_15_formats`). Each product speaks its own protocol, so the proxy
server would run on for every install that never updates, and a user's old and new devices would
stop syncing with each other, unless a bridge copied between each user's `{user}__log` and the
new backend both ways, running the app's {DocumentSerializer} on a server to which a record is
opaque bytes. Nor does a vendor freeze its protocol for us: MongoDB ended Realm's sync
(`R_sync_dead_ends`), Nitrite dropped DataGate (`R_nitrite`), Couchbase Lite 2.0 left CouchDB's
protocol.

Why not PowerSync, the strongest of them (`R_powersync`): maintained, self-hostable, an Apache 2.0
Kotlin SDK on SQLite, and tables cost little, a document fitting one blob column. But the blob
travels as hex or base64 text and sits in a JSON row read through a view. A blob hides the
document from SQL, so every field an index needs becomes a column the server sends too, or a
table on the device the app keeps up itself, which is {Indices} again. The server grows from
one proxy-server container to Postgres, the PowerSync Service, its bucket storage and an upload
API we would write, which also decides conflicts.

Why not Couchbase Lite: the closest in features, documents with indexes and full-text search,
and 2.0 may well have fixed what Aedict hit, though nobody has measured it. But its indexes read
JSON properties, so a document becomes JSON or goes unindexed; the server is Sync Gateway plus a
Couchbase Server; the free edition lacks Sync Gateway's cache tuning and, by its 3.3 docs, delta
sync. Measuring it means a heavy user's log loaded as documents, and a fresh install's first pull
timed against UMN's.

Why not ObjectBox Sync (`R_objectbox`): the closest in spirit, a fast object store on API 21, but
its sync is closed source and priced by quote, and it has no full-text index. Why not Firestore
(`R_firestore_offline`): Google's servers only, a cache on the device rather than a database, no
full-text search. Why not Ditto (`R_ditto`): commercial, and its peer-to-peer mesh
solves a problem Aedict doesn't have. Why not Nitrite under our own sync (`R_nitrite`): it swaps
the store, which works, and leaves us the sync, the hard part. Why not a CRDT library such as
Automerge: it merges documents; the store, the indices and the server would still be ours.

The cost we carry: a store and a sync engine of our own, on H2 1.4.x for now. A new app with no
installed base would start from PowerSync, then Couchbase Lite once measured.

## D_index_key_codec — Why is a composite index key a `CompositeKey` rather than the app's own class or a codec?

An index map (`__INDEX2_*`) keeps MVStore's `ObjectDataType` keys: `String`, the boxed primitives
and `UUID` natively, any other class with Java serialization, whose bytes carry the class's full
name and `serialVersionUID`. Rename, move or obfuscate the class and the store fails to open:
Aedict hit it with `IdxCategoryOrdinal` and pinned the UID. `ObjectDataType` also stores an
`Object[]` of native parts natively, ordered part by part (`R_mvstore_object_array_keys`), so
{CompositeKey} is that array: no class name in the file, and bytes 0.15 reads. A key →
`ByteArray` codec must instead preserve order byte by byte (sign bits, `UUID`'s signed halves,
terminated strings); a naive one, protobuf say, returns wrong ranges silently. A `DataType` per
index would put H2 into `IndexDef`. Java-serialized keys stay allowed: files already hold them,
and moving an index to `CompositeKey` takes a new index name (`D_build_index_on_open`). `K` stays a bare
`Comparable`; a non-serializable key fails on its first write.

## D_reconnect_in_syncer — Why does the Syncer reconnect rather than the GlobalLogClient?

0.15's {GlobalLogClient} had to reconnect by itself; {ProxyClient} never did, and sync stalled
until the app restarted the {Syncer}. A client that reconnects must also resume pulling where the
node left off and re-send what was never acked, but its `rewind` is fixed at
`setReceiverCallback` and the outgoing buffer belongs to the syncer — the client would redo the
sync engine's bookkeeping. So one client is one connection,
dead for good once it fails, and the syncer replaces client, puller and pusher together: the
puller recomputes the rewind, the pusher re-sends every unacked record. Delivery is therefore
at-least-once: a duplicate is harmless, a {LogRecord} being idempotent, while a skipped record
is a lost change. The cost: acks and log pointers are positional, so a closed pusher or puller
must ignore its old client's late callbacks, or they move under the new one.

## D_stall_on_bad_record — Why does a node stall on a record it can't apply rather than skip or park it?

A record fails to apply for one of two reasons. Either the node's store failed, and every record
would: a failed MVStore write closes the store until the app restarts (`R_mvstore_panic_closes`).
Or the app's own code rejects this one record: decoding its document, a `keyGetter` or a
`valueIdGetter` throws, from a programming error or a document class only a newer app version
knows. The app owns that code, and the update fixing it applies the record; stalling until then
loses nothing, and the node never diverges. The cost: the node syncs neither way meanwhile, its
pusher stopping with the puller. In practice it doesn't happen: Aedict's replay of production's
710 logs, 2.26 M records, failed on none. Skipping the record, at once or after some attempts,
loses the change on that node for good (`D_reconnect_in_syncer`), and nothing tells the app.
Parking it, in a node-local map with every later record of its document queued behind it, retried
on every start while the sync carries on, loses nothing and keeps the sync going, but builds
machinery into the sync engine for a bug the app should fix (the owner, 2026-12-11). An `Error`
from that code, Kotlin's `TODO()` say, isn't even stalled on: it crashes an Android app, on every
start until the update. The app owns its programming errors, and a `VirtualMachineError` can't be
handled anyway (the owner, the same day). Aedict never had better: 0.15's {ProxyClient} died on
such a record until the app restarted, then died on it again.

## D_empty_javadoc_jars — Why publish near-empty javadoc jars rather than Dokka's KDoc?

Maven Central demands a `-javadoc.jar` beside every jar but not its content, so `publish()` keeps
`withJavadocJar()`: empty in a Kotlin module, in `umn-core` only the Java `PasswordHash`. IDEs
read KDoc from the `-sources.jar`, which is what matters. Dokka would fill the jar, and
javadoc.io would render it, but its HTML bundles fonts, megabytes per module, while Central caps
uploads at 80 MB a month, all releases together: three modules a release, and a 0.16, 0.16.1,
0.16.2 burst eats much of it; today a whole release is about 0.3 MB. Online KDoc, if ever
wanted: Dokka's HTML to GitHub Pages from CI, outside the quota. Watch the JDK too: javadoc
bundles web fonts from JDK 23 on, 4.3 MB in `umn-core`'s jar, so `publish()` passes
`--no-fonts` there.

## D_own_compaction_timer — Why does the proxy server compact its log on its own timer rather than MVStore's?

MVStore's auto-compaction rewrites and moves chunks in the background whenever it projects the
file under 90 % full, walking every chunk on its wake-ups to find out (`R_mvstore_idle_compaction`);
on 1.4.198 the walk alone took 7.6 % of production's one CPU, idle, on a 4 GB log. So
{MVStoreGlobalLogProvider} opens the store with `autoCompactFillRate(0)` and calls
`MVStore.compact()` once a minute instead, at a 40 % target and the store's write budget. The
writer still walks once after each write, 1–2 ms per 100 000 chunks, which {StartupCompaction}
keeps few. Why not compaction off for good: partly dead chunks would never be rewritten, and the
file, 3.4 GB of chunks for 1.47 GB live, would grow faster than the log. Why not a
read/write lock around the timer: `compact()` is a concurrent path H2 already runs beside writers
(`R_mvstore_compact_concurrency`), and H2's own commits would stay outside our lock anyway; it would
only let a compaction stall client pushes. The one hazard is shutdown: the timer stops, never
interrupted, before the store closes.

## D_commit_before_ack — Why does the proxy server commit each record before ACKing it rather than leave it to MVStore's auto-commit?

The ACK drops the record from the node's `__OUTGOING_BUFFER`, and the broadcast moves the user's
nodes' `__CURRENT_LOG_PTR` past it. Killed before the auto-commit, up to `autoCommitDelay` later,
the server lost the record for good and gave its key to the next one, which those nodes then
skipped; 1.4.200 recovers only up to the last commit (`R_mvstore_kill_opens_empty`). So
{MVStoreGlobalLogClient} commits after each append, and a broadcast stops at the user's committed
end, never carrying another client's record mid-commit. The cost is a chunk per record
(`R_mvstore_commit_per_write`): a node pushing a long offline queue takes ~0.3 ms and ~26 KB of
file a record, freed after the retention time; pushes from different connections share commits.
Why not group commit: ACKs and broadcasts would move to a shared committer thread, where one slow
client's blocking send stalls every user.

## D_commit_per_local_edit — Why does a node commit each local change before it returns rather than leave it to MVStore's auto-commit?

A kill, which Android sends to reclaim an app's memory, loses what no commit stored: up to
`autoCommitDelay`, 1 s, of the user's changes. Worse, a store landing between a change's document
and its outgoing record may keep the document alone, which the node then never pushes
(`R_mvstore_store_per_map`). So {MutationLog} commits after appending each record, storing both.
The cost (`R_mvstore_commit_per_write`): ~1.4 ms a change on API 22's emulator, on the calling
thread, often the UI's. Changes a second apart write no more bytes, as MVStore's own writer stores
each alone anyway; a burst grows the file 5× and takes 2.2× as long, hence {batch}, which commits
once as it returns. Why not commit on a background thread, which costs the change nothing and lets
a burst's changes share commits: a change that returned could still be lost, if only for
milliseconds, and one change's milliseconds are well accepted, a burst having {batch}. Why not
append the record before writing the document, so that a tear leaves only a record the node
applies again: a `keyGetter` that throws would leave pushed a record the node itself can't apply,
and the sync stalls on it; and `create(document)` takes its ID from the write. Why not let UMN
own every commit, auto-commit off and each change under a lock the committer waits on: exact,
and free per change, but `autoCommitDisabled()` leaves the full-buffer commit on
(`R_mvstore_store_per_map`), so the app's builder would also have to pass
`autoCommitBufferSize(0)`, silently wrong if forgotten, and every wrapper would take the lock.

## D_refill_rewinds — Why does every refill of a node's outgoing buffer rewind its log pointer rather than `forceRestartSync` rewinding it?

A refill is for a new server: `forceRestartSync` fills the buffer with every document for a server
that has none of them, and whose log the node must pull from 0. Stored without the rewind, the
refill makes the next start push to the new server but pull its log from the old one's position,
skipping every record below it for good. Refill and pointer live in two maps, which MVStore stores
map by map (`R_mvstore_store_per_map`), so no order of writes stores them together; one stored fact
has to imply the other. That fact is the buffer's marker: `forceRestartSync` only removes it and
commits, and whenever it is missing {MutationLog} refills and the {Syncer}'s `onPopulate` clears
the pointer, both before the commit that precedes the marker. A kill anywhere leaves the marker
missing, and the next start redoes both, or stored, both stored before it. A first sync rewinds a
pointer that isn't there: the puller writes one only after a commit, which stores the marker, and
0.9 already wrote the marker. Why not rewind where the pointer is read, as the first puller
connects: until the next store, a second later or whenever the app starts the syncer, a kill keeps
the refill and the old pointer. Why not rewind on the flag in the constructor, before the marker's
removal commits: a store between the two writes still keeps one without the other, and a pointer
cleared without the refill leaves the new server without this node's documents. What stays open is
the flag itself, in memory until that first commit, so the app passes it until `UMN.open()` returns.

## D_compact_on_startup — Why does the proxy server rewrite its log on every start?

Online compaction (`D_own_compaction_timer`) keeps the log only 40 % full, and can't reclaim the
logs `deleteUser()` leaked before 0.18 (`R_mvstore_removemap_leaks`): production's 3.8 GB held
755 MB of live data. So {StartupCompaction} copies the closed log with `MVStoreTool.compact()`, a
byte-exact passthrough, checks the entry counts, forces the copy to disk, renames it over the log
and syncs the directory (`R_mvstoretool_compact`). Any failure, or too little disk, starts on the
log as it was. The cost: a start as long as the copy, 20 s on production's log. Why not only when
it pays: the fill rate can't see leaked pages, and a heuristic is harder to reason about than a
constant cost on a rare deploy. Why not an operator command: nobody remembers it. Why not online:
the copy needs the file closed. `compactDatabaseOnStartup: false` turns it off.

## D_node_auto_compaction — Why does a node's store compact itself rather than through a UMN call?

A node opens its store with the default `autoCompactFillRate`, so MVStore's background writer
rewrites and moves chunks whenever it projects the file under 90 % full; it compacted a
100 000-chunk test store within seconds (`R_mvstore_idle_compaction`). It keeps H2's default
`autoCommitBufferSize` too, 16 MB on a phone: at 256 KB the idle writer can't move the chunks of a
store an older H2 bloated, and a first sync's pull runs about 10× longer
(`R_mvstore_store_growth`). So {NodeStore} offers no compaction. Why not one on the app's start:
a full rewrite blocks the start for as long as it runs, and a phone app can't wait. Why not on a timer beside the sync: the writer already does
that, and a call can't do better, since freeing the emptied chunks at once would pull them from
under readers on an older version (`R_mvstore_compact_concurrency`). The proxy server turns
auto-compaction off for its gigabyte log on one CPU (`D_own_compaction_timer`); a node's store is
megabytes, its walk cheap. Why not measure its battery cost on a phone: phones ran 1.4.198, whose
writer walked every chunk on every wake-up; 1.4.200 walks on a subset of them
(`R_mvstore_idle_compaction`). Why not a lower `retentionTime` while a first sync pulls the whole
log, to cut its transient peak, at most 350 MB at a guessed phone's pace
(`R_mvstore_store_growth`): Aedict's crash reports hold no full disk (2026-12-11), and the 45 s is
H2's margin for the disk to flush, so a lower one risks the store on a power cut, though not on a
kill (`R_kill_vs_crash`). The cost: nothing keeps checking that a real node's store stays small;
it was measured once, on production's data (`R_mvstore_store_growth`).

## D_drop_leaked_pages — Why does a node copy its file once, before opening, and only if H2 leaked pages?

1.4.197 and 1.4.198 left pages counted live that no map reaches. Each pins its chunk for good, and
1.4.200's writer then rewrites the store for as long as it is open (`R_mvstore_197_meta_leak`,
`R_mvstore_removemap_leaks`).
Only a copy drops them, and the copy needs the file closed, so {NodeStore.open} drops them before
it opens the store (`D_open_through_umn`). It walks every map's tree and copies only if a chunk
counts more live bytes than its maps reach; either way it marks the file checked in meta. Why not
copy on every start, as the proxy server does (`D_compact_on_startup`): a phone starts often, a
copy takes seconds there, and 1.4.200 leaks nothing, so once is enough. Why not judge by the fill
rates: they can't tell a leaked page from a live one. The cost: on the first start after the
upgrade a walk of the trees, 0.1 s on a desktop, or a copy, 0.3–1 s; every later start, a few ms.

## D_build_index_on_open — Why does UMN build a new index as it opens rather than in the background?

A new index starts empty, and `update()` of an unchanged document registers no key, so only a walk
over every document fills it. {Indices}' constructor walks once for every index not yet built:
no other thread holds the node yet, so no write races the walk and no query sees a half-built
index. The cost: the first open after adding an index blocks for the walk, paid once. The state lives in the node-local `INDEX_STATE`: `false` before the
walk, `true` after, each behind a commit (`R_mvstore_store_per_map`), so a crash redoes the walk.
An index with no state, as every index of a store 0.17 or older last opened, is built like a new
one. Why not adopt a non-empty one as built: its holes, stale keys and the documents a crash left
unindexed, would stay for good. A document whose keys
throw is logged and skipped: failing the open would lock the app out of its data. An index once
built is never rebuilt, so a changed `keyGetter` or key type takes a new name; a name no longer
passed is cleared, through `NodeStore.dropUtilityMap()`, which decodes no key, so the old key
class may then be deleted (`R_mvstore_clear_reads_no_key`). A clear that fails is logged and
retried on the next open, for the same reason. The names to clear come from listing the `INDEX2_`
maps (`NodeStore.utilityMapNames()`, `D_store_owns_utility_maps`), not from the state alone: a
store 0.17 or older last opened records no index, so an index renamed at its first open on 0.18 or later would
keep its old map for good. Why not have the app name the old indices to drop: it would list them
for as long as such a store may open, practically forever. Why list on every open, though only a first open on 0.18 or later
leaves such maps: a once-only sweep needs a marker kept somewhere, and the listing reads one meta
entry per map.

## D_store_owns_utility_maps — Why does the store own the utility maps rather than the UMN interface?

A utility map holds UMN's own state: index entries and their build state, the outgoing buffer, the
log pointer. On {UMN}, every wrapper forwarded three methods to its delegate, an app could open or
drop UMN's maps by name, and the interface carried H2's `DataType`. So {NodeStore} owns them,
through internal methods {Indices} and the sync call on the store they hold. UMN migrates its maps itself, as
{Indices} drops the map of an index no longer passed (`D_build_index_on_open`), so an app never
names one. Why not on the {UMN} facade: {Indices} and the sync never see it. Why not keep them public for an app's own node-local map: no app
keeps one, and one can keep it in a store of its own. The cost: {Indices} and the sync run
only over a {NodeStore}, which `UMN.open()` opens (`D_one_facade`).

## D_open_through_umn — Why does an app open its store through `UMN.open()` rather than build the `MVStore` itself?

What a node's store needs at its open is UMN's: dropping the pages old H2s leaked, before the
store opens (`D_drop_leaked_pages`), compression, and H2's defaults, which keep the file small
(`D_node_auto_compaction`). Once UMN moves to H2 2.x, which opens no 1.4 file
(`R_h2_reads_one_format`), a migration joins them, and an app that skipped it would fail at every
start. Built by each app, each step was one more an app must remember: Aedict Reader, on 0.18,
opens its store without dropping the leaked pages, and nothing would tell it to start. So
{UMN.open} takes the file and does them all. Why not make the `open()` taking an `MVStore` internal:
tests and tools open stores their own way, read-only, in memory or with tuned timers; its KDoc
says so. The cost: a store opened through it skips what the file-taking `open()` does, a 2.x
migration included.

## D_one_facade — Why does an app open one `UMN` rather than stack the wrappers itself?

An app opens one {UMN}, a class, with what it keeps beside the documents:
`UMN.open(file, …) { indices(…); sync { … } }`. {NodeStore}, {Indices} and the sync are internal,
and the facade runs every write itself, under one lock: the document, its index entries, then its
record, so threads changing one document record it in the order they store it. A record pulled
from the global log it applies unrecorded ({UMN.applyPulled}). Why not let the app stack wrappers,
as through 0.19: the order was a rule nothing checked. Indices over sync compiled, and
indexed the node's own changes but never the records it pulled, as those apply below them, and a
built index is never rebuilt (`D_build_index_on_open`). Two `IndexingUMN`s over one store dropped
each other's maps, and a write to an inner wrapper bypassed the outer ones. Nor could an app add a
wrapper of its own: the wrappers keep their state in the store's internal maps
(`D_store_owns_utility_maps`). Why not record each change in the store's own writes: the puller
applies its records through them too, which would go back to the global log, and the record's
commit would land between the document and its index entries. Why not a fat {UMN} carrying the indices' and the sync's methods
itself: one type mixing three concerns, where the facade hands out an index handle and the
{Syncer}. Why does {UMN.syncer} throw rather than return null for a node opened without sync: an
app configures it once, at its open; a `?` only makes each call site choose how to fail, and `?.`
chooses silence, a node that never syncs and says nothing, where the throw shows on the first run.
A `syncerOrNull` comes the day some code must branch on it. {UMN.index} throws for an index not
passed, alike. Why not have `open()` return a second type
whose `syncer` is never null: a second public type bought for what the throw gives on the first
run. The cost: the `open()` taking an `MVStore`, for tests and tools (`D_open_through_umn`), lets
two nodes share a store, and their syncers its outgoing buffer, which the file-taking `open()`
can't, as H2's lock fails a second open of one file even within one JVM (`UMNTest`).

## D_refuse_dropped_sync — Why does a store once opened with sync refuse an open without it rather than log it or keep recording?

Opened without sync, a node records nothing, and a later open with sync doesn't fill its outgoing
buffer from the documents again, as the first one did: the changes made in between never leave
the node. Another node gets an update only with the document's next change, as a record carries
the whole document; a create never, as it skips an update of an ID it lacks; a delete never. And
`forceRestartSync`, sending every document as created, repairs only the creates: another node
skips a create of an ID it holds. So {UMN.open} throws when the outgoing buffer is populated and
the open gives no sync, and pausing the sync means leaving {UMN.syncer} stopped, the changes
waiting in the buffer, as Aedict does. A read-only store opens, as it can't change. Why not log an
ERROR: on a phone nobody reads it, and the changes are lost all the same. Why not keep recording
with no syncer: whether a change is recorded would hang on the store's history rather than on what
`open()` was given, every write would commit (`D_commit_per_local_edit`), and an app that dropped
sync for good would grow its buffer for good, silently. Why not an option to forget the sync now:
no app drops it; it comes the day one does. The cost: a tool writing into an app's synced store
passes a `sync` it never starts, and its changes go out once the app syncs.
