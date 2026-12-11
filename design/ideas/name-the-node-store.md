# Name the node store for its job

`MvstoreUMN` is no `UMN` since the facade (`D_one_facade`): the layers hold it by its own type, and
no app sees it. Its core is the node's one `MVStore`: the commit a document, its index entries and
its outgoing record share (`R_mvstore_store_per_map`), and the disk format `D_frozen_0_15_formats`
freezes (map names, the `__` prefix, the encodings, opening older files). The documents' map is
one map in it, the one that syncs.

So `NodeStore`, the docs' own word ("a node's store", `D_node_auto_compaction`), and a
`DocumentMap` beside `UtilityMap` for `ROOT2`, the type-tagged serialization and the document
operations. Why not `DocumentStore`: it names the smallest of its three jobs, and hides the one
that matters; whoever needs node-local state might open a second `MVStore`, outside the commit.

A rename takes the `{MvstoreUMN}` cites in `design/decisions.md` along; the tripwire checks no
`{Symbol}`, so nothing catches a stale one.
