# Hide the wrapper stack behind one facade

The owner, 2026-12-11: only UMN will ever write a layer, no app will. So stacking wrappers stops
being the API: an app opens one `UMN` with options. Inside, the wrappers stop being wrappers too:
the facade runs each write itself, step by step, over parts that share no interface.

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

Internal: no layer interface (the owner, 2026-12-11). The facade holds the parts in private
fields and spells out each write's order itself:

```kotlin
public fun update(id: UUID, document: Any): Unit = writeLock.withLock {
    val old = store.get(id, Any::class)
    val entries = indices.prepare(id, document, old)  // key getters first: one that throws writes nothing
    store.update(id, document)
    entries.write()
    log?.onRecord(LogRecord.DocumentUpdated(…))       // commits unless in a batch
}

internal fun applyPulled(record: LogRecord): Unit = writeLock.withLock { /* the same, minus the log */ }
```

- `MvstoreUMN`: a final class, no interface: the documents' map, the serializer, the utility maps,
  `commit()`, opening and the leaked pages. `d0c07b2` folded `UtilityMaps` into it by the same
  rule: an interface with one implementation goes.
- `IndexingUMN` → `Indices`: builds on open, prepares a document's entry writes
  (`prepareIndexUpdates(newDoc, oldDoc)` is that hook already), hands out the index handles; never
  touches a document. `create`'s subtleties move to the facade with its write path: the value
  getters need the ID the write assigns, and one that throws takes the document back out.
- `AnnouncingUMN` goes: the facade calls `MutationLog.onRecord` itself. `SyncingUMN` goes: it only
  carries `syncer` and the close order, which the facade holds.
- `MutationLog` and `Syncer` take the `MvstoreUMN`, for their maps, `commit` and the initial fill,
  and the puller takes `applyPulled`. `LogRecord.applyTo(UMN)` goes with it.
- The chain walks (`UMN.mvstoreUMN`, `commit()`, `batch`, `facet`) go, and `delegate` with them. So does the reads'
  forwarding, some eight methods in each wrapper: a read goes to the store.
- `log?.` is right here: internal code branching on the configuration, the case `…OrNull` is for.

Why not keep the layers as decorators behind an internal interface, the smaller change: with the
order fixed, the interface's one job left would be encoding that order by nesting, implicitly, the
very thing that made indices-over-sync a silent bug. Applying a pulled record would stay "apply to
whatever sits below `AnnouncingUMN`" rather than a method of its own. And each layer takes its own
lock or none: today `IndexingUMN` releases its lock before `AnnouncingUMN` appends the record, so
two threads writing one document may log in the other order than they stored it. A node replaying
its own records heals that; one lock over the whole write never lets it happen. Read from the
code, not reproduced.

When an internal interface earns its place: full-text search (`full-text-search.md`). Then two
kinds of derived state each need "prepare the entries for (id, new, old)" and "build on open": a
narrow hook, not a document store's interface.

What becomes structural rather than a rule:

- "Mutate through the outermost wrapper only": there is no wrapper; a write goes through the
  facade's methods, and nothing else holds the store.
- The order: each write method spells it out, the pulled record's included.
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
- `Q_names`: `MvstoreUMN` once it's no `UMN` (`Store`? `DocumentStore`?), `Indices`, and the index
  handle (`Index`?).
- `Q_break_or_deprecate`: one release with the old API deprecated beside the new one, or a clean
  break? The consumers are the two Aedict apps, and `D_frozen_0_15_formats` lets the API change
  freely. Lean clean break.

## Work

- `umn-core`: the above. `GenericUmnTestBattery` runs against the facade's four configurations
  (the store alone, indexed, synced, both) rather than against each wrapper: system tests of what
  the apps open. The index build, `CompositeKey`, `MutationLog` and `AckFIFOBuffer` keep tests of
  their own; `internal` is visible to the module's tests.
- `umn-sync-tester`: the batteries open nodes through the facade; `facet` goes (`SyncTestBattery`).
- `umn-compat-0.15`: HEAD's node assembly.
- `umn-kotlinx-test`, `umn-proxy-server`'s `UMNProxyServerTest`: check what they assemble.
- README: the indexing and sync sections (wrapping, `facet`, "never call the `MvstoreUMN` once
  wrapped"); `umn-proxy-client/README.md`'s sync snippet.
- Aedict: `UMNUtils.kt`, `SrsUMN`, `RecentlyViewedUMN`, `Synchronizer.kt`, `aedict-web`'s
  `UserData`; Reader's `DB.kt` and `TextAnalysisWithMeta.kt`; their tests.

## On graduation

- A `D_` entry, say `D_one_facade`: why one facade over a public stack (the order trap, the closed
  set), and the roads not taken: the public stack as it was; the wrappers kept behind an internal
  interface, their order still implicit in the nesting; a fat `UMN` carrying sync's and the
  indices' methods itself, one type mixing three concerns; a nullable `syncer`, its reasons
  above; and `open` returning a second type whose `syncer` is never null, a second public type
  bought for what a throwing getter gives on the first run.
- AGENTS.md: the "dumb core" promise's "every other capability is a wrapper around it" becomes a
  layer behind the facade; the invariants "Mutate through the outermost wrapper only" and "One
  `Syncer` per UMN storage" go wherever the facade made them structural; the `umn-core`
  module-map line.
- `D_store_owns_utility_maps`: its cost clause, a wrapper outside `umn-core` reporting its
  `delegate`, goes.
- `IndexingUMN`'s KDoc: the paragraph on its `delegate` chain goes; what's about a write's order
  (not atomic across a kill, the lock held over the whole write) moves to the facade's write path.
- `{IndexingUMN}` cites in `design/decisions.md` (`D_own_sync_engine`, `D_build_index_on_open`,
  `D_store_owns_utility_maps`) follow its rename. The tripwire checks no `{Symbol}`, so nothing
  catches a stale one.
- CHANGELOG: a `Breaking:` line with the migration.
