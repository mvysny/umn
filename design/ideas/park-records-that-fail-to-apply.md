# Park a record that fails to apply, rather than stall the sync on it

The owner, 2026-11-09: 0.18's stall is too harsh. A record that fails to apply stops the whole sync
until it applies, outgoing changes included, and the user notices. A missed record is the lesser
penalty. This is for 0.19.

**On hold, the same day.** A storage failure recovers once the app restarts, and a deterministic one can be
fixed quickly with an app update. The app can make sure its `keyGetter`s never throw. Aedict's replay of
production's 710 logs (2.26 M records) under 0.18 failed on none. Revisit if a real stall shows up.

## What 0.18 does

`GlobalLogPuller` catches the failure and leaves the log pointer on the record. The `Syncer`
drops the connection, reports `Offline(LogRecordNotAppliedException)` and reconnects with
`Backoff`, which doubles from 1 s up to 60 s. Every reconnect pulls from the same pointer and fails
on the same record. `pusher.push { puller.failure == null }` stops pushing as soon as that happens,
so this node's own changes barely go out either (ce3ca63, `CHANGELOG.md` 0.18).

- **A storage failure recovers only once the app restarts.** A failed MVStore write, a full disk
  say, closes the store for good (`R_mvstore_panic_closes`): every reconnect, a minute apart, fails
  on it again until the process restarts and opens the file anew. By then every write in the app
  fails, not just the sync.
- **A failed commit blames a record that applied.** `saveIfDue()` commits inside the same `try`
  as the apply, so a commit that fails is reported as `LogRecordNotAppliedException` for the next
  record, which never ran. Harmless while 0.18 only stalls.
- **A deterministic failure stalls for good**, unless an app update makes the record apply: a
  `keyGetter` that throws on this one document, a document that doesn't deserialize, a document
  class this app version doesn't know. If no update ever fixes it, that user's device stops syncing
  in both directions, permanently, and reconnects to the server every minute as long as the app
  runs.

The case for stalling, from ce3ca63: a skipped record is a lost change on that node (`D_reconnect_in_syncer`:
"a skipped record is a lost change"), and a node never diverges if it waits. That's right for one
case, **a document type from a newer app version**: once this app updates, the record applies and
nothing was lost. Skipping it would have lost it for good. It is wrong for everything else.

**What clients did before 0.18:** the in-process clients skipped the record. `ProxyClient` didn't:
the exception escaped into okhttp's `onMessage`, which failed the websocket. 0.16/0.17's `Syncer`
then reconnected every second, from the same pointer, and failed again. That was a stall too, only
louder and with no cause. 0.15's `ProxyClient` never noticed the lost connection
(`D_reconnect_in_syncer`), so sync was dead until the app restarted, then died on the same record
again. So for Aedict, the only real user, a bad record has always stalled the sync. 0.18 made the
stall visible and slower, not stricter. Worth confirming against the 0.15 sources before relying on
it: `Q_015_stalled_too`.

## The proposal: park, keep going, retry the parked ones later

A record that its own document makes fail is **parked**. It goes into a node-local
utility map (`PARKED_RECORDS`: log index → the record's bytes, plus the error for diagnostics). The
pointer moves past it and the sync carries on in both directions.

- **Per-document order is kept.** Once a document ID has a parked record, every later record for
  that ID is parked behind it, even one that would apply. Otherwise a parked `DocumentCreated`
  retried later would resurrect a document a later `DocumentDeleted` removed, and a skipped
  `DocumentUpdated` (it applies only `if exists`) would be lost under it. Records only ever touch
  one whole document (`D_three_op_log`), so per-ID order is all the order there is. Indices span
  documents, but UMN enforces no cross-document invariant.
- **Retry the parked records** on every `Syncer.start()`, and so after every app update, which
  restarts the process. Retry them in log order, a whole ID's chain at a time. A chain that applies
  is removed. A chain that fails stays parked, cheaply, until the next start.
- **Park a record-scoped failure only; stall on a node-scoped one.** A failure belongs either to
  one record, the next document's record applying fine, or to the node, every record failing: a
  closed store (`R_mvstore_panic_closes`). A node failure stays on 0.18's path, the stall and the
  `Syncer`'s backoff. Parking it would be wrong, and impossible besides: `PARKED_RECORDS` lives in
  the same store.
- **Classify by where it's thrown, not by type.** Two calls on the apply path depend on the
  record's document rather than the node: decoding it (`LogRecord.fromByteArray`, through the
  `DocumentSerializer` and `TypeToClassResolver`) and indexing it (`IndexingUMN`'s `keyGetter` and
  `valueIdGetter`). Wrap those two, rethrow what they throw as, say, `RecordRejectedException`,
  and park on that alone. An exception's type can't tell: MVStore reports an I/O failure as an
  `IllegalStateException`, and app code throws anything. This also ends the commit's misplaced
  blame above.
- **No quick retries.** A rejected record fails the same way every time under this app version,
  and a node failure outlasts any quick retry. The retry that can work is the next start's, after
  an app update: a newer app's document type applies then, and a deterministic bug stays parked,
  costing the user that one document, not their sync.
- **What falls on the wrong side, acceptably:** a `keyGetter` doing I/O of its own parks, costing
  one document until the next start; a bug in UMN's own code on one record stalls, loudly.
- **The app sees it**: say `Syncer.parkedCount`, and a `SyncerStatus.Connected(parked = n)` or a
  separate listener. Aedict could show "N changes from your other devices need a newer Aedict" in
  the sync settings, not as an error.
- **Frozen formats hold** (`D_frozen_0_15_formats`): a node-local map, nothing new on the wire or
  in the server's log. An old node never sees any of it.

What it costs over 0.18: the node shows that one document stale, or missing, until its chain
applies. That's the "missed record" the owner prefers, and it's no longer silent or permanent.

## Alternatives

- **Back to skipping** (pre-0.18 in-process behaviour). Simplest, but a newer app's document type is
  lost on that node for good, and nothing tells the app.
- **Stall, but keep pushing.** Decouple the pusher from the puller's failure, so the node's own
  changes still go out. Better than 0.18, but incoming stays stuck for good on a deterministic bug,
  and the server still gets a reconnect a minute.
- **Stall for N attempts or T hours, then skip.** It recovers a transient failure and loses the
  rest, and still stalls for hours. Parking dominates it.

## Open questions

- `Q_015_stalled_too`: did 0.15's `ProxyClient` really die on an apply failure? Read its
  `onMessage` in the 0.15 sources (`umn-compat-0.15` pulls them). If so, the history above holds,
  and with it the argument that parking is only ever gentler than what Aedict users ever had.
- `Q_errors_from_app_code`: the puller catches `Exception`, so a `keyGetter` recursing forever
  throws a `StackOverflowError` past it, into whatever thread the `GlobalLogClient` called it on. That one is
  record-scoped too, an `OutOfMemoryError` isn't: should the wrapper catch `StackOverflowError`?
- `Q_parked_index_state`: a parked `DocumentCreated` whose `keyGetter` throws leaves nothing
  written (0.18 runs the `keyGetter` first), so the indices stay consistent. Check that a parked
  `DocumentUpdated` leaves the old version indexed as it was.
- `Q_parked_forever`: does a chain that never applies get dropped after a while, or does it stay
  parked for good? It's bytes in a node-local map, so keeping it costs little and leaves a
  diagnosis possible. Lean: keep it.
- `Q_parked_and_forceRestartSync`: every refill of the outgoing buffer, `forceRestartSync`'s
  included, rewinds the pointer to 0, in the `Syncer`'s `onPopulate` (`D_refill_rewinds`). Clear
  `PARKED_RECORDS` there too, since every record comes again.
- Aedict's data: `../aedict/aedict-common`'s `ProductionLogReplayTest` replays production's logs
  under 0.18 and counts the failures. How many users that is decides how urgent 0.19 is.
