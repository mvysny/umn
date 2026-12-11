# The facade runs each write itself

Left over from hiding the wrapper stack behind the `UMN` facade (`D_one_facade`). Each write of
`UMN` calls `IndexingUMN`, which writes the document and its index entries under its lock, and
then appends the record to the `MutationLog` itself. Two steps, each small and on its own.

## Close the lock gap

`IndexingUMN` releases its lock before the facade appends the record, so two threads writing one
document may log in the other order than they stored it. A node replaying its own records heals
that. The facade can run the write and the append under that lock, which is reentrant; with sync
and no index too, where the write takes none now. Read from the code, not reproduced.

## Fold `IndexingUMN` into the facade

Half done: `AnnouncingUMN` is folded into the facade (`a6c81d8`), which appends to the
`MutationLog` itself. Not into `MvstoreUMN`: the puller's records, applied through the store's own
`update` and `delete`, would be logged again, and the append's commit would land between the
document and its index entries. What's left:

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
(`prepareIndexUpdates(newDoc, oldDoc)` is that hook already), with `create`'s subtleties moving to
the facade: the value getters need the ID the write assigns, and one that throws takes the
document back out. `LogRecord.applyTo()`, which takes the `IndexingUMN` now, then needs a write of
the facade's that skips the append. Worth it only if the write path is hard to follow as it is.
