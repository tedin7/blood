# mongo

A MongoDB client in pure Blood: `OP_MSG`, SCRAM-SHA-256 and SCRAM-SHA-1, snappy and zstd wire
compression, a bounded connection pool, cursors, and bulk writes. It talks to one standalone server,
and is tested with MongoDB 7.0.

> Blood's cryptography is early pre-alpha and unaudited. SCRAM uses `std.crypto`.

```blood
let config = mongo.Config.from_uri("mongodb://app:secret@127.0.0.1:27017/shop?authSource=admin&maxPoolSize=50")?
provide { mongo.Db.Live(config) } {
    let books = mongo.collection("books")
    books.insert_one(bson.Doc.new().with_field("title", .String("Dune")).with_field("pages", .Int32(412)))?
    let short = bson.Doc.new().with_field("pages", .Document(bson.Doc.new().with_field("$lte", .Int32(500))))
    for book in books.find(short, mongo.FindOptions { limit: 20 })? { std.sys.Stdio.eprintln(book.to_json(.Simple)) }
}
```

Every operation needs only the `mongo.Db` service, so code that uses it is tested without a server.

## Signatures

All operations below are `needs { Db } fails { Error }` unless noted. An empty `database` means the
one in the `Config`.

```blood
// Settings. std.Show hides the password.
Config.from_uri(uri: str) -> Config fails { Error }
Config.validate(config: Config) fails { Error }

// The service and its layers.
service Db { run(command: Command) -> Reply; limits() -> Limits; object_ids(count: u64) -> Vec<bson.ObjectId> }
layer Db.Live(config: Config): Db        // opens a pool, closes it when `provide` ends
layer Db.Pooled(pool: Pool): Db          // borrows a pool
layer Db.Scripted: Db, Script            // for tests: prepared replies, recorded commands
service Script { reply(body: bson.Doc); reply_docs(docs: [bson.Doc]); fail_with(error: Error); sent() -> Vec<bson.Doc> }

// The pool, shared by any number of tasks. These need the std.sys services, not Db.
Pool.open(config: Config) -> Pool        // dials nothing yet
Pool.warm(p: Pool) -> u64                // opens min_pool_size connections; checks server and login
Pool.stats(p: Pool) -> Pool.Stats
Pool.close(move p: Pool)

// Collections
collection(name: str) -> Collection
Collection.with_database(c, database: str) -> Collection
Collection.with_write_concern(c, concern: WriteConcern) -> Collection

// Reading
Collection.find(c, filter: bson.Doc, options: FindOptions = {}) -> Vec<bson.Doc>
Collection.find_one(c, filter: bson.Doc, options: FindOptions = {}) -> Option<bson.Doc>
Collection.find_cursor(c, filter: bson.Doc, options: FindOptions = {}) -> Cursor
Collection.aggregate(c, pipeline: [bson.Doc], options: AggregateOptions = {}) -> Vec<bson.Doc>
Collection.aggregate_cursor(c, pipeline: [bson.Doc], options: AggregateOptions = {}) -> Cursor
Collection.count_documents(c, filter: bson.Doc, options: CountOptions = {}) -> u64
Collection.estimated_document_count(c, max_time_ms: u64 = 0) -> u64
Collection.distinct(c, key: str, filter: bson.Doc, max_time_ms: u64 = 0) -> Vec<bson.Value>

// Cursors are linear: end them with close or collect.
Cursor.advance(mut c) -> bool            // moves to the next document
Cursor.current(c) -> bson.RawDoc         // that document, not copied
Cursor.next(mut c) -> Option<bson.Doc>   // both, copied
Cursor.collect(move c) -> Vec<bson.Doc>
Cursor.close(move c)                     // never fails

// Writing
Collection.insert_one(c, doc: bson.Doc) -> bson.Value                    // the _id
Collection.insert_many(c, docs: [bson.Doc], options: BulkOptions = {}) -> Vec<bson.Value>
Collection.update_one(c, filter: bson.Doc, update: bson.Doc, options: UpdateOptions = {}) -> UpdateResult
Collection.update_many(c, filter: bson.Doc, update: bson.Doc, options: UpdateOptions = {}) -> UpdateResult
Collection.replace_one(c, filter: bson.Doc, replacement: bson.Doc, options: UpdateOptions = {}) -> UpdateResult
Collection.delete_one(c, filter: bson.Doc) -> u64
Collection.delete_many(c, filter: bson.Doc) -> u64
Collection.find_one_and_update(c, filter, update, options: FindOneAndUpdateOptions = {}) -> Option<bson.Doc>
Collection.bulk_write(c, writes: [WriteModel], options: BulkOptions = {}) -> BulkResult

// Administration
ping()
run_command(body: bson.Doc, database: str = "", max_time_ms: u64 = 0) -> bson.Doc
list_collections(database: str = "") -> Vec<bson.Doc>
Collection.create_indexes(c, indexes: [Index]) -> Vec<str>
Collection.list_indexes(c) -> Vec<bson.Doc>
Collection.drop(c)

// Errors
enum Error { Config, Usage, Unsupported, Network { stage, detail }, Timeout { stage }, PoolTimeout,
             Cancelled { stage }, Closed, Auth, Protocol, Bson, Server(ServerError), Write(WriteFailure) }
Error.is_retryable(e) -> bool            // the same call may succeed if made again
Error.is_outcome_unknown(e) -> bool      // the server may have done it, or part of it, without saying so
Error.is_duplicate_key(e) -> bool
Error.is_timeout(e) -> bool
Error.code(e) -> Option<i32>
WriteFailure.is_only_duplicates(w) -> bool
struct WriteFailure { done: BulkResult, errors: Vec<WriteError>, concern: Option<WriteConcernError>, cut_short: Option<CutShort> }
struct CutShort { outcome_unknown: bool, timed_out: bool, code: Option<i32>, reason: str }
```

`= {}` stands for the options struct with every field at its default. An empty document or `0` in an
options struct means "not set".

## Connection string

`mongodb://[user:password@]host[:port][/database][?options]`, with one host. Percent-encode special
characters in the user name and password.

| Option | Meaning | Default |
|---|---|---|
| `authSource` | database the user logs in to | database in the path, then `admin` |
| `authMechanism` | `SCRAM-SHA-256` or `SCRAM-SHA-1` | the best the user has |
| `maxPoolSize`, `minPoolSize` | connections open at most, and kept when idle | 100, 0 |
| `maxIdleTimeMS` | close a connection idle for this long | never |
| `waitQueueTimeoutMS` | longest wait for a free connection | 10000 |
| `connectTimeoutMS` | dialing and login together | 10000 |
| `serverSelectionTimeoutMS` | keep trying for this long, in all, while the server restarts | 0: no waiting |
| `timeoutMS` | time limit of operations that set none | none |
| `socketTimeoutMS` | longest wait for a reply when no time limit applies | 300000 |
| `compressors` | `snappy`, `zstd`, in order of preference | none |
| `w`, `journal` | `w=0` or `w=1`, and `journal=true` | the server's |
| `retryReads` | run a read again once after a network failure | true |
| `appName` | name shown in the server's log | none |

`tls=true`, `replicaSet`, host lists and `mongodb+srv://` are refused, and so is any unknown option.

## Behaviour worth knowing

- **Time limits.** `max_time_ms` is sent to the server as `maxTimeMS`. The client waits one second
  longer, so the usual outcome is the server's own error 50 and a connection that stays usable.
- **Broken connections.** A connection serves again only after its whole reply was read and matched to
  the request. After a timeout, a cancellation or a network failure it is closed. Idle connections
  are checked before use, so one the server closed in the meantime costs no failed request.
- **Trying again.** Reads run once more after a network failure, or for as long as
  `serverSelectionTimeoutMS` allows, counted from the first failure; an attempt to connect started
  near the end of that time still gets one second. A server that answers that it is shutting down is
  asked again only within that time, so never when it is 0. `find` also starts over once when its
  cursor is lost, which a cursor you read yourself cannot do. Writes run again only when the server cannot have received
  them. When it may have carried one out without saying so, `is_outcome_unknown` is true: no answer
  came (stage `Receive`), the answer could not be read, or the server was interrupted while it worked
  (a `Server` or `Write` error with a code such as 50 or 11600).
- **Bulk writes** are divided to fit the server's limits on count and size. When a failure ends the
  list after its first message, the error is `Write`: `done` counts what was carried out and
  `cut_short` says what went wrong, and whether writes that are not counted may have been carried
  out: those of the message that failed, or with `w=0` those sent before it.
- **`w=0`** applies to inserts, updates, replacements and deletes. Commands that are useless without
  an answer (`find_one_and_update`, `$out` and `$merge`, `create_indexes`, `drop`) always ask for one.
- **Cancellation.** Cancelling the task scope ends a waiting call with `Cancelled`, and the server
  stops the operation when it sees the connection close.

Not here: replica sets, transactions, sessions, change streams, TLS, GridFS, and updates written as
pipelines (use `run_command`).

## Tests

`blood test pkg/mongo` runs without a server. With `MONGO_TEST_URI` set, the live tests run too, in
collections of their own that they delete afterwards.
