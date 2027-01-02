# COBPjs on a SQL context: design

Date: 2026-12-31
Status: approved by the owner on 2026-12-31; reviewer check done; the two owner questions are answered (BPjs base, second live copy) and `ctx.freeze` was added at the owner's request

## 1. Intent

COBPjs implements Context-Oriented Behavioral Programming (Elyasaf, 2021) on
top of BPjs. The current implementation is too slow, both when running and
when verifying, and the multi-query (join) branch is slower still.

This is a rebuild from scratch. The semantics of the paper stay:

- a selected event may have an effect on the context; the effect is applied
  right after selection and before any b-thread continues;
- a context-aware b-thread (CBT) is bound to a query; a live copy is spawned
  for each new result of the query, with the result as its seed;
- by default a live copy ends when its seed is no longer a result;
- queries can join.

The context becomes a relational database that is defined, queried and
updated with SQL written inside the program's JS files.

### Why the current implementation is slow

- Every `sync` in every b-thread silently adds a wait for "context changed",
  so every event that has an effect wakes every b-thread.
- The first b-thread to wake runs every query over every entity, runs the
  effect, runs every query again and diffs the two results.
- Every entity is its own entry in the BPjs store and is also captured inside
  each live copy, so verification serializes, hashes and compares the whole
  context on every explored edge.
- Run and verify can disagree: a live copy holds a live entity reference when
  running and a stale copy after a snapshot is cloned.

## 2. Goals, non-goals, anti-goals

### Goals

1. An event without an effect costs the same as in plain BPjs.
2. An event with an effect costs in proportion to what it changes (the tables
   it writes and the queries that read them), not to the number of b-threads
   or the size of the whole context.
3. Verification (`DfsBProgramVerifier`) and snapshot serialization work, and
   the context is part of the program state.
4. Running and verifying a program give the same behaviour.
5. Regular b-threads and contextual b-threads live in the same program.
6. Schema, data, queries, effects and behaviour are all written in JS files,
   with SQL as strings.
7. Changes to BPjs are small and general (not COBP-specific).
8. A benchmark reports old versus new, so "efficient" is a number.

### Non-goals

- Keeping the old API (`ctx.Entity`, `registerQuery` with a JS predicate,
  `insertEntity`, `getEntityById`, ...). Old programs must be ported.
- Defining CBTs, queries or effects from inside a running b-thread.
- Events that announce context changes (`CTX.Ended`, `CTX.NewResults`).
- Effects bound to an event set; effects are bound to an event name.
- Reading the context from code that runs outside a b-thread or an effect
  (for example inside an event-set predicate).
- Sequences, identity columns, user-defined triggers, clock or random
  functions in SQL.
- Contexts of many thousands of rows under verification. The design targets
  tens to a few hundred rows; larger contexts work but reload cost grows.

### Anti-goals

- Any hidden wake-up of b-threads.
- A b-thread being able to change the context by any route other than
  requesting an event that has an effect.
- A program that verifies differently from how it runs.

## 3. Constraints

- Java 11 source level, as BPjs.
- BPjs plus the hook described in section 6. Today COBPjs pins BPjs 0.13.0;
  it moves to the new build. The hook branch starts from the tip of
  `249-compact-visited-state-store` (owner's decision: that work is about to
  be merged into `develop`; see section 9). The hook build is installed under its own Maven
  version, `0.15.0-cobp-hook`, so it never overwrites an existing BPjs jar.
- Rhino 1.9.1, as shipped by BPjs.
- The user's rule for this machine: shell commands run in PowerShell.
- Implementation is done by subagents (Sonnet, medium effort), one task at a
  time.

## 4. Approaches considered

### A. Entities and JS predicates on a new immutable store

Same style as today, all JS. Entities sit in an immutable in-memory store;
after an effect only the touched entities are re-checked against the
per-entity predicates. Joins are declared as a list of queries plus a join
predicate.

Trade-off: smallest change for users and no new dependency, but no SQL, and
any query that looks at more than one entity at a time (counts, "no other row
such that...") has to be recomputed in full in JS.

### B. A real in-memory SQL engine behind `ctx` (chosen)

The context is an H2 in-memory database. Queries are `SELECT` statements,
effects are DML statements or JS functions that issue them. The state kept in
the snapshot is an immutable image of the tables; the database is a working
copy.

Trade-off: full SQL (joins, aggregates, subqueries) with little custom code.
Per effect the cost is the changed tables plus the queries that read them.
When a verification backtracks, the tables that differ are reloaded, which
costs their size. One new dependency (H2, pure Java).

### C. Our own SQL subset with incremental views

A hand-written SQL subset over the store of option A, with result sets
maintained incrementally.

Trade-off: the best asymptotic cost, but it means writing and trusting a SQL
evaluator, and it would only ever cover a subset of SQL.

### Choice

B. It gives real SQL inside the JS files, joins come for free, and for the
context sizes COBP programs use it removes the three costs listed in
section 1. A is weaker exactly where the paper wants more (joins,
aggregates). C carries the most risk for the least additional benefit at
these sizes.

## 5. What the programmer writes

### 5.1 Data side (`dal.js`)

``js
ctx.schema(`
  CREATE TABLE piece(
    id    VARCHAR PRIMARY KEY,
    kind  VARCHAR,
    color VARCHAR,
    cell  VARCHAR)
`)

ctx.populate('piece', [
  { id: 'p25', kind: 'Pawn', color: 'white', cell: 'e2' },
  { id: 'p35', kind: 'Pawn', color: 'black', cell: 'd3' },
])

ctx.query('WhitePawn', `SELECT * FROM piece WHERE kind = 'Pawn' AND color = 'white'`)

ctx.query('Threat', `
  SELECT a.id AS attacker, k.id AS king
  FROM piece a JOIN piece k ON a.color <> k.color
  WHERE k.kind = 'King'
`)

// effect as SQL: parameters come from the selected event's data
ctx.effect('Move', `
  DELETE FROM piece WHERE cell = :dst;
  UPDATE piece SET cell = :dst WHERE cell = :src
`)

// effect as a function, when logic is needed
ctx.effect('Promote', function (db, e) {
  const rows = db.query(`SELECT id FROM piece WHERE cell = :cell`, e.data)
  if (rows.length > 0) {
    db.exec(`UPDATE piece SET kind = 'Queen' WHERE id = :id`, { id: rows[0].id })
  }
})
``

### 5.2 Behaviour side (`bl.js`)

``js
// contextual: one live copy per result of WhitePawn
ctx.bthread('pawn advances', 'WhitePawn', function (pawn) {
  while (true) {
    sync({ request: Event('Move', { src: pawn.cell, dst: oneUp(pawn.cell) }) })
  }
})

// regular: untouched BPjs b-thread, may read the context
bthread('white moves first', function () {
  sync({ waitFor: whiteMoves, block: blackMoves })
})
``

### 5.3 The `ctx` API

Definition calls. Allowed only in top-level program code; calling one from a
b-thread or an effect throws.

| Call | Meaning |
|------|---------|
| `ctx.schema(sql)` | Run one or more DDL statements. |
| `ctx.populate(table, rows)` | Insert initial rows; each row is an object keyed by column name. |
| `ctx.exec(sql, params?)` | Run DML against the initial data. |
| `ctx.query(name, sql)` | Define a named query. Its result must include the primary-key columns of the tables its columns come from (see 5.4). |
| `ctx.effect(eventName, sqlOrFunction)` | Define the effect of events with that name. One effect per event name; a second definition throws. |
| `ctx.bthread(name, queryName, fn, options?)` | Define a CBT. `options.endWithContext` defaults to `true`. |

Read calls. Allowed in b-threads and in effect functions.

| Call | Meaning |
|------|---------|
| `ctx.runQuery(name)` | The current results of a defined query, as an array of read-only rows. |
| `ctx.runQuery(selectSql, params?)` | Run a `SELECT` against the current context. Anything that is not a read is rejected. |
| `ctx.isActive(seed)` | Whether the seed is still a result of its query. |
| `ctx.freeze(seedOrRow)` | A read-only value copy of the seed's current values. It never changes afterwards. |

Inside an effect function only:

| Call | Meaning |
|------|---------|
| `db.query(sql, params?)` | Run a `SELECT`; returns an array of read-only rows. |
| `db.exec(sql, params?)` | Run DML; returns the number of affected rows. |

`sync`, `bthread`, `Event` and `EventSet` from `base.js` stay as they are
today, including the request/waitFor/block/interrupt stack held in
`bp.thread.data`. The only change to `sync` is that it is no longer wrapped
by the context layer. Calling `bp.sync` and `bp.registerBThread` directly is
now harmless.

### 5.4 Rules

**Tables**

- Every table must have a primary key (one column or several). `ctx.schema`
  rejects a table without one, naming the table. (Owner's decision: it gives
  every row an identity and every table one canonical row order.)

**Parameters**

- Named only. `:dst` reads `dst` from the parameter object; a dotted path
  such as `:from.row` reads nested data.
- For an effect given as SQL, the parameter object is the selected event's
  data. If the data is a single value rather than an object, it is `:data`.
- Values are always bound, never pasted into the SQL text. Strings, numbers,
  booleans and null map to their SQL types.
- A parameter that cannot be resolved is an error.

**Effects**

- Run once per selected event, after selection and before any b-thread is
  resumed. B-threads resumed by that event already see the new context.
- One effect is one transaction. If any statement fails or the function
  throws, the context is left unchanged and the error is reported as a
  BPjs runtime error (in verification: a JS-error violation with its trace).
- Must be deterministic.

**Query results and identity**

- A named query must select the primary-key columns of every table that one
  of its result columns comes from (owner's decision). Those columns,
  together, identify a result; there is no `key` option and no "whole row"
  fallback. A self-join selects the key once per side, under different
  names (`a.id AS attacker, k.id AS king`).
- A named query that selects a column of a table but not all of that
  table's primary-key columns is rejected when the program starts, naming
  the query, the table and the missing column. So is a named query with no
  table column at all (a pure aggregate) and one whose result has two
  columns with the same name.
- A table that is used only to filter (joined or in a subquery, with none of
  its columns selected) is not required to contribute its key. The engine
  learns where columns come from from the database, not by parsing SQL, and
  that does not reveal such tables. If leaving the key out makes two result
  rows indistinguishable, the next rule reports it.
- If two rows of one result have the same identity, defining or evaluating
  the query is an error.
- The rule is for named queries. An ad-hoc read with
  `ctx.runQuery(selectSql)` may select anything, including aggregates.
- Column names are visible in JS exactly as written in the SQL (`AS player`
  gives `row.player`).

**Live copies**

- When an effect adds a result to a query, every CBT bound to that query gets
  a new live copy in the same step, and it runs to its first `sync` in that
  step. Initial results get their live copies when the program starts.
- When an effect removes a result and the CBT has `endWithContext: true`, the
  live copy is removed before any b-thread is resumed. It is not woken. If it
  set an interrupt handler (`bp.setInterruptHandler`), the handler runs, as
  for a BPjs interrupt.
- A removed live copy does not continue even if it requested or waited for
  the event that removed it.
- Only the net change of an effect counts. A result that leaves and returns
  within one effect changes nothing.
- A live copy whose function returned is not restarted while its result
  stays. If the result leaves and later returns, a new live copy starts.
- With `endWithContext: false` the live copy is left alone when its result
  leaves. If the result returns while that copy is still alive, a new
  live copy starts next to it, as in the paper (LC' = LC'run U LC'new;
  confirmed by the owner). Two
  copies that reach the same state are merged by BPjs. Only CBTs that end
  with their context are ever looked up by name.

**Seeds and rows**

- The seed is a read-only view of its result that always shows the current
  values. It stores only the query name and the identity. Example: a CBT
  bound to "every cell" whose live copy started while `cell.value` was null
  reads `'X'` from `cell.value` once an effect has set it.
- The seed stays live for the whole life of its live copy, including after
  the snapshot that holds it was copied, or serialized and read back, in
  either serialization mode.
- `ctx.freeze(seed)` returns a frozen copy: the seed's values at the moment
  of the call, as a read-only row that later effects do not change. It keeps
  its values through copying and serialization. Freezing a row returns the
  row itself. Freezing a seed whose result has left the context throws.
- If the result has left the context (possible only with
  `endWithContext: false`), the identity columns stay readable and any other
  column throws.
- Rows returned by `ctx.runQuery` and `db.query` are read-only value copies.
- Assigning to a column of a seed or a row throws, naming the column.
- Seeds and rows can be captured in closures, used as event data and logged.
  Two seeds are equal when query and identity are equal; two rows are equal
  when their values are equal.

**Regular b-threads**

- Are plain BPjs b-threads. They may read the context, are never ended by a
  context change, and change the context only by requesting an event that
  has an effect.
- May use `bp.store` for their own keys. The key that holds the context is
  reserved; writing it from a b-thread is an error.

## 6. Changes to BPjs

> Note (2027-01-01): the hook described in this section was replaced. Effects are
> applied, live copies ended and new ones started in the event step of BPjs's
> `StorageModificationStrategy` (`eventSelected(event, snapshot, bthreads)`),
> implemented by `ContextStorageStrategy`. The start, outside the event step, is
> done by `ContextStorageStrategy.start(bprog)`, which puts the first context image
> into the store and starts a live copy for every result of each contextual
> b-thread's query, before the program's b-threads run. In a step, the whole
> strategy step runs first (the effect is applied, departed live copies are removed
> from the set of b-threads and new ones are registered), and BPjs then, after
> applying the step's store changes, ends the removed b-threads together with
> those the event interrupts. This supersedes what the note of 2027-01-01 (2) at
> the end says about the hook remaining and about the order in a step. The rest of
> the design is unchanged.

> Note (2027-01-02): the event step changes the store and starts live copies, but
> does not end b-threads. It is `eventSelected(event, snapshot)`. A live copy ends
> by being interrupted: at the end of the start and of every step, its sync
> statement gets an interrupt set (`LiveCopyInterrupt`) that contains what the
> b-thread asked for and the event in whose step the copy's result leaves. BPjs
> checks it right after the step, on the same thread. A failed `bp.ASSERT` in a
> function effect is an error of the effect, not a failed assertion: the context
> is unchanged, a run stops with the error, and verification reports a violation
> with the trace.

> Note (2027-01-02, later the same day): BPjs reports a failed `bp.ASSERT` in
> the event step as a failed assertion, and COBPjs lets it through: the event step
> throws the `FailedAssertionException` found in the effect's failure.

One general extension point, on a new branch of the BPjs repository.

``java
// in il.ac.bgu.cs.bp.bpjs.model
public interface SyncSnapshotHook {
    /** Before the b-threads registered at setup run for the first time. */
    default void beforeStart(HookContext hc) {}
    /** After an event was selected and interrupts were handled,
        before any b-thread is resumed. */
    default void afterEventSelected(BEvent selected, HookContext hc) {}
}
``

`BProgram` gets `setSyncSnapshotHook` / `getSyncSnapshotHook` (default: none).
`BProgramSyncSnapshot.start` calls `beforeStart`; `triggerEvent` calls
`afterEventSelected` right after `handleInterrupts` and before b-threads are
split into resuming and sleeping.

`HookContext` lets the hook:

- read the data store of the snapshot;
- put and remove store entries. These changes are visible to every b-thread
  that runs in this step (resumed and newly started) and are part of the next
  snapshot;
- list the b-thread snapshots;
- remove a b-thread snapshot. It is treated like an interrupted b-thread:
  listeners get `bthreadRemoved`, its interrupt handler runs, and it does not
  resume;
- reach the global scope that belongs to this snapshot.

New b-threads are registered through the existing `BProgram.registerBThread`
and are started by the existing `executeAllAddedBThreads`.

Both the runner and the verifier go through `start` and `triggerEvent`, so
both get the hook with no further change. Nothing else in BPjs changes:
hashing and comparing a store value already fall back to the value's own
`hashCode`/`equals`, and serialization stubbers are already pluggable through
`BPjs.registerStubberFactory`.

The BPjs change comes with its own unit tests: hook called in both places, a
store change made by the hook is seen by a b-thread resumed in the same step,
a b-thread removed by the hook does not resume and its interrupt handler
runs, a b-thread registered by the hook runs in the same step, and a program
without a hook behaves as before.

## 7. How the context layer works

### 7.1 State

The context is one entry in the BPjs store under a reserved key. Its value is
a **context image**: an immutable Java object holding, for each table, the
rows in a canonical order, with a cached hash and value equality.

- Tables that an effect did not change are shared between the old and the
  new image.
- If an effect leaves a table's content exactly as it was, the old table
  object is reused, so equal contexts are normally the same object.
- Query results are cached on the image as derived data. They are not part of
  equality or hash.

### 7.2 The database

One H2 in-memory database per b-program, outside the state. The engine
remembers which image the database currently holds.

- Before an effect or a read that needs the database, the engine makes the
  database match the needed image by reloading only the tables that differ.
  When running, this never happens after start. When verifying, it happens
  when the search moves to a state that is not the child of the previous one.
- After an effect, the engine reads back only the tables the effect changed
  and builds the new image.
- Identifier case is kept as written, so column names reach JS unchanged.
- Access to the database is guarded by a lock. Effects run on the BPjs driver
  thread before b-threads are resumed; reads from b-threads may come from
  several executor threads.

### 7.3 The hook

`beforeStart`: build the first image from the schema and initial data, put it
in the store, and register a live copy for every initial result of every
query that has a CBT.

`afterEventSelected(e)`:

1. Look up the effect by `e.name`. If there is none, return. Nothing else is
   done.
2. Apply the effect to the image in the store; get the new image.
3. If the image changed, put it in the store.
4. For each query that has at least one CBT and reads a changed table,
   compute added and removed identities between the old and new results.
5. Remove the live copies of removed identities (for CBTs that end with their
   context). Register live copies for added identities.

Queries that no CBT is bound to are evaluated only when something calls
`ctx.runQuery` on them.

A live copy is an ordinary BPjs b-thread whose name is built from the CBT
name and the identity, so it is found by name when it has to be removed.

When verifying, every copied snapshot carries its own copy of the program's
global scope. The hook must therefore start live copies from the CBT
definitions as seen through the scope of the snapshot being triggered, not
from function references held on the Java side. Otherwise a live copy would
run against the original global scope and a write to a global variable could
leak between verification branches. `HookContext` exposes what is needed
for this (section 6).

### 7.4 Which tables a query reads, which tables an effect changed

Both must be exact or err on the side of "more":

- a query that is wrongly thought to read a table is merely recomputed more
  often;
- a query that is wrongly thought not to read a table would miss changes, and
  a changed table that goes unnoticed would corrupt the state. Neither may
  happen.

### 7.5 Serialization

- In-memory snapshot copies and the verifier's stored states pass the context
  image by reference through a serialization stubber, so copying costs the
  same whatever the context size. The stub carries an id from a registry
  owned by the context program. The registry is canonical (equal images get
  the same id, so equal states serialize to equal bytes) and keeps every
  image resolvable for as long as the context program lives, because the
  verifier may rebuild a state from its bytes much later.
  (An image is kept from the moment an id is handed out for it. Until then no
  bytes refer to it, and it is held only weakly, so that a plain run does not
  keep every context it went through.)
- A switch on the context program selects portable mode, in which the image
  is written by value, for snapshots that leave the JVM.
- The seed is serializable and holds only the query name and the identity.

### 7.6 Entry points in Java

- `ContextBProgram`: as today, a resource-based b-program that loads
  `base.js`, the context library and the user's files.
- A static install method that attaches the context layer to any `BProgram`
  (sets the hook, puts the Java side in the global scope, adds the library
  sources). `DebugableContextBProgram` stays, built on it, with its current
  contract (it does not add the library sources itself).
- `CliRunner` stays. It builds its own `BProgram` from files or standard
  input, as today, and attaches the context layer with the install method.
- The context program is closeable and releases its database.

## 8. Testing

Semantics (each as an automated test, run both by executing and by
verifying where it applies):

1. A b-thread that requested an event with an effect sees the new context
   when `sync` returns.
2. B-threads that neither requested nor waited for the event are not resumed.
3. An event without an effect leaves the context image untouched (same
   object).
4. Live copies spawn for initial results and for results added by an effect.
5. A live copy is removed when its result leaves; it is not resumed, even if
   it requested the event; its interrupt handler runs.
6. `endWithContext: false` keeps the live copy; identity columns readable,
   others throw; `ctx.isActive` is false.
7. A join query spawns one live copy per result row and ends it when either
   side leaves.
8. A seed shows current values after an effect changed its row.
9. Regular and contextual b-threads in one program; a regular b-thread reads
   the context and uses `bp.store` for its own key.
10. Errors: assigning to a seed or a row; `db` used in a b-thread; a
    definition call inside a b-thread; writing the reserved store key; a SQL
    error in an effect; a missing parameter; a non-read passed to
    `ctx.runQuery`; duplicate identity in a result. Each fails with a clear
    message, leaves the context unchanged, and shows up as a violation when
    verifying.
11. Verification branches do not leak: two alternative events with different
    effects, and an assertion on the context on each branch.
12. Verification finds the expected number of states and edges for small
    programs whose state space is counted by hand.
13. Two paths that reach the same context and b-thread states are recognised
    as the same state.
14. A snapshot with live copies and a non-trivial context survives a
    serialize/deserialize round trip, in copy mode and in portable mode, and
    continues to run identically.
15. The scenarios of the existing tests (`activeOnlyIfInContext`,
    `activeOnlyIfInContext_2Contexts`, `alwaysOffContext`,
    `checkingPriority`, `noOneInContext`) rewritten for the new API.
16. Live and frozen: a seed read after an effect shows the new value while a
    copy frozen before the effect shows the old one; both still hold after
    the snapshot is copied and after a portable round trip made between the
    freeze and the effect.

Ported examples: TicTacToe (including `verification.js`), HotCold,
SampleProgram. Each runs, and verification of each runs to completion.

- On `master`, TicTacToe's `verification.js` requests `Event("X", cell)`
  with the whole entity as data, while every rule matches on
  `Event('X', c.location)`. The simulated X moves are therefore never seen
  by the rules. The port fixes this (the simulated move carries the cell's
  coordinates).
- `SampleProgram/bl.js` contains `ctx.runQuery((e)=>null.length)`, which
  throws by construction. It is dropped in the port.
- The old and the new TicTacToe must agree on the verification verdict
  (violation or not, and which kind). The test asserts that agreement, not
  the absence of a violation.

Benchmark: a small harness that reports time, states and edges for
(a) verifying TicTacToe, (b) verifying HotCold with day and night, and
(c) a synthetic program whose context changes on every step, at three sizes.
The old implementation is measured first, in a temporary worktree of
`master` with the BPjs version it pins (0.13.0, which has to be downloaded)
and with the one-line TicTacToe fix above applied there, so both sides
verify the same program. Nothing is committed to `master`. The numbers are
written to `docs/benchmarks.md` next to the new ones. If the old code cannot be built
as it stands, the report says so and gives the new numbers alone.

## 9. Delivery

> Note (2027-01-01): after the work was finished, the branch `sql-context` was
> renamed `develop` and made the default branch of the repository, and `master`
> was renamed `deprecated-master`. The text below uses the names of the time.

- COBPjs work happens on a new, empty branch named `sql-context` that shares
  no history with `master`; `master` is not touched. Files worth keeping
  (`pom.xml`, `base.js`, `CliRunner`, the examples to port, the licence, the
  CI workflows) are brought over from `master` as the work needs them.
- The BPjs hook happens on a new branch in a separate worktree of the local
  BPjs repository. It starts from the tip of
  `249-compact-visited-state-store` (owner's decision). Its verifier (states kept as
  bytes and rebuilt later) is the model sections 7.5 and 8 must hold under.
  The build is installed into the local Maven repository so COBPjs
  can depend on it. Nothing is pushed or published.
- COBPjs version becomes 0.7.0.
- The README is rewritten for the new API.
- Old-API resources that are not ported (`Chess`, `evolvedTTT*.js`) are
  removed on the new branch. `Chess` already uses calls that do not exist on
  `master`.

## 10. Left to the builder

- Names and shapes of the internal Java classes.
- How `HookContext` makes store changes visible to resumed b-threads inside
  `BProgramSyncSnapshot` (both the b-thread store views and the map used when
  the next snapshot is built must see them).
- How changed tables are detected and how a query's tables are found, within
  the rule of section 7.4.
- How read-only is enforced for `ctx.runQuery` with SQL.
- The details of the seed class, within these limits: it is a Java class
  that implements Rhino's `Scriptable` directly. It must not extend
  `ScriptableObject` and must not implement `Map`, `List` or `Set`,
  because BPjs compares, hashes and prints those by reading every property
  (`ScriptableUtils`), which would break "equal when query and identity
  are equal" and would read columns on threads that have no current
  b-thread. Section 5.4 and tests 8 and 14 must hold, and two b-thread
  snapshots that hold equal seeds must compare as equal under the BPjs
  comparison in use (`StructuralComparator` on the newer BPjs).
- How b-thread writes to the reserved store key are rejected.
- The H2 version and connection settings.
- The layout of the benchmark harness.

## 11. Calls made by the designer (for the owner to check)

1. H2 as the SQL engine.
2. The old API is dropped; in-repo examples are ported; old code stays on
   `master`.
3. Reading is `ctx.runQuery`; `ctx.query` only defines.
4. Seeds show current values instead of a frozen copy.
5. Writing to a seed or row throws instead of being ignored.
6. Result identity: the primary-key columns of the tables the result's
   columns come from (the owner's rule). The designer's parts: it is checked
   through the database's column metadata, and filter-only tables are
   exempt, with the duplicate-identity error as the safety net.
7. Ended live copies are removed without being woken, with the interrupt
   handler as the cleanup point, and `endWithContext: false` as the opt-out.
8. CBTs, queries and effects can be defined only at the top level.
9. One effect per event name; no effects on event sets.
10. Two hook points in BPjs (`beforeStart`, `afterEventSelected`) rather
    than one.
11. `Chess` and `evolvedTTT*.js` are removed rather than ported.
12. Version 0.7.0.
13. The frozen copy is made with `ctx.freeze(seed)` (the owner asked for the
    ability; the name and the "throws when the result has left" rule are the
    designer's).

**Note, 2027-01-01.** Errors of `ctx` and `db` calls behave like ordinary
JavaScript errors. A caught one no longer fails the effect or stops the start,
because every call is now atomic: a call that throws leaves no trace.

**Note, 2027-01-01 (2).** BPjs gained a step of its own for this: a storage
strategy's `eventSelected(event, snapshot)`, whose store modifications are
applied before any b-thread is interrupted or resumed. The effect of an event is
applied there, by `ContextStorageStrategy`. The hook of section 6 remains for
what that step cannot do: it sets up the context at start, and after an event
it ends the live copies whose result left and starts the ones for new results.
The hook does not write the store. Order in a step: the effect is applied, the
b-threads the event interrupts are removed, the hook ends and starts live
copies, b-threads resume.
