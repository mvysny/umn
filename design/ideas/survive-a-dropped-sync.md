# Survive a dropped sync

A store once opened with sync, then opened without it, never sends the changes made meanwhile:
the facade records nothing without a `MutationLog`, and a later open with sync finds the outgoing
buffer's `OUTGOING_BUFFER-marker` set, so it doesn't record the documents as created either. The
README's sync section warns ("Never do that"), and `UMN`'s KDoc says to open it the same way every
time; nothing checks it.

## Open questions

- `Q_sync_once_on`: a store whose `OUTGOING_BUFFER-marker` says it once synced, opened without
  `sync`. Throw? A throw also stops a tool that opens the store only to read it. Keep recording
  changes with no `Syncer`, the facade appending to a `MutationLog` of its own, so the README's
  trap goes, but an app that dropped sync for good grows its buffer for good? Log an ERROR? Maybe
  an explicit "forget sync" for that last case.
