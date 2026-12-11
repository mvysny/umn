# Hide the wrapper stack behind one facade

The owner, 2026-12-11: only UMN will ever write a layer, no app will. So stacking wrappers stops
being the API: an app opens one `UMN` with options. Done in three small steps, each building green
on its own (the owner, 2026-12-11); the bigger reshaping inside is optional, after them.

## Why

The public stack lets an app build stacks that compile and fail silently:

- **Indices over sync**, `IndexingUMN(store.syncing(…))`: a local write updates the indices, but
  the puller applies a pulled record to `Syncer.underlyingUMN`, the store below them
  (`GlobalLogPuller(underlyingUMN, …)` in `SyncingUMN.kt`). Other nodes' changes never reach the
  indices, and a built index is never rebuilt (`D_build_index_on_open`). The order rule is written
  nowhere; `SyncTestBattery` and Aedict happen to stack it right. Read from the code, not
  reproduced.
- **Two `IndexingUMN`s over one store**: the outer one's `clearDroppedIndices()` drops the inner
  one's `INDEX2_` maps.
- **Two syncs**, and **a write to an inner layer**: two of AGENTS.md's five invariants, there only
  because the stack is public.

The order isn't free: derived state (indices; full-text search if it comes, `full-text-search.md`)
sits below sync, because sync applies pulled records below itself. Store → derived state →
announcing → sync: a pipeline, not a composition.

And the stack is closed already. `D_store_owns_utility_maps` made `mvstoreUMN` and `commit()` walk
the `delegate` chain down to the store; `batch` walks it for `AnnouncingUMN`'s `MutationLog`,
`facet()` for `IndexingUMN`. Public only to wire the layers together: `UMN.delegate`,
`create(document, id)` ("INTERNAL USE ONLY"), `facet`/`umnfacet`, `AnnouncingUMN` and its
`Listener`, `MutationLog`, `AckFIFOBuffer`, `LogRecord.applyTo`. They're public because Kotlin
allows no `internal` member in an interface.

## What the apps assemble today

- **Aedict** (`UserDataUMN` in `aedict-common/…/umn/UMNUtils.kt`): `MvstoreUMN` → `IndexingUMN` →
  `.syncing(…, autoStart = false)`. `Synchronizer.kt` starts and stops the syncer; `SrsUMN` and
  `RecentlyViewedUMN` reach their index through `facet<IndexingUMN>()`. `aedict-web`'s `UserData`
  uses the same class and starts the syncer only when given a sync URL.
- **Aedict Reader** (`db/DB.kt`): `MvstoreUMN` → `IndexingUMN`, never syncs. Holds the
  `IndexingUMN` type and calls `getIndex` on it; `TextAnalysisWithMeta.kt` names
  `IndexingUMN.IndexDef` and `IndexingUMN.IndexImpl`.
- Sync without indices: UMN's own tests only. `findSerialized`, `getSequenceOfSerializedDocs`,
  `AnnouncingUMN`: no app's main code. `LogRecord.fromByteArray`: Aedict's tests
  (`ProductionLogReplayTest`, `Step2BuildTimingTest`, `WebReplicaOpenTest`) replay a production
  log with it, and so do `umn-compat-0.15`'s.
- Tuned stores: Aedict's replay tests and `umn-compat-0.15`'s `Node` open their own `MVStore`
  (`Node`: `autoCommitBufferSize(256)`, and it reads `__OUTGOING_BUFFER` and `__CURRENT_LOG_PTR`
  raw, and writes maps of its own).
- The serializer goes in twice: to `MvstoreUMN` and to `syncing()`.

## The public API

```kotlin
val umn = UMN.open(file, BoxableSerializer, DocumentTypeEnum) {
    indices(umnIndices)
    sync { createUMNProxyClient(httpClient, remote()) }
}
umn.index(srsUMNIndex).findAllDocs(For.Key("foo"))   // IndexImpl<String, SrsDoc, SrsDoc>
umn.syncer.start()                                   // throws if opened without sync
umn.batch { … }
```

- `UMN`, a final class taking the interface's name, so an app's `val umn: UMN` that only reads and
  writes documents keeps compiling: `create`, `find`, `get`, `exists`, `update`, `delete`,
  `getSequenceOfIDs`, `isEmpty`, `batch`, `close`; plus `index(def)` and `syncer`.
- Opened by `UMN.open(file, …)` and `UMN.inMemory(…)`, which follow `MvstoreUMN.open()` and
  `inMemory()` (`c1f8509`), and by `UMN.open(store: MVStore, …)` for tests and tools that tune
  their store or read its maps raw, as `MvstoreUMN`'s constructor serves them today.
- `syncer` and `index(def)` throw `IllegalStateException` when `open` wasn't given that sync or
  that index, naming what to pass (the owner, 2026-12-11). An app configures them once, at `open`,
  and never changes its mind, so a call for one not configured is a programming error that shows
  on the first run. Why not `syncer: Syncer?`: the configuration happens at runtime, so the
  compiler can't know; the `?` only makes every call site choose how to fail, and `?.` chooses
  silence, where a misconfigured app never syncs and says nothing. Kotlin's own pairs read the
  same way: `getValue` and `first()` throw, `…OrNull` is the extra. Add a `syncerOrNull` once some
  code must branch on it, not before.
- `IndexDef` and `IndexImpl` move top-level: nested in an internal `IndexingUMN`, they'd be
  internal too. Apps write `IndexDef.simple(…)` for `IndexingUMN.IndexDef.simple(…)`.
- Unchanged: `Syncer`, `SyncerStatus`, `GlobalLogClient`, `DocumentSerializer`,
  `TypeToClassResolver`, `For`, `CompositeKey`, `LogRecord` (its bytes are the frozen wire format;
  only `applyTo` goes internal).

## Plan

### Step 1: `UMN` becomes a class

The whole API break; inside `umn-core` nothing changes behaviour.

- The interface is renamed to an internal `UMNLayer`; the name barely matters, as it's gone in
  step 2. The final class `UMN` wraps the existing stack, built by its `open`.
- Every public declaration naming the interface goes internal or changes, as Kotlin lets no public
  signature name an internal type: `MvstoreUMN`, `IndexingUMN`, `AnnouncingUMN`, `SyncingUMN`,
  `MutationLog` and `AckFIFOBuffer` go internal; `UMN.syncing()` becomes the builder's `sync`;
  `UMN.batch()` a method of the facade; `facet` and `umnfacet` go; `LogRecord.applyTo` goes
  internal. `IndexImpl`, an inner class, takes its `IndexingUMN` as an internal reference.
- `umn-core`'s tests keep testing each layer, through `UMNLayer`: `internal` is visible to the
  module's tests.
- `umn-sync-tester`, `umn-kotlinx-test`, `umn-proxy-server`'s tests: through the facade.
- `umn-compat-0.15`: `src/scenario/java` compiles against both 0.15 and HEAD, so what differs
  moves to one adapter class, one copy in `src/old/java` against 0.15 and one in the test source
  set against HEAD: opening the node, the index definitions (`Schema.java`), the index lookups,
  the syncer. `Node` keeps calling `create`, `find`, `update`, `delete` on a `UMN`, the same source
  against either. HEAD's copy opens through `UMN.open(store: MVStore, …)`, keeping the tuned store
  and the raw map reads.
- Docs: README's usage sections, `umn-proxy-client/README.md`'s snippet, the CHANGELOG `Breaking:`
  line with the migration, AGENTS.md's `umn-core` module-map line, and the `D_` entry (below, "On
  graduation").

As built, awaiting the owner's review (2026-12-11):

- `autoStart` is gone (`Q_autostart`'s lean): the app calls `umn.syncer.start()`.
- `umn-sync-tester`: `WriterReaderTestBattery` takes an `openNode(options)` for its `newStorage()`.
  `SyncTestBattery` opened a node without sync, wrapped it in sync, then dropped the wrapper, all on
  one open store; the facade can't unwrap, so it reopens each node on a file of its own, with sync
  and without, as an app does across restarts. Its in-memory variant goes, as an in-memory store
  doesn't survive its close.
- `umn-compat-0.15`'s `Golden.populated()` still calls `MvstoreUMN.create(document, id)` and
  `findSerialized()`, internal now: Java doesn't see Kotlin's `internal`. Kept, so the golden
  `DocumentCreated2` record comes from HEAD's own store.
- `UMNTest` covers the facade itself: a pulled record reaching the indices, reopening a file,
  `index()` and `syncer` throwing, and a second `UMN.open()` of an open file failing.

### Step 2: direct references

The internal classes stop implementing `UMNLayer` and keep their API; only the delegation changes,
to typed references. A reference needs a type both sides agree on, and with indices optional,
`AnnouncingUMN`'s delegate is either an `IndexingUMN` or the store. So the chain is always built
whole:

```
MvstoreUMN ← IndexingUMN (maybe no index) ← AnnouncingUMN (maybe no listener) ← UMN
```

Each constructor takes the class below it, so a wrong order no longer compiles. `Syncer` and the
puller take the `IndexingUMN`. The facade holds a typed `AnnouncingUMN` and never branches on its
configuration. The chain walks (`UMN.mvstoreUMN`, `commit()`, `batch`) become references, and
`delegate` goes.

- Opening without indices clears the store's `INDEX2_` maps, as `IndexingUMN(store, emptySet())`
  does today. A fix for an app that stopped using indices, whose maps stay for good today; a
  rebuild on the next open for an app whose tool opened its store without them.
- A write without indices takes the index lock and reads the old document; step 3 skips both.
- `GenericUmnTestBattery` and the per-layer batteries run against `UMNLayer`; once nothing
  implements it, they run against the facade's four configurations (the store alone, indexed,
  synced, both): system tests of what the apps open. The index build, `CompositeKey`,
  `MutationLog` and `AckFIFOBuffer` keep tests of their own.

As built, awaiting the owner's review (2026-12-11):

- The classes keep their API, the interface's defaults included: `get`, `isEmpty` and
  `getSequenceOfSerializedDocs` are methods of each now. `AnnouncingUMN.listener` is nullable.
- `SyncingUMN` and the `syncing()` and `batch()` extensions go: `Syncer` no longer builds the
  `AnnouncingUMN`, it hands `UMN.open()` its `MutationLog`, and the facade holds the `Syncer`, for
  `syncer`, `batch` and the close order. `SyncingUMN.kt` keeps its name until step 3.
- `KilledMidWalk`, the test store that dies mid-walk, implemented `UMNLayer` by delegation; it
  subclasses `MvstoreUMN` now, whose `getSequenceOfSerializedDocs()` is open for it.
- `UMN.Options.backoff`, internal, lets the sync tests shorten the reconnect back-off.
- Tests: `GenericUmnTestBattery` runs against the facade in `UMNTest`, six ways: the store alone,
  indexed, synced and both, in memory; the store alone and both, on file. Its utility-map tests became
  `UtilityMapTestBattery`, run against the store in `MvstoreUMNTest`, which also holds the
  `create(document, id)` test the facade can't reach.
- `getIndex()`'s message for an index not passed names `UMN.open()`'s `indices()`.

### Step 3: what nobody calls goes

Once the facade reads from the store: the reads each wrapper forwards, the `typeToClassResolver`
forwarding, the `close()` chain (the facade closes the syncer, then the store), `findSerialized`
from the public API. And the shortcut for an empty index set.

As built, awaiting the owner's review (2026-12-11):

- The facade holds the store too: it reads from it, commits a batch without sync on it, and closes
  it after the syncer. `AnnouncingUMN` keeps its three writes, `create(document, id)` gone with the
  rest, as pulled records apply below it; `IndexingUMN` keeps its four writes and `getIndex`.
  Neither is `Closeable`. The syncer, the puller and `DocumentUpdated.applyTo` reach the store as
  `IndexingUMN.store`.
- `findSerialized` stays on the store, for its `getSequenceOfSerializedDocs()` and
  `umn-compat-0.15`'s `Golden`.
- With no index, `IndexingUMN`'s writes go straight to the store, taking no lock and reading no
  old document, as 0.19 wrote without `IndexingUMN`: no CHANGELOG line, since no release ever read
  it. A document that no longer deserializes then still updates and deletes; `IndexingUMNTest`
  checks that.
- `SyncingUMN.kt` is `Syncer.kt`, and `SyncingUMNTest` `SyncerTest`, with `research.md`'s cite.
  `CompositeKeyTest`'s on-disk tests open through the facade, as `IndexingUMN` no longer closes.
- `getIndex(name)` stays: only tests call it, one over a star-projected `IndexDef`.

### Later, optional, each a small step of its own

- **The lock gap.** `IndexingUMN` releases its lock before the facade appends the record, so
  two threads writing one document may log in the other order than they stored it. A node
  replaying its own records heals that. The facade can run the write and the append under that
  lock, which is reentrant; with sync and no index too, where the write takes none now. Read from
  the code, not reproduced.
- **Naming the store for its job.** `MvstoreUMN` is no `UMN` after step 2. Its core is the node's
  one `MVStore`: the commit a document, its index entries and its outgoing record share
  (`R_mvstore_store_per_map`), and the disk format `D_frozen_0_15_formats` freezes (map names, the
  `__` prefix, the encodings, opening older files). The documents' map is one map in it, the one
  that syncs. So `NodeStore`, the docs' own word ("a node's store", `D_node_auto_compaction`), and
  a `DocumentMap` beside `UtilityMap` for `ROOT2`, the type-tagged serialization and the document
  operations. Why not `DocumentStore`: it names the smallest of its three jobs, and hides the one
  that matters; whoever needs node-local state might open a second `MVStore`, outside the commit.
- **The facade runs each write itself.** Half done (the owner, 2026-12-11): `AnnouncingUMN` is
  folded into the facade, which appends to the `MutationLog` itself; `LogRecordTest` and
  `UMNTest.RecordsEachChange` took over its tests. Not into `MvstoreUMN`: the puller's records,
  applied through the store's own `update` and `delete`, would be logged again, and the append's
  commit would land between the document and its index entries. What's left:

  ```kotlin
  public fun update(id: UUID, document: Any): Unit = writeLock.withLock {
      val old = store.get(id, Any::class)
      val entries = indices.prepare(id, document, old)  // key getters first: one that throws writes nothing
      store.update(id, document)
      entries.write()
      log?.onRecord(LogRecord.DocumentUpdated(…))       // commits unless in a batch
  }
  ```

  `IndexingUMN` becomes `Indices`, preparing a document's entry writes
  (`prepareIndexUpdates(newDoc, oldDoc)` is that hook already), with `create`'s subtleties moving
  to the facade: the value getters need the ID the write assigns, and one that throws takes the
  document back out. Worth it only if steps 1–3 leave the write path hard to follow.
- **When an internal interface earns its place:** full-text search. Then two kinds of derived
  state each need "prepare the entries for (id, new, old)" and "build on open": a narrow hook,
  not a document store's interface.

## Open questions

- `Q_sync_once_on`: a store whose `OUTGOING_BUFFER-marker` says it once synced, opened without
  `sync`. Throw? Keep the announcing layer and log changes with no `Syncer`, so the README's
  "never remove `.syncing`" trap goes, but an app that dropped sync for good grows its buffer for
  good? Log an ERROR? Maybe an explicit "forget sync" for that last case.
- `Q_one_store_one_facade`: `UMN.open(store: MVStore, …)` lets two facades share a store, and so
  two syncers. Guard it (an identity set of the stores open, the second open throwing), or only
  document it on that entry, as step 1 does? `UMN.open(file)` can't: H2's file lock fails a second
  open of one file within one JVM too (`UMNTest`).
- `Q_break_or_deprecate`: one release with the old API deprecated beside the new one, or a clean
  break? The consumers are the two Aedict apps, and `D_frozen_0_15_formats` lets the API change
  freely. Lean clean break.

## Aedict, once released

`UMNUtils.kt`, `SrsUMN`, `RecentlyViewedUMN`, `Synchronizer.kt`, `aedict-web`'s `UserData`;
Reader's `DB.kt` and `TextAnalysisWithMeta.kt`; their tests.

Tried against HEAD with `--include-build` (2026-12-11): Aedict's main code, the app's included,
compiles on the facade, and its tests pass. Three tools replaying a copy of production's log
applied each record with `LogRecord.applyTo()`, internal since step 1. Two pull it through
`InMemoryGlobalLog(records)` instead, as a device does, through the real sync; the third,
`StoreGrowthReplayTest`, measured UMN's store rather than Aedict, and goes (the owner, 2026-12-11).
`R_mvstore_store_growth` names it as its measurements' procedure.

## On graduation

Each step moves into the durable docs what it makes true; the file goes once step 3 lands, the
optional steps moving to an idea file of their own if still wanted.

- A `D_` entry with step 1, say `D_one_facade`: why one facade over a public stack (the order
  trap, the closed set), and the roads not taken: the public stack as it was; a fat `UMN`
  carrying sync's and the indices' methods itself, one type mixing three concerns; a nullable
  `syncer`, its reasons above; and `open` returning a second type whose `syncer` is never null, a
  second public type bought for what a throwing getter gives on the first run.
- AGENTS.md: the "dumb core" promise's "every other capability is a wrapper around it" becomes a
  layer behind the facade; the invariants "Mutate through the outermost wrapper only" and "One
  `Syncer` per UMN storage" go wherever the facade made them structural; the `umn-core`
  module-map line.
- `{IndexingUMN}` cites in `design/decisions.md` (`D_own_sync_engine`, `D_build_index_on_open`,
  `D_store_owns_utility_maps`) follow any rename. The tripwire checks no `{Symbol}`, so nothing
  catches a stale one.
