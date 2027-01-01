# db: SQL in, columns out

![core's database ports lead to DbRouter, which sends each connection to a JDBC lane or to an in-process cdb strand](../images/mod-db-map.svg)

## In one paragraph

`db` is the adapter that runs your SQL, for the database feature comando adds on top of its
agent harness; [Databases](../databases.md) shows it from your side. It opens connections, runs statements, cancels them,
reads schemas, and keeps the answers in memory in a compact form. It talks to servers such as QuestDB and
PostgreSQL through JDBC, the machine's cdb included, and to a [cdb](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md) inside the same process only for a connection whose host is `cdb`. Every call returns
at once; the answer arrives later as an intent. This page is for anyone who wants to know what happens between
pressing Run and seeing rows.

## 1. The idea: one lane per connection

A database connection can do one thing at a time. A window must never wait for one. `db` solves both with a simple
rule: each connection gets its own thread and its own queue, called a *lane*. Work for a connection lines up in its
lane. A slow query on one connection holds up nothing else.

The picture shows the route. [core](core.md) defines two ports and `db` implements both.

| Port | Who calls it | What comes back |
|---|---|---|
| `DatabasePort` | The effect router, for 8 effects: `OpenDb`, `CloseDb`, `TestDb`, `ExecuteSql`, `CancelSql`, `LoadSchema`, `ForgetSchema`, `ReleaseResult` | Intents, through the `IntentSink` |
| `QueryPort` | Claude's database tools, by way of [mcp](mcp.md) | A `CompletableFuture` of text rows, capped |

`DbRouter` is the one object the app hands to both. It looks at a connection's host. A host of `cdb`, or
`cdb:<folder>`, goes to `CdbAdapter`. Every other host goes to `DbAdapter`. The router remembers which adapter owns
each connection name and each request id, so a cancel always finds the right one.

> **Learn: a queue per resource.** Two people cannot write on the same line of a form at the same moment. One fix
> is a lock: whoever holds the pen writes, the other waits. Another fix is a queue: put the form on one clerk's
> desk and hand that clerk the requests. Nobody else touches the form, so nobody needs a lock. The second way is
> called *confinement*. In comando each connection is confined to its lane's thread. Requests wait in the lane's
> queue, the lane runs them one at a time, and the connection never meets two threads at once.

## 2. A statement's life

`DbAdapter` holds a `Lane` for each open connection. A lane is one JDBC connection and one strand named
`db-<connection>`. It lives while it holds a connection or has work queued.

| The driver gets | Value |
|---|---|
| URL | `jdbc:postgresql://<host>:<port>/<database>` |
| Login | `loginTimeout=20`; `connectExecutor` is `LoginThread`, so that a login can be ended ([§3](#3-cancel-two-threads-one-lock)) |
| Cancel | `cancelSignalTimeout=2` |
| Socket | `tcpKeepAlive=true`, and `sslmode` from the connection |
| Name | `ApplicationName=comando` |

1. The reducer emits `ExecuteSql` with a request id. `DbAdapter.execute` puts a task on the lane and returns.
2. The lane creates the statement and announces `SqlStarted`.
3. Rows arrive. The lane appends them to a `ColumnarResult` and reports progress with `SqlRows`: first after 100
   rows, then less and less often, at most every 50 000.
4. The lane ends with exactly one of `SqlCompleted`, `SqlFailed` or `SqlCancelled`, whatever goes wrong.

In autocommit the PostgreSQL driver reads a whole result into memory before it answers the first row. So a run of one
query, with no transaction open, gets a transaction of its own, in which the driver fetches 5 000 rows at a time; the
lane ends it before it says `SqlCompleted`. A query is one statement whose first word, past blanks, comments and
opening parentheses, is `SELECT`, `WITH`, `VALUES` or `TABLE`. In a transaction you began it streams too, and the lane
leaves the transaction to you. Every other text runs in autocommit, as some statements refuse a transaction, and the
driver reads its result whole: `EXPLAIN`, `SHOW`, a write with `RETURNING`, several statements at once.

An agent's statement, a description and a schema load share the lane, so they can meet your open transaction. What you
see then, and what a failed `COMMIT` keeps, is in [Databases §2](../databases.md#2-lanes). How the lane does it depends
on the server, which says at login what it is.

| Server | What the lane does with a question inside your transaction |
|---|---|
| PostgreSQL | Sets a savepoint first, and goes back to it when the question fails. It refuses an agent's text that would end the transaction or change its savepoints |
| QuestDB, which has no savepoints and drops what you wrote when a later statement fails | Refuses an agent's. Holds the newest schema load until the transaction ends |
| Any other, such as cdb | Sends it as it is |

On PostgreSQL, when only your `BEGIN` (or the `COMMIT AND CHAIN` before it) and what you `SET` have run, the lane
rolls them back and runs them again after a description, a schema load or an agent's statement that failed. Your first
statement still finds a transaction just begun, and `now()` in it is a moment after the question. The lane does not do
so after an agent's statement that succeeded, whose effects stay in your transaction, when you named another
transaction's snapshot, or when a text of several statements that ended one transaction and began the next holds a
backslash.

The result itself does not travel inside an intent. It sits in core's `ResultRegistry` under its request id, and the
intents carry only the id and the count.

Three more helpers keep a lane honest.

| Helper | Thread | Job |
|---|---|---|
| Health check | `db-timer`, a timed strand, asks; the lane checks | Every 60 s an idle connection must prove it is valid within 5 s, or it becomes `ConnectionLost` |
| Connection test | An errand of `Errands("db")` | Opens a connection of its own, outside any lane, and answers `ConnectionTested` |
| Schema load | The lane itself | Reads tables and columns, which the app can show as a tree in a side view |

The schema load asks QuestDB's own catalogue when there are at most 50 tables. Past that, and for other servers, it
runs one `information_schema.columns` query, capped at 50 000 rows.

`DbSettings.DEFAULTS` holds the numbers that shape a run.

| Setting | Default | Meaning |
|---|---|---|
| `queryTimeoutSeconds` | 0 | No time limit on your own statements |
| `maxRows` | 5 000 000 | Rows kept from one statement; the driver is asked for one more, to tell there were more |
| `maxBytes` | 1 GB | About the bytes of rows kept from one statement, for a server behind JDBC; it bounds what is read only where the rows stream |
| `fetchSize` | 5 000 | Rows the driver fetches per round trip of a query that streams |
| `healthPeriodSeconds` | 60 | Time between health checks |
| `abortAfterMillis` | 2 000 | How long a cancel may be ignored before the connection is dropped |

Claude's queries through `QueryPort` are bounded harder: 60 s per statement, and text rows up to the cap the tool
asks for.

## 3. Cancel: two threads, one lock

Cancel is the hard part, because it comes from another thread while the lane is busy. The danger is a gap: you
press Cancel in the instant after the lane checked for cancels and before the statement is running. If neither
side sees the other, the query runs on.

`Requests` closes the gap with one lock. It knows every request from the call that queues it to its last intent, and
each side looks and writes in one step, under the lock.

![Cancel under one lock: the caller marks the request and takes its stop, the lane leaves its stop and learns whether the request was cancelled](../images/mod-db-cancel.svg)

| Side | Under the lock | Then |
|---|---|---|
| The caller of cancel | Marks request 7 cancelled, and takes the way to stop it if it logs in or has started | Ends the login or stops the statement, if there is one |
| The lane | Asks whether request 7 is cancelled, and if not leaves the way to stop it | Runs the statement, or ends as `SqlCancelled` |

One of the two is second, and it sees what the first one wrote. So one of them acts, in every order. The same lock
orders a result against its release: a result released while it loads does not come back.

The server can drop a cancel that reaches it before the statement. For panel runs the lane retries the driver's
cancel call every 100 ms until the run ends or its abort is due. The driver may suppress repeated attempts for a
statement that does not stream.

A cancel tells a run that has not started its end at once, on the caller's thread. Closing the lane cancels what runs,
an agent's query or description included.

A login may take 20 s, so a cancel ends that too. It interrupts the lane's wait for the driver, which then gives the
login up and interrupts the thread that logs in. `LoginThread` makes that a virtual thread, `db-login`, because an
interrupt closes the socket a virtual thread waits on; the driver's own thread would wait on. A lock keeps the
interrupt inside the login.

| What you cancel | The login | The connection |
|---|---|---|
| A run on an open connection the lane must log in for again, such as after an abort | Ends | None is made; the next run logs in anew |
| The same, with the login just done | Was over | Stays, for the next run |
| A run on a closed connection, which is still opening for it | Ends, unless another run waits for it | Closed by core; it stays when another run waits |
| Your **Connect**, with **Disconnect** | Ends | None is made |
| The lane, by closing it | Ends | Closed |

When the system is still looking an address up, the
lane goes on at once, but the `db-login` thread ends only when the look-up does. A cdb inside comando has no login.

A cancel that arrives late would stop the wrong statement, the next one. While a query streams, the cancel goes to
the server through the connection, so the lane first shuts that way, and waits for a cancel under way, and only then
ends the transaction.

A server can still ignore a cancel. The lane does not wait for good manners. The timer checks again after
`abortAfterMillis`, 2 000 ms. If the statement is still running, `connection.abort()` drops the connection, the
statement ends as `SqlCancelled`, and the next run opens a fresh one. The driver's cancel call is itself sent from
a separate virtual thread, because it can block on the network.

Direct SQL can be withdrawn until execution starts. After it starts, a stop requests cancellation and the future
keeps the database's answer. With pgjdbc the lane schedules the execution deadline for direct SQL, schema questions
and panel SQL with a configured timeout. It sends a deadline cancel or an explicit direct stop through the connection.
Before another run, savepoint cleanup or a cursor fetch, the lane waits for each cancel socket's peer to close it.
`CancelSockets` distinguishes closure from a transport error or a timeout. When closure is unconfirmed, the lane
retires the connection. Before retiring a connection with a buffered autocommit result, the lane can use the receive
margin to read that result. A completed write keeps its update count or buffered result when available. If the driver
cannot read returned rows, the result warns that the statement completed and its rows are unavailable. The
connection-loss notice reports if an open transaction ended with the connection.

After a connection is lost with your transaction open, the lane does not send your next `COMMIT` or `ROLLBACK`, unless
you began another transaction. It tells it as failed: the transaction was not committed or, on a server other than
PostgreSQL or when the connection broke during the commit, the server did not say whether it kept the changes.

> **Learn: a race condition.** Two threads *race* when the result depends on which one gets there first, and one
> of the orders is wrong. Races hide well: the bad order may happen once in a million runs, and never while you
> watch. You do not fix a race by testing harder. You fix it by making every order correct. The simplest way is a
> *lock* around the look and the write, so nobody can act between them. Two people who share one diary cannot book the
> same hour if each holds the diary while reading the page and writing on it. In comando the diary is `Requests`, and
> the lock is held for the look and the write only, never while a statement runs.

## 4. Results: kept as columns

![A result is kept column by column in chunks of 16 384 values; readers stop at the published row count](../images/mod-db-columns.svg)

A grid shows rows, but `ColumnarResult` stores columns. Each column is a list of arrays, 16 384 values to an array.
Only the first array starts small: 64 values, doubled, by copying, until it holds 16 384, so a short result does not
reserve 16 384 values per column. After that a new array is added when the last one fills, and the values already
held are never copied again.

| Column kind | Stored as |
|---|---|
| `LONG`, `BOOLEAN` | `long` |
| `TIMESTAMP` | `long`: microseconds since 1970, UTC |
| `DOUBLE` | `double` |
| `TEXT` | `String` |
| SQL NULL, any kind | One bit in a bitmap beside the column |

> **Learn: rows or columns.** A table can be kept in memory two ways. Row by row is like a stack of index cards:
> each card holds everything about one event. Column by column is like a spreadsheet cut into vertical strips: one
> strip holds every price, another every time. Strips win when you work on one field at a time, such as "average
> the price". The values sit side by side in one plain array, so the processor reads them fast and each takes 8
> bytes with no wrapper object. Analytical databases store data this way. comando does the same for the answer:
> five million rows of numbers stay plain arrays of `long` and `double`.

The grid starts painting while rows are still arriving. That means one thread writes the result while others read
it. `ColumnarResult` makes this safe without a lock: the writer fills the cells of a row first, and only then
raises `rowCount`. Readers ask for `rowCount` and never look past it.

> **Learn: safe publication.** Threads do not automatically see each other's writes at once. A processor may keep
> a fresh value to itself for a while, or reorder two writes. So "I wrote the cells, then the count" is not enough
> on its own: a reader could see the new count and old, empty cells. Java's `volatile` keyword fixes the order. A
> write to a volatile field *publishes* everything that thread wrote before it; a read of that field sees all of
> it. In comando `rowCount` is the volatile field. It is the gold line in the picture: everything above it is
> finished and visible, everything below belongs to the writer alone.

## 5. cdb, without a network

`CdbAdapter` gives the same service for a connection whose host is `cdb` or `cdb:<folder>`: it opens
[cdb](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md) inside comando, with no socket and no driver. This
is opt-in. The machine's cdb is a server process of its own, and the **local cdb** connection, like any other host,
reaches it over the PG wire through `DbAdapter`. Each connection name gets a strand, `cdb-<name>`, which calls the engine
directly.

| Topic | How `CdbAdapter` does it |
|---|---|
| Which database | The host says: `cdb` is the default folder, `cdb` in the data root; `cdb:<folder>` names another |
| Two connections, one folder | They share one open database, counted, and closed with the last of them |
| The result | `CdbResultView` shows the engine's own pages; nothing is copied |
| Cancel | A waiting run never starts; a running one stops at its next page |
| Describe | `SHOW COLUMNS`, capped at 10 000 rows |

The reducer cannot tell the two adapters apart. Both answer with the same intents, and both results implement
core's `ResultView`. Why comando has a database of its own is told in
[ADR 0158](../adr/0158-cdb-comandos-own-database.md).

## 6. What db may depend on

| Direction | Rule |
|---|---|
| `db` depends on | [core](core.md), [cdb](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md), and the PostgreSQL JDBC driver |
| Depends on `db` | [app](app.md), which builds it and plugs it into the ports |
| Never | `ui`, `claude`, `mcp`, `tools`. They reach a database only through core's ports |

`db` holds one package, `dev.marregui.comando.db`, with nine classes. Six are public: `DbRouter`, `DbAdapter`,
`CdbAdapter`, `ColumnarResult`, the `DbSettings` record, and `LoginThread`, which the driver makes by its name. `Lane`,
`Requests` and `CdbResultView` stay package-private.

Passwords never rest in `db`. The app hands `DbAdapter` a function that fills a password in for one connect; see
[ADR 0020](../adr/0020-passwords-in-the-macos-keychain-through-security.md). What SQL Claude may run is decided
before it reaches `QueryPort`; see [ADR 0023](../adr/0023-sql-from-claude-lexical-policy-production-refused.md).

## 7. Tests

Run them with `./gradlew :db:test`. The adapter tests use real databases. The lane's tests use a server that
stops answering or a driver that fails, because a real database does neither on request.

| Test | Against | What it pins down |
|---|---|---|
| `DbAdapterTest` | cdb, embedded in the test and served on the Postgres wire | Open, run, cancel, schema, Claude's queries, inside your transaction too on a server without savepoints, no lane left behind |
| `DbAdapterPostgresTest` | PostgreSQL in a container; skipped without Docker | One query, whatever its shape, streams and leaves your transaction alone; a question inside it keeps its writes, one of comando's right after `BEGIN` leaves it as just begun, and an agent cannot end it; a commit the server rolls back, and the end of a transaction lost with its connection, are told as failed; an edit that ends a transaction says so; cancel ends a running statement, one sent ahead of it included, and never the next one; a withdrawn query never runs |
| `DbAdapterQuestDbTest` | QuestDB in a container; skipped without Docker | Inside your transaction an agent is refused and a schema load waits, so your rows stay; a commit after a failed statement is told as failed, with what is kept; an agent's own transaction takes its statements |
| `LaneTest` | A server that stops answering | Claude's queries and schema loads are bounded in time |
| `LaneSpecChangeTest` | Stub servers on the Postgres wire | A connection edited while it connects, sits idle or runs a statement: the next statement runs on the new server only, and the old connection is closed; nothing runs once close has begun; a reopening that fails is told as closed, and a connection the server ended as lost; a cancel, a Disconnect and a close end a login the server does not answer, and leave no thread and no socket |
| `LaneFailuresTest` | A driver that fails on purpose | Every call is answered, whatever the credentials or the driver throw; a cancel before a run starts is told at once, one the driver was not ready for is sent again, and one that comes late does not cost your transaction; a close or an edit that ends a transaction is told; a close stops what runs and leaves no late login open |
| `ColumnarResultTest` | Reader threads beside a writer | Rows below the count read correctly while the result grows |
| `CdbAdapterTest`, `CdbAdapterIntegrationTest` | cdb in a temporary folder | Types, failures, sharing a folder, no strand left behind |
| `CdbRoutingTest` | Both adapters behind `DbRouter` | Each connection reaches its own adapter, and so does its cancel |
| `CdbFacadeRulesTest` | The classes of every comando module | Only the `Cdb*` classes of `db` depend on cdb, and only on its facade package `dev.marregui.cdb` |

Each adapter test waits for intents on a `RecordingSink`; see [testkit](testkit.md).

## Where next

- [cdb](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md): the database on the other side of `CdbAdapter`.
- [core](core.md): strands, errands and the ports this module implements.
- [mcp](mcp.md): how Claude's tools reach `QueryPort`.
- [The architecture](../architecture.md): the thread rules every adapter follows.
