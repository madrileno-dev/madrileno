# Database

The data layer is Postgres + skunk + Flyway, sitting under a small repository DSL that gives you `create`/`find`/`update`/`delete` for typical tables without writing SQL by hand.

You wrote SQL when you need it — for joins, aggregations, custom updates — but you don't write it for things every table needs.

## The pieces

| Layer        | Library / file                  | What it does                                                 |
| ------------ | ------------------------------- | ------------------------------------------------------------ |
| Driver       | skunk                           | Pure-Scala async Postgres client. No JDBC, no blocking.       |
| Pool         | `PgTransactor.resource`         | Built on skunk's session pool. `Main` constructs it as a `Resource`. |
| Sessions     | `Transactor.{inSession, inTransaction}` | Acquires a session from the pool and runs `DB[A]` / `DBInTransaction[A]` blocks. |
| Migrations   | Flyway                          | One-shot via `runMain madrileno.main.MigrateMain` (`migrate` / `info` / `validate` / `clean`). Migrations live under `src/main/resources/db/migration/`. |
| DSL          | `madrileno.utils.db.dsl`        | `Table`, `Column`, the four `*Repository` traits, codec helpers. |

## Sessions vs transactions

Two type aliases capture the difference:

```scala
type DB[A]              = Session[IO] ?=> IO[A]
type DBInTransaction[A] = Session[IO] ?=> Transaction[IO] ?=> IO[A]
```

A `DB[A]` needs a session. A `DBInTransaction[A]` needs a session AND an open transaction.

```scala
transactor.inSession {
  for {
    a <- repo.find(idA)        // DB[Option[A]] — runs in autocommit mode
    b <- repo.find(idB)        // DB[Option[B]] — separate query, same session
  } yield (a, b)
}                              // → IO[(Option[A], Option[B])]

transactor.inTransaction {
  for {
    _ <- repo.findForUpdate(id) // DBInTransaction — takes a row lock
    _ <- repo.update(updated)
  } yield ()
}                              // → IO[Unit] — atomic
```

`inSession` doesn't open a transaction. Each statement autocommits. Multiple `inSession` calls do NOT compose into a transaction — each one acquires a fresh session from the pool. Opening a session or a transaction where one is already open does not compile: the inner one would take a second connection and commit on its own. A helper that returns a plain `IO`, or that takes a `NoOpenSession` itself, hides its session from the compiler, so give database helpers the type `DB[A]` or `DBInTransaction[A]`.

`inTransaction` opens `BEGIN`, runs the block, and `COMMIT`s. Any exception inside `ROLLBACK`s. `findForUpdate` (row-level locking) requires an active transaction and won't compile from a `DB`-only context — the implicit `Transaction[IO]` won't be in scope.

A repo method that always must be in a transaction (e.g., `bulkSetPositions`'s two-phase update) returns `DBInTransaction[A]`. A method that can run either way returns `DB[A]`.

## Defining a table

A `Table[Row]` is a singleton object describing the table's columns and codecs. The `Row` is a private case class that mirrors the row layout exactly. The domain type lives elsewhere; converting between the two is the row's responsibility.

```scala
private[repositories] final case class AuctionImageRow(
  id: AuctionImageId,
  auctionId: AuctionId,
  storageKey: StorageKey,
  fileName: String,
  contentType: ContentType,
  sizeBytes: SizeBytes,
  position: ImagePosition,
  uploadedAt: Instant,
  deletedAt: Option[Instant],
  // … new analyzer fields
) {
  def toAuctionImage: AuctionImage = this.into[AuctionImage].transform   // chimney
}

private[repositories] object AuctionImageRowTable
    extends Table[AuctionImageRow]("auction_image")
    with IdTable[AuctionImageRow, AuctionImageId]
    with SoftDeleteTable
    with ForeignIdTable[AuctionId] {

  override val id: Column[AuctionImageId]         = column("id", uuid.as[AuctionImageId])
  val auctionId: Column[AuctionId]                = column("auction_id", uuid.as[AuctionId])
  val storageKey: Column[StorageKey]              = column("storage_key", text.as[StorageKey])
  // …
  override val deletedAt: Column[Option[Instant]] = column("deleted_at", timestamptz.asInstant.opt)
  override val foreignId: Column[AuctionId]       = auctionId

  def mapping: (List[Column[?]], Codec[AuctionImageRow]) =
    (id, auctionId, storageKey, fileName, contentType, sizeBytes,
     position, uploadedAt, deletedAt, …)
}
```

Three things to know:

- **Codec adapters**, all available inside a `Table` object with skunk's `skunk.codec.all.*` imported:
  - `uuid.as[AuctionImageId]`, `text.as[StorageKey]`, `int4.as[ImagePosition]`: a skunk codec lifted to an opaque type.
  - `text.asEnum[Status]`: a Scala 3 enum stored as its case name (`TEXT` column, see `FeatureFlagRepository`). Its migration lists the case names in a constraint, `CHECK (status IN ('Open', 'Closed'))`. A row with a name the enum doesn't have fails to decode, so changing the cases takes more than one deploy (see [deployment.md](deployment.md#migrations-are-a-separate-step)).
  - `timestamptz.asInstant`: `TIMESTAMPTZ` as `Instant`.
  - `.opt`: a nullable column as `Option[A]`.
  - `listOf(text.as[Tag])`: a Postgres array as `List[A]`.
  - `text.asConvertedTo[URI]`: a type kebs has an `InstanceConverter` for (see `UserRepository`).
- **`mapping`** is the heart of the table. It enumerates the columns in row order and produces the row codec via twiddle types. Adding a column is one line in the case class, one column declaration, and one tuple entry in `mapping`.
- **Implementing the marker traits** (`IdTable`, `SoftDeleteTable`, `ForeignIdTable`) is what unlocks the corresponding repository.

## Identifiers

Primary keys are `UUID` columns. The application mints them via `IdGenerator.generateId(SomeId)`, which produces **time-ordered UUIDv7** (RFC 9562) rather than random v4 — see `madrileno.utils.crypto.UuidV7`. The leading 48 bits are a Unix-millisecond timestamp, so freshly inserted rows land near each other in the B-tree primary-key index instead of scattering, which is the index-locality win over v4. The Postgres `UUID` type and the `uuid.as[…]` codec are version-agnostic, so nothing in the schema or repositories changes; v4 rows created before the switch keep working and intermix freely. Resolution is milliseconds, so IDs minted within the same millisecond are not ordered relative to each other; and because the timestamp comes from the wall clock (`Clock[IO].realTime`), a clock rollback (e.g. an NTP correction) can produce an ID that sorts before an earlier one. This is index locality, not a monotonic-by-creation or sortable-sequence guarantee.

## The repository traits

Each trait gives you a vocabulary of operations. Every method takes `(using Session[IO])` and returns `IO`, so each is a `DB[A]`. Methods with a `lock` parameter default to `Lock.NoLock`; the others are `ForUpdate`, `ForNoKeyUpdate`, `ForShare` and `ForKeyShare`, and a lock only holds inside `inTransaction`.

| Trait | Method | Returns | Notes |
|---|---|---|---|
| `BaseRepository[A]` (all of them) | `insertIfAbsent(a)` | `Boolean` | `ON CONFLICT DO NOTHING`; `false` when a row conflicted |
| `IdRepository[A, Id](getId)` | `create(a)` | `A` | `INSERT … RETURNING` |
| | `createAll(as)` | `List[A]` | one multi-row `INSERT`; `Nil` sends nothing |
| | `upsert(a)` | `Unit` | `ON CONFLICT (id) DO UPDATE` every column |
| | `findById(id, lock)` / `findByIds(ids, lock)` | `Option[A]` / `List[A]` | |
| | `getById(id, lock)` | `A` | fails when the row is missing |
| | `existsById(id)`, `all`, `count` | `Boolean`, `List[A]`, `Long` | |
| | `update(a)` | `Unit` | whole row by id; silently does nothing if the row is missing or soft-deleted |
| | `updateById(id, a => a)` | `Boolean` | `SELECT … FOR UPDATE`, then `UPDATE`; `false` when missing |
| | `deleteById(id)`, `deleteByIds(ids)`, `delete(a)`, `deleteAll` | `Unit` | hard delete |
| `SoftDeleteRepository[A, Id]` (extends `IdRepository`) | `softDeleteById(id, at)`, `softDeleteByIds(ids, at)`, `softDeleteAll(at)` | `Unit` | sets `deleted_at` |
| | `restoreById(id)`, `restoreByIds(ids)` | `Unit` | |
| | `findByIdWithDeleted`, `findByIdsWithDeleted`, `findWithDeleted` (fails when missing), `existsByIdWithDeleted`, `allWithDeleted`, `countWithDeleted` | | include soft-deleted rows |
| | `purgeDeletedBefore(instant)` | `Unit` | hard-deletes rows soft-deleted before `instant` |
| `ForeignIdRepository[A, Id]` | `findByForeignId(id, lock)`, `findByForeignIds(ids, lock)` | `List[A]` | children of a parent by FK |
| | `countByForeignId(id)`, `existsByForeignId(id)` | `Long`, `Boolean` | |
| | `deleteByForeignId(id)`, `deleteByForeignIds(ids)` | `Unit` | hard delete |
| `FilteringRepository[A, F <: SqlFilter]` | `findByFilter(f, lock)` | `List[A]` | in the filter's order |
| | `findOneByFilter(f, lock)` / `getByFilter(f, lock)` | `Option[A]` / `A` | first row in the filter's order |
| | `existsByFilter(f)`, `countByFilter(f)`, `deleteByFilter(f)` | `Boolean`, `Long`, `Unit` | |
| | `findPageByFilter(f, lock)` | `(List[A], Long)` | offset page plus total; `F` mixes in `PageableSqlFilter` |
| | `findCursorPageByFilter(f, lock)` | `(List[A], Boolean)` | keyset page plus `hasMore`; `F` mixes in `KeysetSqlFilter` |
| `SoftDeleteRepository & FilteringRepository` | `softDeleteByFilter(f, at)` | `Unit` | extension in `SoftDeleteFilteringRepository.scala` |
| `AdvisoryLock` (object) | `transactionScoped(name, key)` | `Unit` | `pg_advisory_xact_lock`, released at commit or rollback |

`SoftDeleteRepository` overrides `baseFilter` with `deleted_at IS NULL`. That hides soft-deleted rows from the id- and foreign-id-based reads and from `update` / `updateById`, but **not** from the `*ByFilter` methods, which use only the filter's own predicates. That's why a row filter defaults `deletedAt = p.isNull`.

`updateById` reads `FOR UPDATE` and writes in two statements. Under `inSession` each statement autocommits and the lock is gone before the write, so call it inside `inTransaction`; the module pattern (`update[E]` in the scaffolded repository) does that and also carries the domain rejection.

Compose them as needed. `AuctionImageRepository`'s underlying `repository` extends all four:

```scala
private val repository:
    IdRepository[AuctionImageRow, AuctionImageId]
  & SoftDeleteRepository[AuctionImageRow, AuctionImageId]
  & ForeignIdRepository[AuctionImageRow, AuctionId]
  & FilteringRepository[AuctionImageRow, AuctionImageRowFilter] =
  new IdRepository[…](_.id)
    with SoftDeleteRepository[…]
    with ForeignIdRepository[…]
    with FilteringRepository[…] {
    override val table = AuctionImageRowTable
  }
```

This `repository` is private. The public `AuctionImageRepository` class exposes domain-shaped methods — `find(id): DB[Option[AuctionImage]]`, `listByAuction(auctionId)`, `markAnalyzed(id, …)` — that delegate to `repository.findById`, `repository.findByForeignId`, `repository.updateById`, etc.

This separation keeps the public surface in domain vocabulary, not SQL. Callers compose `Option[ProductName]` and friends; they never see `RowFilter` or `SqlPredicate`.

## Filters

`SqlFilter` is the contract for a filter object that knows its `filterFragment`, an optional `orderByFragment`, and pagination. A row-filter is a private case class keyed by typed predicates:

```scala
private[repositories] final case class AuctionImageRowFilter(
  id: SqlPredicate[AuctionImageId] = p.any,
  auctionId: SqlPredicate[AuctionId] = p.any,
  deletedAt: SqlPredicate[Instant] = p.isNull
) extends SqlFilter {
  override def filterFragment: AppliedFragment =
    SqlFilterDerivation.filterFragment(
      this,
      (AuctionImageRowTable.id, AuctionImageRowTable.auctionId, AuctionImageRowTable.deletedAt)
    )
  override def orderByFragment: Fragment[Void] = orderByColumns(AuctionImageRowTable.position -> true)
}
```

Predicate constructors live on `p`, and each works on a nullable or a non-null column:

| Predicate | SQL |
|---|---|
| `p.any` | no constraint (the default for every field) |
| `p.equal(x)`, `p.notEqual(x)` | `=`, `!=` |
| `p.in(xs)`, `p.notIn(xs)` | `IN`, `NOT IN`; an empty list matches nothing / everything |
| `p.greaterThan(x)`, `p.greaterThanOrEqual(x)`, `p.lessThan(x)`, `p.lessThanOrEqual(x)` | `>`, `>=`, `<`, `<=` |
| `p.between(x, y)`, `p.notBetween(x, y)` | `BETWEEN`, inclusive |
| `p.like(pattern, caseSensitive = true)`, `p.notLike(…)` | `LIKE`, or `ILIKE` when `caseSensitive = false` |
| `p.similarTo(pattern)`, `p.notSimilarTo(pattern)` | `SIMILAR TO` |
| `p.isNull`, `p.isNotNull` | `IS NULL`, `IS NOT NULL` |
| `p.isTrue`, `p.isFalse` | `IS TRUE`, `IS FALSE` |
| `p.isDistinctFrom(x)`, `p.isNotDistinctFrom(x)` | null-safe `<>`, `=` |

`SqlFilterDerivation.filterFragment(this, cols)` pairs the case class's fields with the columns in order and ANDs them. A filter with fields that aren't predicates (a `page`, a sort flag) writes `filterFragment` with `fromPredicates((pred -> col, …))` instead. With a single predicate, wrap the pair: `fromPredicates(Tuple1(key -> Table.key))`, because `(key -> Table.key)` alone is the pair, not a tuple of pairs, and doesn't compile. `orderByColumns(col -> true, …)` builds the `ORDER BY` (`true` for ascending).

For a list endpoint that paginates, the row filter mixes in a sub-trait of `SqlFilter` instead of (or as well as) overriding `orderByFragment` by hand: `PageableSqlFilter[SortField]` for offset pagination (it derives `orderByFragment` + `offsetLimitFragment` from a `PageRequest` — you supply `pageRequest` / `sortColumnFor` / `tieBreakColumn`), or `KeysetSqlFilter[S, I]` for keyset/cursor (it ANDs `(sortColumn, pk) < (?, ?)` onto the filter and fetches `limit + 1` — you supply `keysetCursor` / `keysetColumns` / `baseFilterFragment`). [http.md](http.md) walks through both, with `GET /v1/auctions` as the offset worked example.

Public list/find methods take typed parameters and build the filter internally:

```scala
def listByAuction(auctionId: AuctionId): DB[List[AuctionImage]] =
  repository.findByFilter(
    AuctionImageRowFilter(auctionId = p.equal(auctionId))
  ).map(_.map(_.toAuctionImage))
```

Default filters are safe-by-default. `deletedAt = p.isNull` means soft-deleted rows are hidden unless a caller opts in via `findByIdWithDeleted`.

## Updating

Three flavours, increasingly opinionated:

```scala
// 1. Whole-row replace. You produce the new row.
repository.update(updatedRow)

// 2. Read-modify-write under FOR UPDATE. The repo loads the row, locks it,
//    applies your transform, and writes back. Composes nicely with sealed-monad
//    when the transform can fail.
repository.updateById(id, _.copy(width = Some(w), analyzedAt = Some(now)))

// 3. Hand-rolled SQL. For multi-row updates, joins, or anything the helpers
//    don't cover.
sql"UPDATE … SET … WHERE …".command
```

For single-row updates, prefer `updateById(id, transform)` inside `inTransaction`: it takes the lock for you and reads as a domain-level operation.

## Hand-written SQL

Hand-written `sql"…"` names tables and columns through their `Table` object, never as text:

```scala
sql"""SELECT ${AuctionRowTable.*("a")}, b.${BidRowTable.amount.n}
      FROM ${AuctionRowTable.n} a
      JOIN ${BidRowTable.n} b ON ${BidRowTable.auctionId.n("b")} = a.${AuctionRowTable.id.n}"""
```

A renamed column then changes in one place, and every table a query touches has a `Table` object a reader can find. `Table.*` lists the columns and `Table.c` is the row codec, so `sql"SELECT ${T.*} FROM ${T.n} WHERE …".query(T.c)` decodes straight into the row; `col.n` is a column's name and `col.c` its codec for parameters.

Run a query with `session.execute` / `option` / `unique`, and a command with `session.execute(command)(args)`, taking the session with `summon[Session[IO]]` inside a `DB[A]`. A command returns skunk's `Completion`; the rows an `UPDATE` touched are in `Completion.Update(n)`:

```scala
session.execute(command)(args).map { case Completion.Update(n) => n; case _ => 0 }
```

`HandWrittenSqlSpec`, one of the [source checks](testing-guide.md#layer-5-source-checks), enforces this. It reads the names of the tables, views and materialized views the migrations create, and of their columns, from the migrated test database. It fails with `file:line` for each one written as text in a `sql"…"` string under `src/main/scala`. These don't count:

- `'…'` string literals and comments
- function calls, `::` casts and `AS` aliases
- an alias given right after an interpolated table (`${BidRowTable.n} bid`), wherever that query uses it

Names match as written, so `DATE` in capitals isn't the column `date`, while a quoted `"user"` is the table `user`. System views such as `pg_stat_statements` aren't created by the migrations, so they're never flagged. The check reads `sql"…"` strings only: SQL spliced in from a plain string with `#$`, or written with skunk's `const"…"`, isn't checked.

A query that has to name tables by hand goes in the spec's `exemptions`, with the reason:

```scala
Exemption("src/main/scala/madrileno/reporting/repositories/ReportRepository.scala", "ReportRepository.monthlyTotals", "a reporting query over three modules' tables")
```

The member is the class or object and its `def` or `val`, as the failure prints it, and the exemption covers every name in it, inner `val`s included. The spec also fails when an exemption no longer covers anything, so the list can't go stale.

## The two-phase reordering trick

Some operations can't be expressed as one statement because of constraints. Reordering positions is the canonical example: swapping `[A=0, B=1]` to `[A=1, B=0]` would violate the `(auction_id, position) WHERE deleted_at IS NULL` partial unique index mid-transaction.

`AuctionImageRepository.bulkSetPositions` does it in two phases inside one `inTransaction`:

1. Move every targeted row to a unique negative slot (`-(idx + 1)` per loop index). The partial unique allows it because no other row uses negative positions.
2. Move every targeted row to its final position. By now the original positions have been vacated.

The `ImagePosition` opaque type still rejects negatives in the domain — the negative integers exist only as raw `Int`s inside the repo helper, never as domain values.

## Migrations

Migrations are SQL files under `src/main/resources/db/migration/`, named `V<n>__<description>.sql`. Flyway runs them in order (in tests via Testcontainers, once per run when the shared container starts; in dev via `runMain madrileno.main.MigrateMain`; in prod via the image's `bin/migrate-main`). The application **does not auto-migrate at boot** — running migrations is always an explicit step.

Three rules:

1. **Never modify a migration that's been merged to `main`.** Flyway hashes every applied script; changing one breaks startup with a checksum error in any environment that already ran it. If you need to change something, add a new `V(n+1)__…` migration.
2. **Migrations are forward-only.** The template doesn't ship a "down" migration mechanism. If you need to undo something, write a new migration that does the undoing.
3. **Schema changes are domain changes.** Adding a column means updating `Row`, `RowTable.mapping`, and the domain class together. `TableColumnsSpec` compares every `Table` object with the migrated schema and fails on a column the schema doesn't have, on a `NOT NULL` column without a default that no `Table` maps, on a type or nullability that differs, and on a `CHECK (status IN (…))` that allows a value the column's codec can't read, as after an enum lost a case.

To back out a migration of your own that isn't merged yet, change it and run `./scripts/app.scala migrate --reset`: it empties this checkout's dev database and applies everything again. The next number is one above the highest on the base branch; what to do when another branch took it is in [parallel-work.md](parallel-work.md#migration-numbers).

## Connection pool and timeouts

`PgConfig` is loaded from the `pg.*` config block. Defaults: pool size 10, no SSL, default skunk caches (1024 each). Override per-environment via env vars (`PG_HOST`, `PG_PORT`, `PG_PASSWORD`, `PG_POOL_SIZE`, …). `pg.telemetry.capture-parameters` controls whether query spans carry bound parameter values — see [observability.md](observability.md#postgres-query-telemetry).

Three limits keep a slow or saturated database from piling up requests that wait forever:

| Setting | Env | Default | What it bounds |
| --- | --- | --- | --- |
| `acquire-timeout` | `PG_ACQUIRE_TIMEOUT` | `5s` | How long `inSession` / `inTransaction` waits for a free pooled connection. Past it the call fails with `DatabaseUnavailable`. It also covers opening a new connection when the pool has a free slot. A request that goes away while waiting stops waiting at once. |
| `statement-timeout` | `PG_STATEMENT_TIMEOUT` | `30s` | Postgres's `statement_timeout`, sent when each connection opens. The server cancels a statement that runs longer, waits on a lock included, with SQLSTATE `57014`; the connection stays usable. |
| `idle-in-transaction-timeout` | `PG_IDLE_IN_TRANSACTION_TIMEOUT` | `1m` | Postgres's `idle_in_transaction_session_timeout`. The server ends a session whose transaction sits idle longer — usually code awaiting something slow inside `inTransaction` — so its locks don't outlive it. The request fails with a 500 whose cause is `TransactionEndedWhileIdle`, and the pool replaces the connection. Skunk sees only a closed connection, so this is a guess from the transaction having been open longer than the timeout: a long, busy transaction that loses its connection to a restart is labelled the same way. |

`Inf` turns any of them off. A session that changes a setting (`SET statement_timeout = 0` for a migration-sized query) gets it back when the pool recycles the connection, because the recycler runs `RESET ALL`, which returns to the values sent at connect time. Behind PgBouncer, which rejects startup parameters it doesn't know, set both on the database role instead (`ALTER ROLE app SET statement_timeout = '30s'`, likewise `idle_in_transaction_session_timeout`) and set the env vars to `Inf`. Adding them to PgBouncer's `ignore_startup_parameters` alone makes it drop them, which turns both limits off. Two things change then. A role setting also applies to Flyway, which connects as the same user, so a migration that runs longer (a `CREATE INDEX` on a big table) needs `SET statement_timeout = 0` at its top or a separate migration role. And with `PG_IDLE_IN_TRANSACTION_TIMEOUT=Inf` the app can't tell an idle transaction the server ended from a dropped connection, so that request answers 503 instead of failing with `TransactionEndedWhileIdle`.

When the database can't answer, the request gets 503 `error:database-unavailable` instead of a 500 ([error-handling.md](error-handling.md#infrastructure-errors)): an acquire timeout, a statement timeout, a refused, reset or dropped connection, a database host that can't be reached or resolved, the server shutting down or out of connection slots. `/v1/health-check/readiness` reports to the load balancer whether Postgres answers at all, on a connection outside the pool, so a busy pool alone doesn't take the instance out of rotation ([deployment.md](deployment.md#health-checks)). `Transactor.inNewConnection` is that connection: opened for one call and closed after, with a read timeout of at most 2 seconds. That read timeout is safe there because the connection never sits idle; on pooled connections it would also close idle ones.

What these limits don't cover is a server that stops answering without closing the connection (a frozen VM, a network partition). A statement already sent on an idle pooled connection then waits until TCP gives up, since no server is running to apply `statement_timeout`. Readiness turns 503 within a few seconds in that case, since its check runs on a connection of its own with a short read timeout, so the load balancer takes the instance out once its failure threshold is reached.

The pool is shared across the application — there is no per-module pool. Sessions return to the pool when their `inSession` / `inTransaction` block completes, including on errors.

## Testing

`TestTransactor` (mixed into specs) starts a Postgres testcontainer, runs Flyway migrations, and exposes the same `Transactor` interface as production. `withRollback { … }` runs a test inside a transaction that rolls back at the end, so tests don't leak data between runs. See [testing-guide.md](testing-guide.md).

## Where to look next

- [domain-modeling.md](domain-modeling.md) — opaque types, smart constructors, Row-vs-domain separation.
- [adding-a-module.md](adding-a-module.md) — full vertical slice including a migration + `Row` + repository class.
- [sealed-monad.md](sealed-monad.md) — composing repository operations inside a sealed-monad for-comprehension.
