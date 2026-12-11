# Hide the wrapper stack behind one facade

The owner, 2026-12-11: only UMN will ever write a layer, no app will. So stacking wrappers stops
being the API: an app opens one `UMN` with options, and the stack becomes how `umn-core` builds it.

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
- The serializer goes in twice: to `MvstoreUMN` and to `syncing()`.

## Shape

```kotlin
val umn = UMN.open(file, BoxableSerializer, DocumentTypeEnum) {
    indices(umnIndices)
    sync { createUMNProxyClient(httpClient, remote()) }
}
umn.index(srsUMNIndex).findAllDocs(For.Key("foo"))   // Index<String, SrsDoc, SrsDoc>
umn.syncer.start()                                   // throws if opened without sync
umn.batch { … }
```

`UMN.open(file, …)` and `UMN.inMemory(…)` follow `MvstoreUMN.open()` and `inMemory()` (`c1f8509`):
the app no longer opens the `MVStore` itself.

Public:

- `UMN`, a final class taking the interface's name, so an app's `val umn: UMN` that only reads and
  writes documents keeps compiling: `create`, `find`, `get`, `exists`, `update`, `delete`,
  `getSequenceOfIDs`, `isEmpty`, `batch`, `close`; plus `index(def)` and `syncer`.
- `syncer` and `index(def)` throw `IllegalStateException` when `open` wasn't given that sync or
  that index, naming what to pass (the owner, 2026-12-11). An app configures them once, at `open`,
  and never changes its mind, so a call for one not configured is a programming error that shows
  on the first run. Why not `syncer: Syncer?`: the configuration happens at runtime, so the
  compiler can't know; the `?` only makes every call site choose how to fail, and `?.` chooses
  silence, where a misconfigured app never syncs and says nothing. Kotlin's own pairs read the
  same way: `getValue` and `first()` throw, `…OrNull` is the extra. Add a `syncerOrNull` once some
  code must branch on it, not before.
- `IndexDef` and the index handle move top-level. `IndexingUMN.IndexImpl` is an inner class, and
  can't stay public inside an internal `IndexingUMN`.
- Unchanged: `Syncer`, `SyncerStatus`, `GlobalLogClient`, `DocumentSerializer`,
  `TypeToClassResolver`, `For`, `CompositeKey`, `LogRecord` (its bytes are the frozen wire format;
  only `applyTo` goes internal).

Internal:

- Today's `UMN` interface, renamed, as the layer interface. Being internal, it may carry
  `create(document, id)` and whatever plumbing the layers need.
- `MvstoreUMN`, `IndexingUMN`, `AnnouncingUMN`, `MutationLog`, `AckFIFOBuffer`. `SyncingUMN` goes:
  it only carries `syncer` and the close order, which the facade now holds.
- The builder is the one place that knows the order. It hands each layer what it needs: the
  `MvstoreUMN` to `IndexingUMN` and the sync, for their utility maps, and to `commit`; the
  `MutationLog` to `batch`. The chain walks go, and `delegate` with them.

What becomes structural rather than a rule:

- "Mutate through the outermost wrapper only": the facade holds the top layer in a private field,
  and nothing else can reach a layer.
- The order: one function.
- "One `Syncer` per UMN storage": one per facade, yes; two facades over one file, see
  `Q_one_store_one_facade`.

## Open questions

- `Q_sync_once_on`: a store whose `OUTGOING_BUFFER-marker` says it once synced, opened without
  `sync`. Throw? Keep the announcing layer and log changes with no `Syncer`, so the README's
  "never remove `.syncing`" trap goes, but an app that dropped sync for good grows its buffer for
  good? Log an ERROR? Maybe an explicit "forget sync" for that last case.
- `Q_one_store_one_facade`: once the facade opens the file itself, does H2's file lock already fail
  a second `UMN.open` of the same file within one JVM, not only from another process? Check. If so,
  only a public constructor taking an `MVStore` (`MvstoreUMN`'s, "for tests and tools") still lets
  two syncers share a store; keep such an entry point for tools, or internal?
- `Q_autostart`: keep `autoStart`? Aedict passes `false`, the README `true`. Lean drop:
  `umn.syncer.start()` is one line.
- `Q_names`: the layer interface (`Layer`? `DocumentStore`?) and the index handle (`Index`?).
- `Q_break_or_deprecate`: one release with the old API deprecated beside the new one, or a clean
  break? The consumers are the two Aedict apps, and `D_frozen_0_15_formats` lets the API change
  freely. Lean clean break.

## Work

- `umn-core`: the above. A layer's own tests keep testing it alone; `internal` is visible to the
  module's tests.
- `umn-sync-tester`: the batteries open nodes through the facade; `facet` goes (`SyncTestBattery`).
- `umn-compat-0.15`: HEAD's node assembly.
- `umn-kotlinx-test`, `umn-proxy-server`'s `UMNProxyServerTest`: check what they assemble.
- README: the indexing and sync sections (wrapping, `facet`, "never call the `MvstoreUMN` once
  wrapped"); `umn-proxy-client/README.md`'s sync snippet.
- Aedict: `UMNUtils.kt`, `SrsUMN`, `RecentlyViewedUMN`, `Synchronizer.kt`, `aedict-web`'s
  `UserData`; Reader's `DB.kt` and `TextAnalysisWithMeta.kt`; their tests.

## On graduation

- A `D_` entry, say `D_one_facade`: why one facade over a public stack (the order trap, the closed
  set), and the roads not taken: the public stack as it was; a fat `UMN` carrying sync's and the
  indices' methods itself, one type mixing three concerns; a nullable `syncer`, its reasons
  above; and `open` returning a second type whose `syncer` is never null, a second public type
  bought for what a throwing getter gives on the first run.
- AGENTS.md: the "dumb core" promise's "every other capability is a wrapper around it" becomes a
  layer behind the facade; the invariants "Mutate through the outermost wrapper only" and "One
  `Syncer` per UMN storage" go wherever the facade made them structural; the `umn-core`
  module-map line.
- `D_store_owns_utility_maps`: its cost clause, a wrapper outside `umn-core` reporting its
  `delegate`, goes.
- `IndexingUMN`'s KDoc on its `delegate` chain goes.
- CHANGELOG: a `Breaking:` line with the migration.
