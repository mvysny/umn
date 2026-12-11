[![build](https://github.com/mvysny/umn/actions/workflows/build.yml/badge.svg)](https://github.com/mvysny/umn/actions/workflows/build.yml)

# U.M.N.

The U.M.N. is a NoSQL data storage designed to have the following properties:

* The basic storage interface only offers a very simple key-value storage capabilities
* Designed to be enhanced easily with indices and synchronization capabilities
* Blazingly fast - [H2's MVStore](https://www.h2database.com/html/mvstore.html) storage is 10-100x faster than sqlite3 or any other SQL database.

> The U.M.N. is an acronym of Unus Mundus Network, a reference to a network in the Xenosaga game series.
Literally meaning "One Word", the database is designed to quickly propagate changes across all participants,
ensuring the "One" "truth" across all devices.

UMN currently does not have:

* Support for transactions
* Support for JSON out-of-the-box - it's way faster to store java objects into binary form
  than to JSON.

## Storing objects

UMN stores binary blobs rather than JSON. That's because UMN is required to run on Android phones
where performance is critical. You can use standard Java Serialization for experimenting, but it
breaks as soon as a class changes, so don't use it for real data.

**Recommended: kotlinx.serialization with the ProtoBuf format.**

A synced blob must stay readable both ways: a newer app reads what an older one wrote, and an
older app reads what a newer one wrote, since nodes of different versions sync with each other.
The recommended way to get that is
[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) with its
[ProtoBuf format](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/formats.md#protobuf-experimental):

* The serializers are generated at compile time by the Kotlin serialization plugin: no
  reflection, which suits Android.
* Protobuf's evolution rules are well documented, and an older reader skips fields it doesn't
  know.
* Give every property an explicit `@ProtoNumber`, never reuse or renumber one, and give every
  property added later a default value, so that blobs written before it existed still decode.
  Remove only a property that has a default value in every released version, or older apps
  can't decode the newer blobs.

UMN ships no kotlinx.serialization adapter. This `DocumentSerializer` is all it takes (it's
`umn-kotlinx-test`'s `KotlinxDocumentSerializerTest`, so it is known to work):

```kotlin
@OptIn(ExperimentalSerializationApi::class)
object ProtoBufDocumentSerializer : DocumentSerializer {
    override fun serialize(document: Any, dout: DataOutputStream) {
        dout.write(ProtoBuf.encodeToByteArray(serializer(document.javaClass), document))
    }

    override fun <T : Any> deserialize(clazz: KClass<T>, din: DataInputStream): T {
        // the document is the stream's last item, with no length in front: read it to the end
        val document = ProtoBuf.decodeFromByteArray(serializer(clazz.java), din.readBytes())
        return clazz.java.cast(document)
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Note(@ProtoNumber(1) val title: String, @ProtoNumber(2) val stars: Int = 0)
```

Read to the end of `din`: UMN writes no length in front of a document, and ProtoBuf doesn't mark
where it ends.

kotlinx.serialization is for documents, never for index keys. An index orders its keys, and
serialized bytes don't sort the way the values do. Key an index by a `String`, a boxed
primitive, a `UUID`, or a `CompositeKey` of them (see [Index](#index)).

The ProtoBuf format is still marked `@ExperimentalSerializationApi`. If you'd rather have blobs
that describe themselves without a schema, kotlinx.serialization's
[CBOR format](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/formats.md#cbor-experimental)
works too, with two differences: build it with `Cbor { ignoreUnknownKeys = true }`, since by
default an older reader rejects fields it doesn't know, and never rename a property, since CBOR
keys fields by name. [Google Protobuf](https://github.com/protocolbuffers/protobuf) itself
works too, at the cost of `.proto` files and generated Java classes.

[JPUtils Box](https://gitlab.com/mvysny/jputils/-/tree/master/box) needs no code generation
and no compiler plugin, and reads the same from Java as from Kotlin: a class writes its values
under keys by hand, so renaming a property never changes the data. An older reader skips keys
it doesn't know, but not a value type that a later Box release added, so store such a type only
once every node runs that release. Box is GPL 3.0, so an app that ships it must be GPL-licensed
as well.

Avoid [Kryo](https://github.com/EsotericSoftware/kryo) for stored or synced data: its default
`FieldSerializer` can't read data written before a class's fields changed. Only its
`TaggedFieldSerializer` and `CompatibleFieldSerializer` are safe there.

## Project Status

The database API is stable at this point and is being battle-tested in the
[Aedict Japanese Dictionary](http://www.aedict.eu/), so you are free to use that.

The syncing part is beta-quality and battle-tested in the Aedict Japanese Dictionary.

### Android Compatibility

UMN runs on Android 7.0 (API 24) or higher: set `minSdk = 24` or higher in your app.
UMN is compiled to Java 17 bytecode, which Android Gradle Plugin 8 or newer desugars for older Android APIs.

## Compared to other sync databases

UMN keeps your documents as binary blobs, syncs them through one small self-hosted server, and runs
on Android 7.0. Its sync protocol has stayed the same since 0.15, so every release syncs with every
other. It has no query language, no transactions and no full-text search: an index looks documents
up by key, key set, range or prefix. The off-the-shelf alternatives, as of November 2026:

| | On the device | Queries | Full-text search | Sync server | Licence | Android |
|---|---|---|---|---|---|---|
| **UMN** | H2 MVStore: a map of UUID → binary blob | index lookups | no | UMN Proxy Server: one container, the log in MVStore | Apache 2.0, self-hosted | 7.0 (API 24) |
| [PowerSync](https://www.powersync.com/) | SQLite; rows kept as JSON, binary values synced as hex or base64 text | SQL | SQLite FTS5 | PowerSync Service and its bucket storage, your Postgres (or MongoDB, MySQL, SQL Server), and an upload API you write | SDK Apache 2.0, service FSL; self-hosted or their cloud | 7.0 (API 24) |
| [Couchbase Lite](https://docs.couchbase.com/couchbase-lite/current/) | JSON documents | SQL++ | yes | Sync Gateway and Couchbase Server, or their Capella cloud | BSL 1.1; free Community Edition, self-hosted | 7.0 (API 24) |
| [ObjectBox](https://objectbox.io/) | objects of your entity classes | query builder | none documented | ObjectBox Sync Server | database free, Sync commercial | 5.0 (API 21) |
| [Firestore](https://firebase.google.com/docs/firestore) | an offline cache of the server's data | Firestore queries | no | Google Cloud only | proprietary, hosted | 6.0 (API 23) |
| [Ditto](https://docs.ditto.live/) | documents | DQL | not checked | Ditto's cloud, and peer to peer between devices | commercial | 7.0 (API 24) |

Not in the table: [Nitrite](https://github.com/nitrite/nitrite-java), an embedded document store
on MVStore with full-text search, whose sync server is no longer maintained; Realm, whose sync
MongoDB shut down on 2025-09-30; and Turso, whose Kotlin SDK is a technical preview. The sources
are in [design/research.md](design/research.md), and why Aedict stays on UMN is
`D_own_sync_engine` in [design/decisions.md](design/decisions.md).

## Adding it to your project

Make sure you have the following repository in your `build.gradle`:

```
repositories {
    mavenCentral()
}
```

Then you can add the following dependency:

```
dependencies {
    implementation("com.gitlab.mvysny.umn:umn-core:0.19")
}
```

To open/create a database, use the following code:

```kotlin
data class Person(val name: String, val surname: String) : Serializable

fun main(args: Array<String>) {
    val dbfile = File("/home/mavi/temp/testdb.db")
    // beware! Don't use JavaDocumentSerializer nor AutoTypeResolver for production!
    // see those classes's javadoc for more info.
    UMN.open(dbfile, JavaDocumentSerializer, AutoTypeResolver).use { umn ->
        // creates new person and auto-generates ID for it
        val id: UUID = umn.create(Person(name = "Martin", surname = "Vysny"))
        println(umn.get(id, Person::class))  // will print Person(name = "Martin", surname = "Vysny")
        // deletes the person
        umn.delete(id)
    }
}
```

`UMN.open()` first drops the pages H2 1.4.197 and 1.4.198 may
have leaked into a file UMN 0.18 or older wrote: they keep their chunks in the file and keep H2
1.4.200's background writer rewriting the store for as long as it is open. The first open rewrites
such a file; every later one checks it within milliseconds. On a desktop's cold start the first
open takes 0.1 s on a clean file and 0.3–1 s on a leaky one of up to 66 MB; a phone may take ten
times that ([Opening on Android's main thread](#opening-on-androids-main-thread)).

`open()` keeps H2's default `autoCommitBufferSize`, which H2 sizes from the heap: 16 MB on a phone's
256 MB heap. A small buffer costs you silently, in a store a test or a tool opens itself. While the store sits idle, H2's background writer moves
no chunk larger than the buffer, so a file an older H2 left at several times its live data stays
that size for good. Stores H2 1.4.197 wrote, around 4× their live data, shrank to a median 1.13×
within a few commits at the default buffer, but only to 2.4× at 256 KB. A first sync, which pulls
the user's whole log, also runs about 10× longer at 256 KB.

### Opening on Android's main thread

`UMN.open()` may run on Android's main thread, in `Application.onCreate()` for example: an open
with nothing to migrate takes a fraction of a second. Two opens do more, once each, and on a large
store either one blocks the main thread for seconds:

* the first open of a leaky file, which rewrites it (above);
* the first open given a new index, which walks every document to build it ([Index](#index)).

Android may report that freeze as an ANR (Application Not Responding): a user who taps during it
gets the "isn't responding" dialog, and its "Close app" kills the open. A killed index build
starts over at the next open, so on a store slow enough, every launch may end the same way. If
your users' stores may be that large, open the store off the main thread.

# Documentation

So you've been using SQL databases, you're accustomed to write SELECTs, creating indices and other
stuff common for SQL databases. Well, NoSQL is something completely different. If you check out
the database API (summed in the [UMN](umn-core/src/main/kotlin/com/gitlab/mvysny/umn/core/UMN.kt) class),
you'll basically see three methods:

* `create(obj: Any): UUID` which takes a Java Object and saves it into the database under a generated UUID;
* `update(id: UUID, obj: Any)` which takes the UUID and the Java Object and updates it in the database; and
* `delete(id: UUID)` which deletes the object stored under given UUID.

So it's basically a really dumbed-down map from UUID to a Java object. I'll first state why this simplicity
is important, then we'll learn how to create index to look up for stuff.

## Simplicity is key

Everything is a log. When you create new document, a log entry is added into MVStore. When you
update the document, a new log item is appended to the database with the new data, leaving the old
data intact (copy-on-write); the old data is eventually purged by MVStore. This allows for absurd
performance (since we're just adding items to the log) and reliability (in the event of crash,
simply the last non-corrupted log item is discovered in the database file).

However, log also allows easy syncing. If we have but three simple mutation operations (create/update/delete),
we only have three item types in the log. That makes it easy to broadcast the log to all other
UMNs through the [UMN Proxy Server](umn-proxy-server), which keeps the log in order without ever
reading a record. If we can replay the log in the same order on all other clients
(which is rather easy), we gain syncing capabilities which are reliable.

Simplicity is prerequisite to reliability.

Great. Now how do I search for my data in this 'log' you speak about?

## Index

In UMN, Index serves the following purposes (which may be used separately, or combined):

* A way to quickly find documents based on a key (say, a first name)
* A way to order documents based on a key (say, surname)
* A way to have an extract of a document that you can then show in an UI

### Quick Lookup

Say that we want to look up personnel by first name (doesn't really make sense but let's go with this :)
You need to register an index to the UMN to do that. An index is generally a function that takes
a document and returns a set of keys under which the document needs to be accessible quickly.
In this case, it's the first name:

```kotlin
val index = IndexDef.simple<String, Person>("person_firstname", 
    { doc -> setOf(doc.name) }, Person::class)
```

This is an index definition that says that we are going to have a String index (e.g. `"Martin"`)
generated for every document that's a `Person` (remember, the UMN is just a single map which is
a goulash of objects of various types; in UMN terms Java object is the same as document).

Now you need to tell UMN to use this index. That's easy:

```kotlin
val umn = UMN.open(dbfile, JavaDocumentSerializer, AutoTypeResolver) {
    indices(index)
}
```

However, keep in mind:

* Provide the same set of indices every time you open the UMN database.
  * A new index is built over the existing documents when `UMN.open()` is first given it: the
    open walks and deserializes every document once, so that one open takes as long as
    reading the whole database: seconds on a phone, for a large one
    ([Opening on Android's main thread](#opening-on-androids-main-thread)).
  * An index is built once and never rebuilt. To change its indexing function or key type, give it
    a new name; the old name, no longer passed, gets its entries cleared. Its key class may then
    be deleted: clearing reads no key. An open without `indices()` clears every index.
  * A document whose indexing function throws during the build is logged and left out of the index.
* The indexing function should work fast, without side effects and must be consistent in providing same results for particular document.
  
> Note: The index occupies space in the MVStore database, however it's a transient utility space which is not
synced over network to other clients. Every client maintains its own indices separately.

Anyway. Now we can simply look up all people named 'Martin':

```kotlin
umn.index(index).findAllDocs(For.Key("Martin"))
```

You can also search for multiple keys at once efficiently; you can even search for a range:

```kotlin
umn.index(index).findAllDocs(For.KeySet("Martin", "Matti", "Ben"))
umn.index(index).findAllDocs(For.KeyRange("A".."F"))
```

Beware: Java `Comparable` is used; the above range lookup will not find "Fredu" because the Java String
"F" is less than the String "Fredu" in Java `Comparable` comparison.

A key is a `String`, a boxed primitive, a `UUID`, a `Date`, a `BigInteger` or a `BigDecimal`, or
a `CompositeKey` of several of them (below). MVStore stores these natively. Any other `Comparable`
class works too, but goes through Java serialization, which writes the class's name and
`serialVersionUID` into the file. Rename or move that class, let R8 obfuscate it, or let its
`serialVersionUID` change, and the database no longer opens. Prefer `CompositeKey`.

### Ordering

The keys in the index are ordered. All lookup functions will preserve this ordering and return the
documents in this order. We can use this to our advantage: say that we want to look up people by
surname, and keep them sorted first by surname, then by first name.

A `CompositeKey` orders by its first part, then by its second, and so on:

```kotlin
val idxSurnameFirstname = IndexDef.simple<CompositeKey, Person>("person_surname_firstname",
    { doc -> setOf(CompositeKey.of(doc.surname, doc.name)) }, Person::class)
```

Keep one type per position: parts of different types sort by type, not by value, so an `Int` 5
sorts before a `Long` 3.

We need to pass both indices to `UMN.open()`:

```kotlin
val umn = UMN.open(dbfile, JavaDocumentSerializer, AutoTypeResolver) {
    indices(index, idxSurnameFirstname)
}
```

Now we can look up all "Vysny" guys, sorted by first name. `For.prefix` matches every key that
starts with the given parts:

```kotlin
val vysny = For.prefix(CompositeKey.of("Vysny"))
val personnel = umn.index(idxSurnameFirstname).findAllDocs(vysny)
```

However that would take up lots of memory if there were lots of matching persons. We can use an
iterator which will lazily fetch the guys for us from the database:

```kotlin
val personnel: Sequence<Pair<UUID, Person>> =
    umn.index(idxSurnameFirstname).getSequenceOfDocs(vysny)
personnel.forEach { (_, person) -> println(person) }
```

### Multiple types of objects

Note that the above indices only consider documents of type `Person` - they will ignore any other types
of documents. In the database there are typically lots of different document types - say
`Department`, `Ticket` etc. To look up instances of those documents, simply define separate indices
for them. This way, even though all documents will be stored in one map, you will be able to look
them up by using appropriate indices.

### Displaying Index In An UI

In your UI, you often you need to show a list of documents, such as articles. In the UI, only a few fields of a document will appear
(e.g. the Title of an Article). Loading all documents into memory, deserializing them and reading the title in order to populate the UI
would be quite an overkill. Instead, create an index whose key is what the UI shows, a `String` or a `CompositeKey`, and list
the index's keys: they're read straight from the index, without loading a single document.

For example, imagine that you have an index that extracts titles from your Articles, and you want to display that in Android's
`ListView`, newest first:

```kotlin
val articleTitleIdxDef: IndexDef<String, Article, Article> = IndexDef.simple("article_title",
        { doc -> setOf("${doc.created.isoFormat()}: ${doc.title}") }, Article::class)  // an ISO date sorts as text
val index = umn.index(articleTitleIdxDef)
val titles: List<String> = index.keyPagedList(30, descending = true, dataMissingMarker = "Please refresh")
listView.adapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, titles)
```

`keyPagedList()` loads 30 keys at a time as the user scrolls, and keeps only three pages, so this works for any number of
articles. Its size is fixed when it's created, so the `ListView` never sees it change unannounced: after the index
changes, create a new list and notify the adapter. Until then, a key deleted since reads as `"Please refresh"`.
To page by hand, `index.keyCount()` and `index.keyPage(0..29, descending = true)`.

## Syncing

UMN is able to synchronize the data to all nodes connected to a common _global log_, stored on
some server. UMN Sync converts
all database modifications into a stream of events (called *log records*), and transmits that log over a common server
to all other clients. Every client contains a queue of log records; the queue is emptied as the events
are confirmed to be received by the server.

To activate syncing, you first need to create a client which transmits the log to your server.
UMN syncs via the [UMN Proxy Server](umn-proxy-server), which stores the log in H2 MVStore.
You use the [UMN Proxy Client](umn-proxy-client) which works on any Java 17 including Android.

### Syncing Example

The easiest way to sync is to launch the UMN Proxy Server in Standalone mode. Please read the
[UMN Proxy Server Documentation](umn-proxy-server) for more info; for experimenting we'll simply launch the server in
docker:

```bash
$ docker run --rm -ti -p 127.0.0.1:10144:10144 -p 127.0.0.1:10145:10145 -v $HOME/db:/var/umn-proxy-server/db mvysny/umn-proxy-server:0.19-1
```

This will launch the proxy server which will listen on two ports: 10144 is a websocket endpoint for data syncing, 10145 is the admin interface.
Let's create a testing user first:

```bash
$ curl -i -X PUT "localhost:10145/admin/users?username=user&password=example"
```

We will now construct the Proxy Client in your Kotlin code:

```kotlin
val httpClient = OkHttpClient()

fun createProxyClient(): GlobalLogClient {
    val request = Request.Builder().url("ws://localhost:10144")
    return ProxyClient(httpClient, request, "user", "example")
}
```

Let's now open your UMN database with sync, and start it:

```kotlin
val umn = UMN.open(dbfile, JavaDocumentSerializer, AutoTypeResolver) {
    sync { createProxyClient() }
}
umn.syncer.start()
```

> *Note*: `JavaDocumentSerializer` is really only good for testing purposes, since it uses plain Java Serialization
which is not portable between different Java JDKs (or even different Java versions). You're urged to implement your own
document serializer, e.g. using [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization).

Done. Every change to `umn` is transmitted to the UMN Proxy Server, and the changes made by other
nodes are applied to it, its indices included.

Every change to a syncing `umn` is committed to the file before the call returns, so an app the
system kills right after keeps it, and later sends it. That costs ~1.4 ms a change on an API 22
emulator, on the calling thread. For many changes in a row, say tagging a hundred notes, wrap them in
`batch`, which commits once, as it returns:

```kotlin
umn.batch {
    notes.forEach { umn.update(it.id, it.copy(tags = it.tags + tag)) }
}
```

A batch isn't a transaction: if it throws halfway, the changes it made stay. Until it returns, a
kill may lose them.

When the connection drops, say the phone goes offline, the syncer reconnects by itself with a new
client from `createProxyClient()`, waiting from 1 second up to 1 minute between attempts. Changes
made meanwhile wait in the node's outgoing log. Only a wrong username or password stops the syncer;
`umn.syncer.stop()` and `start()` it again once the credentials are fixed.

To show the user what the syncer is doing, say "offline" or "wrong password", set a status listener.
It hears the current status first, then every change, on the syncer's own thread:

```kotlin
umn.syncer.setStatusListener { status ->
    when (status) {
        SyncerStatus.Stopped, SyncerStatus.Connecting, SyncerStatus.Connected -> {}
        is SyncerStatus.Offline -> when (status.cause) {
            is LogRecordNotAppliedException -> {}  // stuck: e.g. "update the app to keep syncing"
            else -> {}                             // reconnects in status.retryInMillis
        }
        is SyncerStatus.Failed -> {}   // wrong username or password
    }
}
```

`umn.syncer.status` is the current status, and `setStatusListener(null)` removes the listener.

How far the sync has got, readable from any thread:

* `syncer.pendingChanges`: the changes made here that the global log hasn't confirmed yet; 0 once
  every one of them is in it, say for an "all changes synced" mark.
* `syncer.pulledRecords`: the records of the global log applied here, this node's own included.
  The server never says how long its log is, so no number says "caught up": compare it with a
  count you know, or wait for it to stop moving.

A record from another node that this node can't apply stops syncing at that record, both ways,
until it applies. Typically an older app version has received a document class added by a newer
one. Show that `LogRecordNotAppliedException` cause to the user: an app update unblocks the sync.

### Testing Your App's Sync

`InMemoryGlobalLog` holds a global log in memory, as the proxy server holds one user's: the nodes
opened with its clients sync with each other, with no server, network or password. Open each node
of a test with a client of one log:

```kotlin
val log = InMemoryGlobalLog()
fun node() = UMN.inMemory(JavaDocumentSerializer, AutoTypeResolver) {
    indices(index)
    sync { log.newClient() }
}.apply { syncer.start() }

node().use { phone ->
    node().use { tablet ->
        val id = phone.create(Person("Martin", "Vysny"))
        log.awaitSettled(phone, tablet)
        tablet.index(index).findFirstID(For.Key("Martin"))  // id
    }
}
```

`awaitSettled` returns once each node has pushed every change made on it and pulled the whole log.

A log can start with records written elsewhere, say one user's log copied from a proxy server's
file, its `<username>__log` map. A node pulls them as a device's first sync does, through your
serializer, document classes and indices:

```kotlin
val log = InMemoryGlobalLog(records)  // each a LogRecord's bytes
UMN.inMemory(serializer, typeToClassResolver) { indices(index); sync { log.newClient() } }.use { umn ->
    umn.syncer.start()
    log.awaitSettled(umn)
}
```

A record that fails to apply stalls the pull there, as on a device, and `awaitSettled` throws the
`LogRecordNotAppliedException`, whose `logIndex` names the record.

### Syncing Limitations

Every node keeps its own outgoing log, and all sync logic runs on the nodes: the proxy server only
stores the log and relays it. This has a couple of disadvantages and
it is very important to remember those, otherwise you'll get very weird behavior.

It is possible to open an already existing UMN database with sync. When it is opened with sync for the first time,
it will fake the log by creating `CreateRecord` for every document present in the database, and it will transmit those records
to other nodes. However, this is done only once.

It's important to remember that:
- If you used UMN without syncing capabilities in your app, it is OK to add sync support: simply pass `sync` to
`UMN.open()` from then on.
- Once passed, pass it on every open: `UMN.open()` throws on a store that once opened with sync, as the changes made
without it would never be sent, even if you re-enabled sync later on. To pause syncing, keep passing `sync` and leave
`umn.syncer` stopped: the changes wait in the outgoing buffer until it starts. A read-only store opens without `sync`.

### Switching To Another Global Log

Every syncing node builds its own mutation log, which it then tries to send to
the global log. Once the log is transmitted to the server it is purged from the client,
to save disk space.
This optimization generally works fine, but it start to bit when you
decide to reconfigure syncing to some other server. Since there is only one
log pointer (there is no separate log pointer for different servers), the new
server will never be repopulated by data from
the clients (because the log pointer already points after the last log item,
and also because the log has been purged). There is however still a possibility to
switch server, but it's experimental and unsupported. Read on.

To switch to another sync server, make sure that the global log stored on that server is empty.
Then, open the node with `sync(forceRestartSync = true) { … }`. That will make
the node throw away the current mutation log, rebuild a new one and send it to the server.
It will also reset the polling pointer and will poll everything from the server - however
the server is empty so this is fine.

The switch is stored by the time `UMN.open()` returns. A node killed before that may forget it,
and its next start, without the flag, would pull the new server's log from the old server's
position, silently skipping records. So keep your own record of the pending switch, pass
`forceRestartSync` on every start while it's there, and clear it only once `UMN.open()` has
returned.

Make sure to do this with ONE NODE ONLY - completely destroy other node's database and make
them start from a clean state. That way, the state from one node will propagate to all
other nodes. If the database is not cleaned from other nodes, all nodes will push their
log into the server, resulting in mass log duplication and random data overwrite.

See [Issue #3](https://gitlab.com/mvysny/umn/issues/3) for more info on why it's
impossible to sync to multiple servers with the current UMN architecture.
