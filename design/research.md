# Research — H2 MVStore, and the off-the-shelf sync databases

What the things we don't own actually do. About *them*, never us: a sentence starting "we chose"
is a `D_`. `## R_<slug> — <title>`, one claim per bullet, one provenance marker per claim —
**[docs]**, **[src]**, **[verified <date>, <version>]**, **[unverified]** (a hypothesis; a design
built on it says so). A claim is earned by its provenance, or by having cost real work to find
out. Checked against h2-mvstore 1.4.200 unless a claim names another version; a sync database's
entry, against its docs on 2026-11-21, at the version it names. Cite by
slug, `R_<slug>`, never by position; `grep '^## R_' design/research.md` is the index. When you
have written an entry, re-read it against the one above for consistency; a marker already says
where a claim came from, so the prose doesn't repeat it.

---

## R_mvstore_idle_compaction — the background writer walks every chunk on its wake-ups

- The background writer wakes every `autoCommitDelay / 10` ms, 100 by default. A wake-up after
  file I/O calls `getProjectedFillRate()`, which walks every chunk, whatever `autoCompactFillRate`;
  one with none runs `doMaintenance()`, which walks them only with the file over
  `autoCompactFillRate` full. **[src]**
- `autoCompactFillRate` defaults to 90 (its javadoc says 40). Projected under it, the writer
  rewrites and moves chunks itself; at 0 it rewrites nothing, yet still moves chunks once the free
  space is fragmented (`isFragmented()`). A store committed in small writes grows a chunk a
  commit. **[src]**
- 100 000 chunks, `autoCompactFillRate(0)`: idle, 1.5 ms CPU a second, as an empty store; a commit
  every 200 ms, 6–10 ms a second, nearly all in `getProjectedFillRate()`, 1–2 ms a walk; once, at
  start, 1.2–1.7 s moving chunks. The default builder compacts that store itself within seconds.
  **[verified 2026-11-20, 1.4.200]**
- 1.4.198 walks every chunk on every wake-up, I/O or not (`compact()` → `getCurrentFillRate()`).
  **[src]** Idle, production's 129 299-chunk log took 5.5 % of a CPU, 7.6 % on the droplet's; with
  `autoCompactFillRate(0)`, 0.1 %. **[verified 2026-11-07, 1.4.198]**

## R_mvstore_store_growth — how far a node's store outgrows its live data

- Steady phone-paced edits: 1.4–2.4× the live data on 1.4.200, 3.0–4.9× on 1.4.198. Ten
  production users' logs, 20 000 edits each through Aedict's own stack and sync, MVStore's timers
  and the pauses scaled 100×. **[verified 2026-11-20, 1.4.198 and 1.4.200]**
- `autoCommitBufferSize` sets how often a burst stores a chunk; H2's default is
  `min(19, 64 × max heap / 1 GB)` MB, 16 MB on a 256 MB heap. **[src]** The same ten whole logs
  pulled as a first sync: 144–509 s at Aedict's 256 KB, peaking at 28–375× live; 17–42 s at
  16 MB, 8–39×. With MVStore's timers 10× faster, as on a slower phone: 8–85× and 9–152×, worst
  the stores under 1 MB live, at most 350 MB. **[verified 2026-11-20, 1.4.200]**
- A chunk emptied at a commit is freed only 45 s and `versionsToKeep` (5) commits later. Idle, the
  writer commits only to rewrite or move chunks, neither while the file is over 90 % full and
  `getProjectedFillRate()`, blind to dead chunks, sees no gain. **[src]** So a pull's last chunks
  stay: at a phone's pace, 20 idle minutes on, dead chunks filled 29–95 % of the files, at
  1.9–22× live; 6 commits later, 1.0–2.8× at 16 MB and 1.7–2.6× at 256 KB.
  **[verified 2026-11-20, 1.4.200]**
- The 45 s is `retentionTime`, which H2 assumes long enough for the disk to flush its write
  buffers: "Using a lower value might be dangerous, unless the file system and hard disk flush the
  buffers earlier." **[docs]**
- Production's web replicas, written by 1.4.197 over six years with no compaction call: 1 153 MB
  for 242 MB live, 4.8×; of the 69 over 1 MB, median 4.1×, p90 7.5×, max 13×.
  **[verified 2026-11-20, 1.4.200]**
- Idle, a store under 90 % full is never rewritten: the writer only moves chunks into free space,
  `autoCommitMemory × 90 / fillRate` bytes a wake-up, and never a chunk larger than that
  (`findChunksToMove()`). **[src]** Production's 67 web replicas over 1 MB, 1 018 MB for 192 MB
  live, two idle minutes and 6 commits on: 519 MB at 256 KB, median 2.40×, 24 of the 25 stores
  over 3× after the idle holding a chunk over the budget; 431 MB at 16 MB, median 1.13×, no chunk
  over it. 1 021 MB on 1.4.198. **[verified 2026-11-20, 1.4.198 and 1.4.200]**
- The same 67 opened as UMN 0.19 opens a store, leaked pages dropped (`R_mvstore_197_meta_leak`)
  and the log pointer's map open (`R_mvstore_unopened_map_pins`), at 16 MB, two idle minutes, 6
  commits and 30 s on: 246 MB for 194 MB live, median 1.04×, p90 2.0×, max 2.3×. The 7 still at
  2.0–2.3× held 0.4–16 MB of dead chunks inside the 45 s; in the 3 largest, 9–18 MB live and their
  chunks 81–87 % live, the commits had set the writer rewriting them. 6 more commits past the 45 s
  brought each to 1.00–1.11×: all 67 end within 1.13× of their live data.
  **[verified 2026-11-20, 1.4.200]**
- Aedict's `StoreGrowthReplayTest` took every measurement here: `replay` the steady edits,
  `firstSync` the pulls, `idle` the replicas. Aedict deleted it on 2026-12-11; its last version is
  in Aedict's history at `eb9e477^`.

## R_mvstore_removemap_leaks — 1.4.198's `removeMap()` left the map's pages counted live

- 1.4.198's `removeMap()` dropped the map's metadata and closed it, never marking its pages
  removed: their space was never reclaimed. **[src]**, **[verified 2026-11-07, 1.4.198]**
- 1.4.200's `removeMap(map)` clears the map first (`clearIt()`). Three interleaved maps, two
  removed: chunks 61 % full → 20 % at the next commit, the same as with `clear()` first; compaction
  then brings it to 98 %. **[src]**, **[verified 2026-11-20, 1.4.200]**
- `clear()` is cheap: it swaps in an empty root, then reads only the inner pages, freeing an
  unloaded leaf by its position alone. **[src]**
- Space 1.4.198 leaked comes back only offline, from `MVStoreTool.compact()`
  (`R_mvstoretool_compact`): on production's proxy log, 1.47 GB was counted live but 755 MB
  reachable, so ~0.7 GB was the deleted users' logs. **[verified 2026-11-07, 1.4.198]**

## R_mvstore_197_meta_leak — 1.4.197 left meta pages counted live, pinning their chunks for good

- After a commit replaced it, 1.4.197 sometimes left the old copy of the meta leaf that holds the
  maps' `map.`/`name.`/`root.` entries counted live in its chunk. 8 sessions of 20 commits on
  12 maps, each idle 1.5–3 s before its close or kill: 28 of 160 chunks. With 3 to 11 maps: none,
  so it turns on meta's layout. Without the idle: none. 1.4.198, 1.4.199, 1.4.200: none.
  **[verified 2026-11-20, 1.4.197–1.4.200]** A UMN 0.15 node given 12 maps, 8 such sessions of
  20 edits: 81 KB leaked, pinning 860 of its 1 164 KB. **[verified 2026-11-20, 1.4.197]**
- Production's web replicas, all written by 1.4.197: 20 of the 69 over 1 MB hold such chunks,
  written 2018–2026; in 14, nearly every chunk. **[verified 2026-11-20, 1.4.200]**
- Such a chunk is never dead, so never freed, and no rewrite moves a page no map reaches: it keeps
  its whole length in the file. **[src]** Those 14 at a 16 MB buffer: 1.4.200 emptied each but
  for that page, 3.1–5.6× live after 6 commits; the pinned chunks alone, 2.1–4.5×.
  **[verified 2026-11-20, 1.4.200]**
- `getProjectedFillRate()` counts them as space a rewrite would free, so the file never looks
  90 % full and the idle writer never rests. It rewrites and moves the live data, and writes the
  header and fsyncs 10 times a second. Over five idle minutes: 41 MB a minute for 0.9 MB live, 50
  for 1.3 MB, 700 for 18 MB; the clean stores write nothing. **[src]**,
  **[verified 2026-11-20, 1.4.200]**
- A walk of every map's tree and meta's finds them: chunks counting more live bytes than the pages
  reached in them, 13–30 ms on 2–66 MB files. `MVStoreTool.compact()` copies only reachable pages,
  so the copy drops them: 3.5 MB to 1.5 MB in 0.16 s, 66 MB to 18 MB in 0.8 s. Five replicas so
  copied, opened with every map open: idle, the writer wrote nothing, and after 6 commits they
  held 1.01–1.30× live, one 1.97× while its dead chunks awaited more. **[src]**,
  **[verified 2026-11-20, 1.4.200]**
- All 20 leaky replicas, opened as UMN 0.19 opens a store, which copies such a file first: median
  3.17× live on UMN 0.18, 1.05× on 0.19 (`R_mvstore_store_growth`).
  **[verified 2026-11-20, 1.4.200]**

## R_mvstore_unopened_map_pins — a map left closed pins the chunks holding its pages

- The writer's rewrite walks only the open maps and meta (`compactRewrite()`); `compact()`'s
  javadoc: "Only data of open maps can be moved." **[src]**, **[docs]**
- So once every other page has moved out of a chunk, the page of a map no one opened keeps it in
  the file, and the writer churns as around a leaked page (`R_mvstore_197_meta_leak`). A replica's
  copy, one 1 060 KB chunk, opened with its sync off: the log pointer's one leaf kept that chunk,
  and the idle writer wrote 15 MB a minute. `compact()` with the map open emptied the chunk; with
  it closed, rewrote nothing. **[verified 2026-11-20, 1.4.200]**
- 13 production replicas with no leaked page sat at 2.1–3.0× live after 6 commits with the log
  pointer's map closed, as UMN 0.18 leaves it until the sync starts; with it open, 11 ended at
  1.01–1.13× (`R_mvstore_store_growth`). **[verified 2026-11-20, 1.4.200]**

## R_mvstoretool_compact — `MVStoreTool.compact()`: a byte-exact offline copy

- `compact(source, target, compress)` opens the source read-only and writes a new target file,
  holding only the maps `getMapNames()` lists: a removed map's pages are left behind. **[src]**
- The copy is a passthrough: `MVMap.copyFrom()` copies the trees page by page, their shape kept,
  and `GenericDataType` reads a page's whole remaining buffer as one blob and writes it back
  verbatim. Nothing is decoded, so any key and value type survives. **[src]**
- Production's proxy log: 3 769 MB, 129 659 chunks, 42 % full → 753 MB, 593 chunks, in
  17–23 s; every key and value of the 715 maps, 2 265 385 entries and 1 381 MB of records,
  identical, read back as UMN opens them. **[verified 2026-11-20, 1.4.200]**
- The two-argument `compact(file, compress)` swaps the copy in with `File.renameTo()`, atomic on
  Linux; if that fails, it deletes the original before moving the copy in, a window that
  `compactCleanUp()` repairs on the next open. **[src]**
- `MVStore.close()` of a writable store `sync()`s the file (`closeStore()`); nothing syncs the
  directory, so after a power cut a rename may be lost. **[src]**
- H2 1.4.197 reads what 1.4.198 writes, compacted or not: the `umn-proxy-server:0.12` image
  (1.4.197) and `0.17` (1.4.198), each on production's log and on its compacted copy, report
  the same 710 users and log sizes, stream six users' whole logs (2 to 279 301 records) with
  the same bytes, take writes, and log no error. **[verified 2026-11-07, 1.4.197 and 1.4.198]**

## R_mvstore_compact_concurrency — `compact()` is safe beside concurrent writers

- With the defaults, the background writer itself rewrites chunks (`rewriteChunks()`) while other
  threads write; it is a supported, concurrent path, not a maintenance-only one. **[src]**
- The rewrite is ordinary map writes: `MVMap.rewritePage()` re-puts the key's current value
  through `operate()`, one compare-and-swap like `put`; a key removed meanwhile aborts it. **[src]**
- `compact()` takes `storeLock`, the lock every commit takes, only via `tryLock(10 ms)`, skipping a
  busy round, and releases it while it rewrites the maps: commits interleave. **[src]**
- A map removed mid-rewrite is skipped: `rewritePage()` checks `isClosed()`. **[src]**
- On a closed store that has stored a chunk, `compact()` throws `IllegalStateException`
  (`checkOpen()`). **[src]**
- A chunk the rewrite emptied is freed once `versionsToKeep` (5) later versions are stored, at
  least one; till then the fill rate counts it. So `compactFile()`, rewriting until the chunks are
  95 % full, never returns on a live store: after 30 s still rewriting, its file doubled.
  **[src]**, **[verified 2026-11-20, 1.4.200]**
- The file is `nio:` by default, a `RandomAccessFile`'s `FileChannel`: interrupting a thread inside
  its I/O closes the channel for every thread (`ClosedByInterruptException`), and the store is
  dead until reopened. **[src]**, **[docs]** (`InterruptibleChannel`)

## R_mvstore_object_array_keys — an `Object[]` key is native, ordered part by part

- `ObjectDataType` writes an `Object[]` as `TYPE_ARRAY`, its component class's index in
  `COMMON_CLASSES` (`Object` is 8), the length, then each element under its own type tag; only a
  component class outside `COMMON_CLASSES` is written by name. Read back, it is an `Object[]`.
  **[src]**, **[verified 2026-11-20, 1.4.200]**
- Two arrays compare element by element through `ObjectDataType`, then the shorter first.
  Elements of different types order by type id (`Integer` 4 before `Long` 5), not by value. **[src]**
- A map's metadata holds only `name`, `createVersion` and `type` (`MVMap.asString()`); its key and
  value `DataType`s live only in the code that opens it. A `DataType` that writes the same bytes
  reads the same file. **[src]**
- Within one open store, a map takes the `DataType` of whoever opens it first. A later `openMap()`
  with another `DataType` class gets that map, and trips an `assert` under `-ea`
  (`MVStore.openMap()`): a test reading a UMN map raw then breaks the UMN. **[src]**,
  **[verified 2026-11-20, 1.4.200]**
- `ObjectDataType`'s one field caches the last type seen; each type re-checks `instanceof` and
  falls back, so a race on it costs a lookup, never a wrong answer. **[src]**

## R_mvstore_clear_reads_no_key — `clear()` frees a map whose keys no longer deserialize

- An inner page holds its header, the child positions and counts, then the keys, last; values
  only on leaves (`Page.read()`, `Page.write()`). `clear()` needs only the positions, so a key
  type that swallows the rest of the page as one blob, `MVStoreTool.GenericDataType` say, frees
  the whole tree. **[src]**, **[verified 2026-11-20]** (`DroppedIndexTest`)
- `openMap()` reads the root page eagerly, keys and values, leaf or not: an unloadable class
  throws there, wrapped in `IllegalStateException`, before `clear()` runs. **[src]**,
  **[verified 2026-11-20]** (`DroppedIndexTest`)
- `clear()` swaps in an empty root, then `removeAllRecursive()`: no search, no `compare()`. **[src]**
- `removeMap(map)` clears and closes the map, keeping it registered until its version ages out or
  the store closes. `removeMap(name)` opens it with `ObjectDataType` unless open, then does the
  same: an unreadable map throws. A map's id is `meta["name.<name>"]`, hex; `getMap(id)` returns
  it if open. **[src]**

## R_mvstore_store_per_map — a stored version is consistent per map, not across maps

- `storeNow()` takes each open map's root in turn (`setWriteVersion()`) while other threads keep
  writing, so a stored chunk may hold a later write to one map without an earlier write to
  another. **[src]**
- A map's root is a copy-on-write snapshot: within one map, a stored write implies every earlier
  write to it. **[src]**
- The walk follows `maps.values()`, a `ConcurrentHashMap` keyed by map id, ids handed out in
  creation order: ascending while every id is below the table's size. A chunk holds the later of
  two writes to different maps without the earlier only if the walk takes the earlier-written
  map's root first, and both writes land before it takes the other's. **[src]**
- A node pulling records, 3 000 maps opened between `ROOT2` and its log pointer, a `commit()` from
  another thread, then `closeImmediately()`: the stored pointer stood 6 to 79 records past what
  `ROOT2` held, in 5 runs of 5. **[verified 2026-11-20, 1.4.200]** (`SyncerTest`)
- `Builder.autoCommitDisabled()` sets only `autoCommitDelay` to 0, stopping the background writer.
  `autoCommitMemory` is final, so a write past it still stores, from the writing thread
  (`beforeWrite()`). **[src]**
- `commit()` waits for `storeLock`, as `tryCommit()` doesn't, then stores every write made before
  the call; a later chunk holds them too, and a commit finding them stored does nothing. A no-op on
  an in-memory store; throws on a read-only one only with unsaved writes. **[src]**

## R_mvstore_commit_per_write — a commit after each small write costs a chunk, ~26 KB

- 10 000 appends of 500 random bytes to a 64 MB compressed log, `autoCompactFillRate(0)`, each
  followed by `commit()`: 280–400 µs each, 10 000 chunks, the file from 64 to 329 MB. Uncommitted,
  the same appends took 19 ms and one chunk. **[verified 2026-11-20, 1.4.200]**
- Four to seven `compact(40, autoCommitMemory)` calls took the 10 499 chunks down to 740–950.
  **[verified 2026-11-20, 1.4.200]**
- A node's store, `compress()`, H2's default buffer, 30 000 documents and two indices in 8.5 MB:
  1 000 local edits back to back grew it 6.9 KB an edit, 35 KB with a commit after each. The
  commit took 0.47 ms median on a desktop, 1.4 ms (p90 3.6 ms) on API 22's emulator, 4 x86_64
  cores, and the edits 2.2× as long. At `autoCommitBufferSize(256)`, 36 KB an edit without the
  commit: a chunk every few edits anyway. **[verified 2026-11-20, 1.4.200]** (`NodeCommitCost`)
- Edits 1.5 s apart: 24 KB an edit with or without the commit, the background writer storing each
  edit on its own. The commit, cold: 0.6 ms median on a desktop, 1.4–1.7 ms on API 22's emulator,
  p90 3–11 ms. **[verified 2026-11-20, 1.4.200]**
- A commit run on another thread after each edit, the edits made meanwhile sharing it: back to
  back, 15 commits and 8.4 KB an edit on a desktop, 322 and 19 KB on API 22's emulator, in about
  the time with no commit; one took 2.8 ms median there, 42 ms at most.
  **[verified 2026-11-20, 1.4.200]**

## R_kill_vs_crash — a killed JVM loses no write; a crashed host loses the unsynced ones

- `MVStore.Builder().readOnly()` opens the file in mode `"r"` under a shared lock
  (`FileStore.open()`): the OS refuses every write. **[src]**
- A reader killed anywhere leaves the file byte-identical: of 72 SIGKILLs spread over a
  `StartupCompaction` of a 30 MB log (`KillTest`), 46 landed before its rename. **[verified
  2026-11-20, 1.4.198]**
- A killed process, SIGKILL included (`docker kill`, the OOM killer, `docker stop` past its grace
  period), loses no `write()` that returned: the next process read every chunk H2 had written,
  none of them synced. Whether H2 then finds them is `R_mvstore_kill_opens_empty`. **[verified
  2026-11-20, 1.4.198]**
- The bytes sit in the kernel's page cache, which outlives the process; only a kernel crash or a
  power cut loses what no `fsync()` forced to disk. **[docs]**
- `rename()` over an existing file replaces it atomically: no process ever finds the target
  missing, so a kill can't leave the swap half-done. **[docs]**
- After a crash, a rename is on disk only if the directory was `fsync`ed after it. **[docs]**

## R_mvstore_kill_opens_empty — a kill mid-chunk opened 1.4.198's store empty, not 1.4.200's

- Up to 1.4.199, `readStoreHeader()` takes the newer of the header's chunk and the one whose
  footer ends the file, then follows `next`; with neither, the store opens empty at version 0.
  The header names a chunk only once one is stored short of the file's end: never in a new store
  or in `MVStoreTool.compact()`'s copy. **[src]**, **[verified 2026-11-20, 1.4.198]**
- So a SIGKILL cutting the last chunk short opened 1.4.198's store empty: 5 of ~30 kills of a JVM
  committing to a new store, 1 of 20 appending to a `StartupCompaction` copy. A read-write open
  and `close()` then truncated the file to its headers. **[verified 2026-11-20, 1.4.198]**
- 1.4.200 trusts the header only when it says `clean:1`, which `close()` writes with the last
  chunk, and the first store after an open drops. Otherwise it walks back from the file's end to
  the last chunk whose header and footer agree, follows `next`, and checks every chunk the meta
  map lists; failing that, it scans every block. **[src]**
- A file a real kill left, 20 KB into a 48 KB chunk: 1.4.197 to 1.4.199 open it empty, 1.4.200
  at version 364, all 3 640 entries. Production's log with its newest chunk cut, and stores on
  Android API 22 and 24, open at the last whole commit too. **[verified 2026-11-20, 1.4.200]**
- The walk costs what 1.4.198's open did, two small reads a chunk: on production's log after a
  kill, 275 000 reads for 130 000 chunks, 1.3–3.6 s with the page cache warm; compacted, 3 000
  reads, 70 ms; after a `close()`, 12 000 and 250. **[verified 2026-11-20, 1.4.198 and 1.4.200]**

## R_mvstore_clean_flag_handover — 1.4.200 trusts a `clean:1` that 1.4.198 left stale

- 1.4.197 and 1.4.198 copy every key of the header they read into each one they write, so a
  `clean:1` survives their writes; and they rewrite it only for a chunk stored short of the
  file's end. **[src]**
- Trusting `clean:1`, 1.4.200 skips the walk from the file's end and follows `next` from the
  header's chunk only (`R_mvstore_kill_opens_empty`). **[src]**
- 1.4.200 closes a store, 1.4.198 commits 200 times into it with space reuse and closes it,
  1.4.200 reopens: 5 of 14 runs ending in chunks no hole fits opened 2 to 8 versions short,
  silently, while 1.4.198 read them all. With 1.4.200 closing by `commit()`, `sync()` and
  `closeImmediately()`, never writing `clean:1`, 13 of 13 read everything.
  **[verified 2026-11-20, 1.4.198 and 1.4.200]**

## R_mvstore_panic_closes — a failed write closes the store until it is opened anew

- A write that fails while storing a chunk or the store header closes the store: `storeNow()`
  and `write()` pass the `IllegalStateException` to `panic()`, which calls `closeImmediately()`,
  closing every map and the file, then rethrows it. A failure while opening does the same. **[src]**
- From then on, a write to any of its maps throws `IllegalStateException` "Map … is closed",
  naming the panic's exception; a call that checks the store throws "This store is closed", that
  exception its cause. **[src]**
- `commit()` on the closed store returns without storing or throwing: `store()` skips a store
  that is not open. **[src]**
- Nothing reopens the instance: freeing disk space changes nothing until a new `MVStore` opens
  the file, in practice once the app restarts. **[src]**

## R_h2_1_4_200_drop_in — 1.4.200 writes 1.4.198's format and runs on Android API 22

- `FORMAT_WRITE` and `FORMAT_READ` stay 1, `ObjectDataType` differs by a license URL, and
  `Page.write()` lays a page out as before. Chunk metadata adds `unusedAtVersion` and `pinCount`,
  the header `clean`; 1.4.197 parses both as maps and skips keys it doesn't know. **[src]**
- Both jars are Java 7 bytecode. Of the Java APIs 1.4.200 calls and 1.4.198 didn't, API 22 has
  all but `GarbageCollectorMXBean.getMemoryPoolNames()`, which only `Utils.collectGarbage()`
  calls, and nothing in h2-mvstore calls that. **[src]**
- `MvstoreUMN` under `dalvikvm` on API 22 creates, commits, reopens and reads; Aedict on API 24,
  installed over its 1.4.198 build, opens the old store and writes to it; no `VerifyError`.
  **[verified 2026-11-20, 1.4.200]**
- 2.0.202's MVStore fixes miss a plain-map store: #3097 is in `rollbackTo()`; #2967 needs a
  Java-serialized object over ~72 MB; #3066 is the SQL layer's LOB map, absent from h2-mvstore;
  #2972, page memory drifting negative, needs Java-serialized values and costs cache, not data.
  **[src]** (the issues' fix diffs against 1.4.200)

## R_h2_reads_one_format — 1.4 and 2.x each open only their own file format

- 1.4.x reads and writes format 1 only (`MVStore`'s `FORMAT_READ`, `FORMAT_WRITE`); a new file's
  header says `format:1`. **[verified 2026-11-20, 1.4.200]**
- 2.4.240 reads and writes format 3 only (`FileStore`'s `FORMAT_READ_MIN`/`_MAX`,
  `FORMAT_WRITE_MIN`/`_MAX`). **[verified 2026-11-20, 2.4.240]**
- Neither opens the other's file, read-only included: 2.4.240 on a 1.4.200 file throws
  `MVStoreException: The read format 1 is smaller than the supported format 3`; 1.4.200 on a
  2.4.240 file, `IllegalStateException: The read format 3 is larger than the supported format 1`.
  **[verified 2026-11-20, 1.4.200 and 2.4.240]**
- Which format a file is, the first line of its header says in plain text (`…,format:1,…`):
  readable without H2. **[verified 2026-11-20, 1.4.200 and 2.4.240]**
- Both put MVStore in `org.h2.mvstore`, so one class loader holds one of them; a process reading
  1.4 and writing 2.x needs one copy relocated. **[verified 2026-11-20, 1.4.200 and 2.4.240]**
- H2's own way across, 2.x's `org.h2.tools.Upgrade`, is for SQL databases only: it downloads the
  old version's jar from Maven Central at runtime, dumps the database with `SCRIPT TO` and
  reloads it with `RUNSCRIPT FROM`. **[src]** (2.4.240's class constants)

## R_couchbase_lite — Couchbase Lite: 2.0 rewrote the replicator; Sync Gateway's free edition is cut down

- 1.x replicated with CouchDB's REST protocol, a series of HTTP calls over four or more
  connections, which Couchbase blames for socket-limit deadlocks and performance problems.
  **[docs]**
- 2.0, generally available on 2018-04-12, replicates over one WebSocket with a messaging
  protocol, BLIP, that neither CouchDB nor a 1.x client speaks. **[docs]**
- Couchbase put 2.0's developer preview at 6× 1.x's performance, without saying what it
  measured. **[docs]**
- A user's forum comparison on Android found 2.1.1 pulling the same data far faster than 1.4.1.
  **[unverified]**
- The device holds JSON documents, queried with SQL++; an index, full-text ones included, is an
  expression over their properties. **[docs]**
- 3.4 needs Android API 24; 3.3's pages say 22 in one place and 24 in another. **[docs]**
- The server is Sync Gateway in front of a Couchbase Server, or Couchbase's hosted Capella App
  Services. **[docs]**
- The Community Edition binaries are free under Couchbase's own licence, a Couchbase Server
  cluster at most five nodes; the source is BSL 1.1, each version turning Apache 2.0 four years
  on. **[docs]**
- Community Edition Sync Gateway ignores the revision-cache tuning; the 3.3 docs make delta sync
  Enterprise-only too, while the edition comparison page lists it for both. **[docs]**

## R_powersync — PowerSync: SQLite on the device, a sync service in front of Postgres

- The Kotlin Multiplatform SDK (`com.powersync:core`, Maven Central) targets Android and the JVM
  among others, under Apache 2.0. **[docs]**
- Its Android floor is API 24: `android-minSdk = "24"` in the repo's `gradle/libs.versions.toml`,
  on `main`. **[src]**
- A synced row sits as JSON in `ps_data__<table>`; the app's tables are views extracting typed
  columns from it. Raw tables, and managed tables (alpha), store real columns instead. **[docs]**
- A view's column is `text`, `integer` or `real`. A binary value doesn't sync: the source has to
  hex- or base64-encode it. **[docs]**
- A column local to the device needs a raw table; the default views can't hold one. **[docs]**
- Full-text search is SQLite's FTS5: tables the app creates, kept current by SQLite triggers;
  whether FTS5 is there depends on the SDK's SQLite build. **[docs]**
- A local write lands in the `ps_crud` upload queue in the same transaction. The SDK hands the
  queue to an `uploadData()` the app implements, which sends it to the app's own backend, which
  writes the source database. **[docs]**
- The server side is the source database (Postgres, MongoDB, MySQL or SQL Server), the PowerSync
  Service (`journeyapps/powersync-service`) and its bucket storage, a MongoDB replica set or a
  Postgres. **[docs]**
- The self-hosted Open Edition is under the Functional Source License: free except in a competing
  product, each version turning Apache 2.0 two years on. **[docs]**

## R_objectbox — ObjectBox: an object store on API 21; its sync is paid

- ObjectBox runs on Android 5.0, API 21, and later. **[docs]**
- It stores entity classes with indexes and relations, and from 4.0 searches vectors on the
  device. **[docs]**
- No full-text index turned up in its docs or release notes. **[unverified]**
- Its Java API is Apache 2.0, its native core closed-source binaries. **[unverified]**
- ObjectBox Sync is a separate commercial product, priced by quote. **[docs]**

## R_firestore_offline — Firestore: an offline cache of Google's servers

- Offline persistence is on by default on Android, and the cache survives restarts. **[docs]**
- Firebase's Android SDKs need API 23. **[docs]**
- Firestore runs on Google Cloud only; nothing self-hosts it. **[docs]**
- It indexes no text for search; its docs point to Algolia, Elastic or Typesense. **[docs]**

## R_ditto — Ditto: commercial, peer to peer as well as through its cloud

- The v5 Kotlin SDK needs API 24 and Kotlin 2.0; v4 needed API 23. **[docs]**
- Devices sync peer to peer, over Bluetooth, Wi-Fi and LAN, as well as through Ditto's cloud.
  **[docs]**
- It is sold commercially, priced through sales. **[unverified]**

## R_nitrite — Nitrite: a document store on MVStore, without its sync

- Nitrite 4.x stores documents in MVStore (`nitrite-mvstore-adapter`) or RocksDB, with indexes and
  full-text indexes. **[docs]**
- Its sync server, DataGate, is deprecated and unmaintained, by a fork's README; no official word
  turned up. **[unverified]**
- Listings put its Android floor at API 19 and at API 26. **[unverified]**

## R_sync_dead_ends — sync products that ended, or don't reach Android

- MongoDB ended Realm's Atlas Device Sync on 2025-09-30; Realm's local database lives on in a
  community branch without sync. **[docs]**
- Turso's Kotlin SDK is a technical preview (`tech.turso.libsql:libsql:0.1.0`, Android Gradle
  Plugin only): an embedded replica syncs when the app calls `db.sync()`, and offline writes are
  in beta. **[docs]**
- RxDB, Replicache and Zero, ElectricSQL, Triplit and InstantDB are JavaScript-first, with no
  Kotlin client. **[unverified]**
- CouchDB's replication protocol has no maintained native Android client since Couchbase Lite
  left it (`R_couchbase_lite`). **[unverified]**
