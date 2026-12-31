# COBPjs on a SQL Context Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rebuild COBPjs so that the context is an in-memory SQL database driven from JS, effects run once in a BPjs hook right after event selection, and running and verifying are fast and agree with each other.

**Architecture:** BPjs gets one general hook (`SyncSnapshotHook`) called before start and after each event selection. COBPjs keeps the context as one immutable `ContextImage` value in the BPjs store; an H2 in-memory database is a working copy that is brought in line with the image only when needed. The hook applies the effect, stores the new image, and adds or removes live copies by diffing query results. No b-thread is ever woken by the context layer.

**Tech Stack:** Java 11 source level, Maven, BPjs (Rhino 1.9.1), H2 2.2.224, JUnit 5 (COBPjs), JUnit 4 (BPjs).

**Spec:** `docs/superpowers/specs/2026-12-31-cobpjs-sql-context-design.md`

**Execution:** subagent-driven; implementers run on Sonnet at medium effort (owner's instruction).

## Settled with the owner

- A1. The BPjs hook branch starts from the tip of `249-compact-visited-state-store`, which is about to be merged into `develop`.
- A2. With `endWithContext: false`, a result that returns while its old live copy is alive starts a second copy.
- A3. A seed is live (it always shows the current values, also after copying and serialization), and `ctx.freeze(seed)` gives a frozen copy.

- A4. Every table must have a primary key; `ctx.schema` rejects a table without one.
- A5. A named query must select the primary-key columns of every table one of its result columns comes from; those columns are the result's identity. There is no `key` option.

## Decisions made while executing

These override the task text where they differ.

- D1 (Task 2). The SQL scanner follows H2 2.2.224's lexical rules, not only the two comment forms listed in Task 2: `//` and `--` line comments, nested block comments, `'...'` and `$$...$$` strings, `"..."` and backtick identifiers with doubled-quote escapes, `$` inside names.
- D2 (Task 3). The tables an effect changed are read from H2's per-table modification counter (`INFORMATION_SCHEMA.TABLES.LAST_MODIFICATION`) if a test confirms it is reliable; the statement-text rule in Task 3 is the fallback only.
- D3 (Task 4). A query whose SQL text contains `U&"` (any case) is taken to read all tables, because the scanner does not decode Unicode-escaped identifiers.
- D4 (Task 4). A closed engine or database throws `IllegalStateException` from every method except `close()`. `ContextImage`'s results cache and engine back-reference are added in Task 4.
- D5 (Task 6). The live-copy name must be unambiguous, because live copies are removed by name: inside each identity value a backslash is written as two backslashes and a comma as backslash-comma, and then the values are joined by `,`.
- D7 (Task 3, done). `ContextDatabase` keeps every table stored in primary-key order: `load` inserts in canonical order and `readTable` rewrites a table it finds out of order. Automatic statistics and the query cache are off. So equal images answer every query identically (tied `ORDER BY`, `LIMIT`, subqueries). `readTable` keeps dirtiness that existed before a rewrite, so callers drain first and read after.
- D8 (Task 3, done; Task 4). The schema may not contain sequences or identity/auto-increment columns (rejected by `executeDdl`); Task 4 adds the same rejection for `INVISIBLE` columns and for triggers, since the table rewrite would lose the first and fire the second.
- D9 (Task 4). Effects, `ctx.exec` and `db.exec` accept only `INSERT`, `UPDATE`, `DELETE` and `MERGE` statements, one statement per call after splitting; anything else is rejected by first keyword before it runs. `TRUNCATE`, DDL and `COMMIT` would escape the effect's transaction or change the schema after start.
- D6 (Task 9). `hotColdVerifiesToCompletion` and `ticTacToeVerifiesToCompletion` also assert that more than one state was scanned and that the verdict was recorded.

## Global Constraints

- Shell commands run in the **PowerShell** tool only, never Bash. Quote Maven `-D` arguments: `mvn test "-Dtest=Name"`.
- Two repositories:
  - COBPjs: `C:\Repositories\COBPjs`, branch `sql-context` (empty branch; bring files from `master` with `git show master:<path>`). Never commit to `master`.
  - BPjs: work only in the worktree `C:\Repositories\BPjs-cobp-hook`, branch `cobp-sync-snapshot-hook`. Never touch `C:\Repositories\BPjs` itself or its other worktrees.
- Nothing is pushed or published.
- Java source and target level 11.
- BPjs dependency of COBPjs: `com.github.bthink-bgu:BPjs:0.15.0-cobp-hook`.
- H2 dependency: `com.h2database:h2:2.2.224`.
- All COBPjs Java classes live in package `il.ac.bgu.cs.bp.bpjs.context`.
- The reserved store key is the string `COBP.context`.
- A live copy's b-thread name is `"Live copy: " + cbtName + " [" + identity values joined by "," + "]"`.
- Column and table names reach JS exactly as written in the SQL. Table names passed to `ctx.populate` match case-insensitively.
- Every error the context layer raises towards a program is a `BPjsRuntimeException` (or a JS error that BPjs turns into one), with a message naming what was attempted.
- TDD: write the test, watch it fail, implement, watch it pass, commit.

## Review Focus

Inputs the spec implies but does not spell out. Each has a test in the task that owns the code.

1. A `:` that is not a parameter (inside a string literal, a `::` cast, a comment) must be left alone. (Task 2)
2. Mixed-case names: `ctx.populate('Piece', ...)` for table `piece`, and `SELECT p.id AS playerId` readable as `row.playerId`. (Task 3)
3. Row order must not depend on how the database was loaded: the same query gives the same order before and after a reload. (Task 3)
4. JS numbers as parameters: `3` and `3.0` match an `INT` column; an undefined parameter is an error, a null one is SQL `NULL`. (Task 3)
5. A CBT bound to a query that was never defined, a second effect for one event name, `populate` into a table that does not exist: each fails at definition time with a message naming the culprit. (Task 4)

---

## File Structure

BPjs worktree (`C:\Repositories\BPjs-cobp-hook`):

| File | Responsibility |
|------|----------------|
| `src/main/java/il/ac/bgu/cs/bp/bpjs/model/SyncSnapshotHook.java` | The hook interface. |
| `src/main/java/il/ac/bgu/cs/bp/bpjs/model/HookContext.java` | What a hook may do to the snapshot. |
| `src/main/java/il/ac/bgu/cs/bp/bpjs/model/BProgram.java` (modify) | Holds the hook. |
| `src/main/java/il/ac/bgu/cs/bp/bpjs/model/BProgramSyncSnapshot.java` (modify) | Calls the hook; implements `HookContext`. |
| `src/test/java/il/ac/bgu/cs/bp/bpjs/model/SyncSnapshotHookTest.java` | Hook tests. |

COBPjs (`C:\Repositories\COBPjs`), all Java under `src/main/java/il/ac/bgu/cs/bp/bpjs/context/`:

| File | Responsibility |
|------|----------------|
| `SqlText.java` | Splitting statements, first keyword, identifier tokens, `ORDER BY` detection. Pure functions. |
| `NamedParams.java` | Turning `:name` into `?` and listing the parameter paths. |
| `SqlValues.java` | Canonical Java values, their total order, conversion to and from JS values. |
| `ParamSource.java` | One method: resolve a parameter path to a value. |
| `TableImage.java`, `ContextImage.java` | Immutable state values with cached hash. |
| `QueryResult.java`, `Rows.java` | Results of a defined query (by identity) and of an ad-hoc select. |
| `ContextDatabase.java` | The H2 connection: DDL, load, read back, execute, select, dirty tables. |
| `ContextEngine.java` | Definitions, image registry, applying effects, cached results, query changes. |
| `ContextRow.java`, `SeedRow.java`, `ValueRow.java` | What JS sees as a row. |
| `ContextAccess.java` | Finds the context a read should use on the calling thread. |
| `ContextJsProxy.java`, `EffectDbProxy.java` | Java objects called from `context.js` (`ctx_proxy`) and from effect functions (`db`). |
| `ContextHook.java` | The `SyncSnapshotHook` implementation. |
| `ContextStorageStrategy.java` | Rejects b-thread writes to the reserved key. |
| `ContextImageStubber.java` | By-reference serialization of `ContextImage`. |
| `ContextBProgram.java`, `DebugableContextBProgram.java`, `CliRunner.java` | Entry points. |
| `src/main/resources/base.js` | Copied from `master` unchanged. |
| `src/main/resources/context.js` | The `ctx` object and the two dispatcher functions. |

Tests under `src/test/java/il/ac/bgu/cs/bp/bpjs/context/`, one class per task as named in each task, plus `TestSupport.java`. Examples under `src/test/resources/<Example>/`.

---

### Task 1: BPjs `SyncSnapshotHook`

**Files:**
- Create: `C:\Repositories\BPjs-cobp-hook\src\main\java\il\ac\bgu\cs\bp\bpjs\model\SyncSnapshotHook.java`
- Create: `...\model\HookContext.java`
- Modify: `...\model\BProgram.java`, `...\model\BProgramSyncSnapshot.java`, `pom.xml` (version only)
- Test: `...\src\test\java\il\ac\bgu\cs\bp\bpjs\model\SyncSnapshotHookTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces:

```java
package il.ac.bgu.cs.bp.bpjs.model;

public interface SyncSnapshotHook {
    default void beforeStart(HookContext hc) {}
    default void afterEventSelected(BEvent selected, HookContext hc) {}
}

public interface HookContext {
    BProgram getBProgram();
    /** Read-only view of the store, including changes made through this context. */
    java.util.Map<String, Object> getStore();
    void putInStore(String key, Object value);
    void removeFromStore(String key);
    /** Read-only view. */
    java.util.Set<BThreadSyncSnapshot> getBThreadSnapshots();
    void removeBThread(BThreadSyncSnapshot bt);
    /** The global scope the b-threads of this snapshot resolve program-level names in. */
    org.mozilla.javascript.Scriptable getGlobalScope();
}

// on BProgram
public void setSyncSnapshotHook(SyncSnapshotHook aHook);          // null clears
public java.util.Optional<SyncSnapshotHook> getSyncSnapshotHook();
```

- [ ] **Step 1: Create the worktree and check it builds**

```powershell
cd C:\Repositories\BPjs; git worktree add ..\BPjs-cobp-hook -b cobp-sync-snapshot-hook 249-compact-visited-state-store
cd C:\Repositories\BPjs-cobp-hook; mvn -q -DskipTests compile
```

Expected: no output, exit code 0. If the base does not compile on this JDK, stop and report; do not patch unrelated code.

- [ ] **Step 2: Write the failing tests** (JUnit 4, each builds a `StringBProgram`, sets a hook, runs with `BProgramRunner` and an `InMemoryEventLoggingListener` unless stated)

| Test | Program and hook | Assertion |
|------|------------------|-----------|
| `hookIsCalledBeforeStartAndAfterEachSelection` | one b-thread requests `A` then `B`; hook appends `"start"` / the event name to a list | list equals `["start", "A", "B"]` |
| `storeChangeMadeBeforeStartIsSeenByInitialBThreads` | hook `beforeStart` does `hc.putInStore("k", "v0")`; b-thread requests `bp.Event(String(bp.store.get("k")))` | trace is `["v0"]` |
| `storeChangeMadeByHookIsSeenByBThreadResumedInSameStep` | hook on `A` does `hc.putInStore("k", "v1")`; b-thread requests `A`, then requests `bp.Event(String(bp.store.get("k")))` | trace is `["A", "v1"]` |
| `storeChangeMadeByHookIsPartOfNextSnapshot` | as above, plus a second b-thread that waits for `v1` and then requests `bp.Event(String(bp.store.get("k")))` | trace is `["A", "v1", "v1"]` |
| `removedBThreadDoesNotResumeAndItsInterruptHandlerRuns` | b-thread `victim` sets an interrupt handler that calls `flag.set(true)` (`flag` is an `AtomicBoolean` put in the global scope), requests `A`, then requests `victimResumed`; b-thread `other` waits for `A` then requests `done`; hook on `A` removes the snapshot named `victim`; a runner listener records `bthreadRemoved` names | trace is `["A", "done"]`; `flag.get()` is true; recorded names equal `["victim"]` |
| `bthreadRegisteredByHookRunsInSameStep` | top-level `function late(){ bp.sync({request: bp.Event("L")}) }`; b-thread requests `A`; hook on `A` reads `late` from `hc.getGlobalScope()` and calls `hc.getBProgram().registerBThread(new BThreadSyncSnapshot("late", fn, hc.getBProgram()))` | trace is `["A", "L"]` |
| `globalScopeBelongsToTheSnapshotWhenVerifying` | top-level `var g = 0; function bump(){ g++ }`; b-thread requests `[X, Y]` (either), then `bp.ASSERT(g === 1, "g=" + g)`; hook on `X` or `Y` calls `bump` found in `hc.getGlobalScope()`; verified with `DfsBProgramVerifier` | `res.isViolationFound()` is false |
| `noHookMeansNoChange` | b-thread requests `A` then `B`, no hook | trace is `["A", "B"]`; `getSyncSnapshotHook()` is empty |

- [ ] **Step 3: Run them and see them fail**

Run: `mvn test "-Dtest=SyncSnapshotHookTest"`
Expected: compilation failure, `SyncSnapshotHook` not found.

- [ ] **Step 4: Implement**

  - Add the two interfaces and the two `BProgram` methods.
  - In `BProgramSyncSnapshot.start`: before the first `invokeAll`, inside an entered Rhino context, call `beforeStart` with a `HookContext` for `this`.
  - In `BProgramSyncSnapshot.triggerEvent`: inside the existing `try (Context ctxt = BPjs.enterRhinoContext())` block, right after `handleInterrupts(...)` and before the snapshots are split into resuming and sleeping, call `afterEventSelected`.
  - `putInStore` / `removeFromStore`: on first write replace the snapshot's `dataStore` with a private `HashMap` copy (the field stops being `final`), then call `setBaseStore` on every b-thread snapshot. `getDataStore()` must return the changed map, because `StartBThread`, `ResumeBThread` and `createNextSnapshot` read it. The map object the snapshot was constructed with is never mutated.
  - `removeBThread`: remove from `threadSnapshots`, call `bthreadRemoved` on the listeners and run the interrupt handler exactly as `handleInterrupts` does. In `beforeStart` there are no listeners and no handler; just remove.
  - `getGlobalScope`: the root of the parent chain of any b-thread snapshot's scope (as `BProgramIO.globalScopeOf` does); with no b-threads, `bprog.getGlobalScope()`.
  - Exceptions thrown by the hook propagate like exceptions thrown by a b-thread.

- [ ] **Step 5: Run the hook tests and the neighbouring suites**

Run: `mvn test "-Dtest=SyncSnapshotHookTest,BProgramSyncSnapshot*Test,DfsBProgramVerifierTest,BProgramRunnerTest"`
Expected: `BUILD SUCCESS`, 0 failures.

- [ ] **Step 6: Set the version, install, commit**

Set `<version>` in `pom.xml` to `0.15.0-cobp-hook`.

```powershell
mvn -q -DskipTests install
Test-Path "$env:USERPROFILE\.m2\repository\com\github\bthink-bgu\BPjs\0.15.0-cobp-hook\BPjs-0.15.0-cobp-hook.jar"
git add -A; git commit -m "Add SyncSnapshotHook: a hook before start and after event selection"
```

Expected: `True`.

---

### Task 2: COBPjs scaffold and SQL text utilities

**Files:**
- Create (from `master`, then edit): `pom.xml`, `.gitignore`, `LICENSE`, `src/main/resources/base.js`
- Create: `SqlText.java`, `NamedParams.java`
- Test: `SqlTextTest.java`, `NamedParamsTest.java`

**Interfaces:**
- Consumes: the BPjs jar installed by Task 1.
- Produces:

```java
final class SqlText {
    static List<String> splitStatements(String sql);   // on ';' outside literals and comments; trimmed; empties dropped
    static String firstKeyword(String statement);      // upper case, comments skipped; "" if none
    static Set<String> identifiers(String sql);        // lower case identifier tokens outside string literals and comments
    static boolean hasOrderBy(String sql);              // tokens ORDER then BY anywhere outside literals and comments
}

final class NamedParams {
    static NamedParams parse(String statement);
    String jdbcSql();          // every parameter replaced by ?
    List<String> paths();      // in order of appearance, e.g. ["dst", "from.row"]
}
```

A parameter is `:` followed by a letter or `_`, then letters, digits, `_`, and `.`-separated further segments. String literals are `'...'` with `''` as an escaped quote; quoted identifiers are `"..."`; comments are `-- ...` to end of line and `/* ... */`.

- [ ] **Step 1: Bring the scaffold from `master`**

```powershell
cd C:\Repositories\COBPjs
git show master:pom.xml | Set-Content -Encoding utf8 pom.xml
git show master:.gitignore | Set-Content -Encoding utf8 .gitignore
git show master:LICENSE | Set-Content -Encoding utf8 LICENSE
New-Item -ItemType Directory -Force src\main\resources | Out-Null
git show master:src/main/resources/base.js | Set-Content -Encoding utf8 src\main\resources\base.js
New-Item -ItemType Directory -Force .github\workflows | Out-Null
git show master:.github/workflows/create-release.yml | Set-Content -Encoding utf8 .github\workflows\create-release.yml
git show master:.github/workflows/jitpack.yml | Set-Content -Encoding utf8 .github\workflows\jitpack.yml
```

The workflows are copied unchanged. They cannot build this branch until the BPjs hook is released; Task 11 says so in the README.

Then in `pom.xml`: project version `0.7.0`; BPjs dependency version `0.15.0-cobp-hook`; add `com.h2database:h2:2.2.224`; keep the JUnit dependencies, plugins and the `uber-jar` profile as they are.

- [ ] **Step 2: Write the failing tests**

`SqlTextTest`:

```java
assertEquals(List.of("DELETE FROM a", "UPDATE b SET x = ';'"),
    SqlText.splitStatements("DELETE FROM a;\n UPDATE b SET x = ';' ; "));
assertEquals(List.of("SELECT 1 -- a;b\n FROM t"), SqlText.splitStatements("SELECT 1 -- a;b\n FROM t"));
assertEquals("UPDATE", SqlText.firstKeyword("  /* c */ update t set a=1"));
assertEquals("", SqlText.firstKeyword("   "));
assertEquals(Set.of("select", "p", "id", "from", "piece", "where", "kind"),
    SqlText.identifiers("SELECT p.id FROM Piece p WHERE kind = 'Pawn of room'"));
assertTrue(SqlText.hasOrderBy("select * from t order  by a"));
assertFalse(SqlText.hasOrderBy("select 'order by' from t"));
```

`NamedParamsTest`:

```java
NamedParams p = NamedParams.parse("UPDATE piece SET cell = :dst WHERE cell = :src AND r = :from.row");
assertEquals("UPDATE piece SET cell = ? WHERE cell = ? AND r = ?", p.jdbcSql());
assertEquals(List.of("dst", "src", "from.row"), p.paths());

// Review Focus 1: colons that are not parameters
NamedParams q = NamedParams.parse("SELECT ':x', a::VARCHAR, \"b:c\" FROM t -- :y\n WHERE t = '10:30' AND k = :k /* :z */");
assertEquals(List.of("k"), q.paths());
assertEquals("SELECT ':x', a::VARCHAR, \"b:c\" FROM t -- :y\n WHERE t = '10:30' AND k = ? /* :z */", q.jdbcSql());

assertEquals(List.of("a", "a"), NamedParams.parse("x = :a OR y = :a").paths());
```

- [ ] **Step 3: Run and see them fail** — `mvn test "-Dtest=SqlTextTest,NamedParamsTest"`; expected: compilation failure.

- [ ] **Step 4: Implement `SqlText` and `NamedParams`** with one shared character scanner that knows the four lexical states (code, string literal, quoted identifier, comment).

- [ ] **Step 5: Run and see them pass** — same command; expected `BUILD SUCCESS`.

- [ ] **Step 6: Commit**

```powershell
git add pom.xml .gitignore LICENSE .github src; git commit -m "Scaffold the sql-context branch; add SQL text utilities"
```

---

### Task 3: Values, images and the database

**Files:**
- Create: `SqlValues.java`, `ParamSource.java`, `TableImage.java`, `ContextImage.java`, `Rows.java`, `ContextDatabase.java`
- Test: `SqlValuesTest.java`, `ContextImageTest.java`, `ContextDatabaseTest.java`

**Interfaces:**
- Consumes: `SqlText`, `NamedParams` (Task 2).
- Produces:

```java
final class SqlValues {
    /** JDBC value to canonical value: null, Boolean, String, Long (all integer types),
        Double (REAL/FLOAT/DOUBLE), BigDecimal (DECIMAL/NUMERIC, stripTrailingZeros).
        Anything else: IllegalArgumentException naming the type. */
    static Object canonical(Object jdbcValue);
    /** Total order: null first, then Boolean, numbers (by numeric value), String. */
    static final Comparator<Object> ORDER;
    static final Comparator<Object[]> ROW_ORDER;   // lexicographic by ORDER
    /** Canonical value to a Rhino value: Long that fits an int -> Integer, other numbers -> Double. */
    static Object toJs(Object canonical);
    /** Rhino value to a JDBC parameter: CharSequence -> String, integral-valued Number -> Long,
        other Number -> Double, Boolean, null. Undefined -> IllegalArgumentException. */
    static Object fromJs(Object jsValue);
}

@FunctionalInterface interface ParamSource {
    /** @throws IllegalArgumentException if the path cannot be resolved. */
    Object resolve(String path);
    static final ParamSource NONE = path -> { throw new IllegalArgumentException("no parameters given, but SQL uses :" + path); };
}

final class TableImage implements Serializable {
    TableImage(String name, List<String> columns, List<Object[]> rowsInCanonicalOrder);
    String name(); List<String> columns(); List<Object[]> rows();   // unmodifiable
    // equals/hashCode by name, columns, rows (deep); hash cached
}

final class ContextImage implements Serializable {
    ContextImage(Collection<TableImage> tables);
    SortedMap<String, TableImage> tables();            // key: table name, lower case
    /** A new image where the given tables replace those of the same name. */
    ContextImage with(Collection<TableImage> replaced);
    /** Names of tables whose TableImage object differs (by identity) from other's. */
    Set<String> tablesDifferingFrom(ContextImage other);
    // equals/hashCode by tables; hash cached. Transient, not part of equality:
    // a results cache and a back-reference to the engine (used from Task 4).
}

final class Rows { List<String> columns(); List<Object[]> rows(); }

final class ContextDatabase implements AutoCloseable {
    ContextDatabase();                                   // opens a private H2 in-memory database
    void executeDdl(String sql);                         // one or more statements
    Set<String> tableNames();                            // base tables, lower case
    Set<String> viewNames();                             // lower case
    void insertRows(String table, List<Map<String, Object>> rows);  // table name case-insensitive; values already fromJs'd
    int execute(String oneStatement, ParamSource params);   // DML; marks dirty tables
    Rows select(String oneStatement, ParamSource params);   // values canonical
    Set<String> drainDirtyTables();                      // returns and clears
    void commit(); void rollback();
    TableImage readTable(String table);
    ContextImage readAll();
    /** Makes the database content equal to target. Tables whose TableImage is the same object
        as in loaded are skipped. loaded may be null (reload everything). Leaves nothing dirty. */
    void load(ContextImage target, ContextImage loaded);
    void close();
}
```

Decisions:
- JDBC URL: `jdbc:h2:mem:cobp_<random UUID without dashes>;DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE`. One connection, auto-commit off.
- Every table must have a primary key (owner's decision). `executeDdl` checks all base tables after running its statements and throws `IllegalArgumentException` naming a table that has none.
- `readTable` reads `SELECT * FROM t` and sorts in Java with `SqlValues.ROW_ORDER` over the primary-key columns. It never relies on SQL `ORDER BY`.
- Dirty tables after `execute`: by `SqlText.firstKeyword`: `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `TRUNCATE` mark the target table **plus every table that has a foreign key to it, transitively** (computed once from `INFORMATION_SCHEMA` after DDL). Any other keyword, or a target that cannot be read from the text, marks all tables.
- `load` wraps its work in `SET REFERENTIAL_INTEGRITY FALSE` / `TRUE`, deletes and re-inserts each differing table in one batch, and commits.
- `select`: if `SqlText.hasOrderBy(sql)` is false, the returned rows are sorted with `ROW_ORDER` over all columns.

- [ ] **Step 1: Write the failing tests**

`SqlValuesTest`:

```java
assertEquals(3L, SqlValues.canonical(Integer.valueOf(3)));
assertEquals(new BigDecimal("1.5"), SqlValues.canonical(new BigDecimal("1.50")));
assertThrows(IllegalArgumentException.class, () -> SqlValues.canonical(new java.sql.Date(0)));
assertEquals(Integer.valueOf(3), SqlValues.toJs(3L));
assertEquals(Double.valueOf(5e12), SqlValues.toJs(5_000_000_000_000L));
assertEquals(3L, SqlValues.fromJs(Double.valueOf(3.0)));          // Review Focus 4
assertEquals(2.5, SqlValues.fromJs(Double.valueOf(2.5)));
assertNull(SqlValues.fromJs(null));
assertThrows(IllegalArgumentException.class, () -> SqlValues.fromJs(org.mozilla.javascript.Undefined.instance));
assertTrue(SqlValues.ORDER.compare(null, false) < 0);
assertTrue(SqlValues.ORDER.compare(2L, 2.5) < 0);
assertTrue(SqlValues.ORDER.compare(10L, "1") < 0);
```

`ContextImageTest`:

```java
TableImage a1 = new TableImage("a", List.of("id"), List.of(new Object[]{1L}));
TableImage a2 = new TableImage("a", List.of("id"), List.of(new Object[]{1L}));
TableImage b  = new TableImage("b", List.of("id"), List.of());
assertEquals(a1, a2); assertEquals(a1.hashCode(), a2.hashCode());
ContextImage i1 = new ContextImage(List.of(a1, b));
ContextImage i2 = i1.with(List.of(new TableImage("a", List.of("id"), List.of(new Object[]{2L}))));
assertEquals(Set.of("a"), i2.tablesDifferingFrom(i1));
assertSame(b, i2.tables().get("b"));
assertNotEquals(i1, i2);
assertEquals(i1, new ContextImage(List.of(a2, b)));
// survives Java serialization by value
assertEquals(i2, roundTrip(i2));
```

`ContextDatabaseTest` (each test opens and closes its own database):

| Test | Setup | Assertion |
|------|-------|-----------|
| `readTableIsSortedByPrimaryKey` | `CREATE TABLE piece(id VARCHAR PRIMARY KEY, cell VARCHAR)`; insert `p2`, then `p1` | rows are `p1`, `p2` |
| `populateMatchesTableNameIgnoringCase` (RF 2) | same table; `insertRows("Piece", ...)` | one row read back; `tableNames()` is `{"piece"}` |
| `columnLabelsKeepTheirCase` (RF 2) | `select("SELECT id AS playerId FROM piece", NONE)` | `columns()` is `["playerId"]` |
| `integerParametersMatchIntColumns` (RF 4) | `CREATE TABLE r(id INT PRIMARY KEY)`; insert 3; `select("SELECT id FROM r WHERE id = :x", p -> SqlValues.fromJs(3.0))` | one row, value `3L` |
| `nullParameterIsSqlNull` (RF 4) | `select("SELECT id FROM r WHERE id = :x", p -> null)` | no rows, no error |
| `unresolvedParameterIsAnError` | `ParamSource.NONE` with `:x` in the SQL | `IllegalArgumentException` whose message contains `:x` |
| `executeMarksTargetTableDirty` | two tables `a`, `b`; `execute("UPDATE a SET v = 1", NONE)` | `drainDirtyTables()` is `{"a"}`, then `{}` |
| `tableWithoutPrimaryKeyIsRejected` | `executeDdl("CREATE TABLE tag(room VARCHAR, label VARCHAR)")` | `IllegalArgumentException` whose message contains `tag`; a table with `PRIMARY KEY(room, label)` is accepted |
| `cascadingForeignKeyMarksReferencingTables` | `child(id INT PRIMARY KEY, parent INT REFERENCES parent(id) ON DELETE CASCADE)`; `execute("DELETE FROM parent", NONE)` | dirty is `{"parent", "child"}` |
| `unknownStatementMarksEverything` | `execute("CALL 1", NONE)` or any non-DML that H2 accepts | dirty equals `tableNames()` |
| `rollbackRestoresContent` | `execute` a delete, `rollback()` | `readTable` equals the image read before |
| `loadReloadsOnlyDifferingTables` | image `i1 = readAll()`; change table `a`, commit, `i2 = readAll()`; `load(i1, i2)` | `readAll()` equals `i1`; `drainDirtyTables()` is empty |
| `rowOrderDoesNotDependOnLoadHistory` (RF 3) | insert rows in the order 3,1,2; `before = select("SELECT * FROM a", NONE)`; `load(image, null)`; `after = select(...)` | row lists equal, in the order 1,2,3 |
| `unsupportedColumnTypeIsReported` | table with a `DATE` column, one row; `readTable` | `IllegalArgumentException` naming the column type |

- [ ] **Step 2: Run and see them fail** — `mvn test "-Dtest=SqlValuesTest,ContextImageTest,ContextDatabaseTest"`; expected: compilation failure.

- [ ] **Step 3: Implement** the six classes as specified above.

- [ ] **Step 4: Run and see them pass** — same command; `BUILD SUCCESS`.

- [ ] **Step 5: Commit** — `git add src; git commit -m "Add context images and the H2 working database"`

---

### Task 4: The engine

**Files:**
- Create: `QueryResult.java`, `ContextEngine.java`
- Test: `ContextEngineTest.java`

**Interfaces:**
- Consumes: everything from Task 3.
- Produces:

```java
final class QueryResult {
    List<String> columns(); List<String> keyColumns();
    List<List<Object>> identities();          // sorted with SqlValues.ROW_ORDER
    boolean contains(List<Object> identity);
    Object[] row(List<Object> identity);       // null if absent
}

public final class ContextEngine implements AutoCloseable {
    public ContextEngine();

    // --- definitions; each throws IllegalStateException("... must be called from top-level program code") after start()
    void schema(String sql);
    void populate(String table, List<Map<String, Object>> rows);
    void exec(String sql, ParamSource params);
    void defineQuery(String name, String sql);
    void defineEffect(String eventName, String sqlOrNullForJsFunction);
    void defineCbt(String name, String queryName, boolean endWithContext);

    static final class CbtDef { String name; String query; boolean endWithContext; }
    static final class QueryChange { String query; List<List<Object>> added; List<List<Object>> removed; }
    @FunctionalInterface interface EffectBody { void run(EffectSession session); }
    interface EffectSession {              // valid only while the effect runs
        Rows query(String sql, ParamSource params);
        int exec(String sql, ParamSource params);
    }

    /** Freezes the definitions and returns the canonical initial image. Idempotent. */
    ContextImage start();
    boolean isStarted();
    boolean hasEffect(String eventName);
    boolean isQuery(String name);
    Collection<CbtDef> cbts();
    Collection<CbtDef> cbtsOf(String queryName);

    /** Applies the effect of eventName. For a SQL effect, statements get eventData as parameters.
        For a JS-function effect, jsBody is run with a session. Returns image itself when nothing changed. */
    ContextImage applyEffect(ContextImage image, String eventName, ParamSource eventData, EffectBody jsBody);
    /** Results of a defined query for an image; cached on the image. */
    QueryResult results(ContextImage image, String queryName);
    /** Ad-hoc read against an image. Rejects anything that is not a single read statement. */
    Rows select(ContextImage image, String sql, ParamSource params);
    /** For every query that has a CBT and reads a table that differs between the two images. */
    List<QueryChange> changes(ContextImage before, ContextImage after);

    // --- registry
    /** The canonical instance equal to image (registering it if new), attached to this engine. */
    ContextImage adopt(ContextImage image);
    long idOf(ContextImage canonicalImage);
    ContextImage byId(long id);

    void setPortableSnapshots(boolean portable);
    boolean isPortableSnapshots();
    void close();
}
```

Decisions:
- One `ReentrantLock` guards every method that touches the database.
- The engine remembers the image the database holds (`loaded`) and calls `ContextDatabase.load(image, loaded)` before `applyEffect`, before computing uncached `results`, and before `select`.
- `applyEffect`: load; run; on any exception `rollback()` and rethrow as `BPjsRuntimeException("Effect of event '<name>' failed: <cause message>", cause)`; otherwise `commit()`, read back the drained dirty tables, and for each one that `equals` the old `TableImage` keep the **old object**. If no table object changed, return `image`. Otherwise return `adopt(image.with(changed))`.
- After `applyEffect`, cached results of the old image are copied to the new image for every query none of whose tables differ.
- A query's tables: the base-table names found in `SqlText.identifiers(sql)`. If the SQL mentions any name in `ContextDatabase.viewNames()`, the query is taken to read all tables.
- Identity (A5): at `start()` each named query is prepared once and its JDBC `ResultSetMetaData` is read: for every result column its label, its source table and its source column (`getTableName`, `getColumnName`). This task adds to `ContextDatabase`: `List<ResultColumn> describe(String selectSql)` (`ResultColumn` has `label`, `table` lower case or null, `column`) and `List<String> primaryKey(String table)`. The identity columns are the result columns, in result order, whose source column is a primary-key column of their source table. Errors, each a `BPjsRuntimeException` naming the query: a source table one of whose primary-key columns is not in the result (name the table and the column); no identity column at all; two result columns with the same label; a SQL error; and, whenever results are computed, two rows with the same identity. The first test of this task must confirm that H2 reports source tables for plain columns, for both sides of a self-join with aliases, and for `SELECT *`; if it does not, stop and report BLOCKED.
- `select` accepts a statement only if `SqlText.splitStatements` gives exactly one statement and its first keyword is `SELECT`, `WITH`, `VALUES` or `TABLE`. It always ends with `rollback()`.
- `changes` requires the results of `before` for CBT-bound queries; `applyEffect` computes any that are missing from the old image **before** running the effect.

- [ ] **Step 1: Write the failing tests** (each builds an engine with schema `CREATE TABLE piece(id VARCHAR PRIMARY KEY, kind VARCHAR, color VARCHAR, cell VARCHAR)` unless stated, two white pawns `p1@a2`, `p2@b2` and a black king `k@e8`)

| Test | Action | Assertion |
|------|--------|-----------|
| `startReturnsTheInitialImage` | `start()` twice | same object both times; table `piece` has 3 rows |
| `definitionsAfterStartAreRejected` | `start()`, then each of the six definition calls | `IllegalStateException`, message contains `top-level` |
| `sqlEffectUsesEventDataAsParameters` | effect `Move`: `UPDATE piece SET cell = :dst WHERE cell = :src`; apply with `src=a2, dst=a3` | new image differs; `p1`'s cell is `a3` |
| `multiStatementEffectIsOneTransaction` | effect `Bad`: `DELETE FROM piece; UPDATE nosuch SET x = 1`; apply | `BPjsRuntimeException` containing `Bad`; afterwards `results(image, q)` still has 3 rows and `applyEffect` of `Move` on the same image works |
| `effectThatChangesNothingReturnsTheSameImage` | `Move` with `src=zz` | `assertSame(image, result)` |
| `equalContextsAreTheSameObject` | `Move a2->a3`, then `Move a3->a2` | `assertSame(initial, twiceMoved)` |
| `jsBodyEffectRunsWithASession` | `defineEffect("Promote", null)`; body does `session.exec("UPDATE piece SET kind='Queen' WHERE id = :id", p -> "p1")` | `p1`'s kind is `Queen` |
| `sessionIsInvalidAfterTheEffect` | keep the session, call it after `applyEffect` returns | `IllegalStateException` |
| `identityIsThePrimaryKeyOfTheSourceTable` | query `WhitePawn`: `SELECT * FROM piece WHERE kind='Pawn' AND color='white'` | `identities()` is `[["p1"], ["p2"]]`; `keyColumns()` is `["id"]` |
| `joinIdentityHasTheKeyOfEachSide` | query `Pair`: `SELECT a.id AS attacker, k.id AS king, a.cell AS cell FROM piece a JOIN piece k ON a.color <> k.color WHERE k.kind='King'` | `keyColumns()` is `["attacker", "king"]`; 2 identities, each of size 2 |
| `compositePrimaryKeyIsTheIdentity` | table `seat(room VARCHAR, n INT, PRIMARY KEY(room, n))` with 2 rows; query `SELECT * FROM seat` | `keyColumns()` is `["room", "n"]` |
| `computedColumnsAreAllowedNextToTheKey` | query `SELECT id, UPPER(kind) AS k FROM piece` | accepted; `keyColumns()` is `["id"]` |
| `missingPrimaryKeyColumnIsRejected` (A5) | query `NoKey`: `SELECT kind, color FROM piece`; and on `seat`: `SELECT room FROM seat` | each: `BPjsRuntimeException` at `start()`; message contains the query name, the table name and the missing column (`id` / `n`) |
| `queryWithoutTableColumnsIsRejected` (A5) | query `Count`: `SELECT COUNT(*) AS n FROM piece` | `BPjsRuntimeException` at `start()`, naming `Count` |
| `duplicateColumnLabelIsRejected` | query `Dup`: `SELECT * FROM piece a JOIN piece k ON a.color <> k.color` | `BPjsRuntimeException` at `start()`, naming `Dup` and the label `id` |
| `duplicateIdentityIsAnError` | add a black pawn; query `OneSide`: `SELECT a.id AS attacker FROM piece a JOIN piece k ON a.color <> k.color` | `BPjsRuntimeException` at `start()`, naming `OneSide` |
| `changesReportAddedAndRemoved` | CBT on `WhitePawn`; effect `Capture`: `DELETE FROM piece WHERE id = :id`; apply with `p1` | one `QueryChange` for `WhitePawn`, `removed == [["p1"]]`, `added` empty |
| `joinChangesWhenEitherSideChanges` | CBT on `Pair`; delete `k` | `removed` has 2 identities |
| `queriesOnUnchangedTablesAreNotReported` | second table `room`, CBT on `SELECT * FROM room`; apply `Capture` | no `QueryChange` for it; its cached `QueryResult` object is the same on both images |
| `queryWithoutCbtIsNotReported` | query defined, no CBT | `changes` is empty |
| `selectIsReadOnly` | `select(image, "DELETE FROM piece", NONE)` and `select(image, "SELECT 1; DELETE FROM piece", NONE)` | both `BPjsRuntimeException`; content unchanged |
| `selectSeesTheRequestedImage` | images `i0`, `i1` after a move; `select(i0, ...)`, `select(i1, ...)`, `select(i0, ...)` | each sees its own image |
| `definitionErrorsNameTheCulprit` (RF 5) | `defineCbt("x", "NoSuchQuery", true)`; second `defineEffect("Move", ...)`; `populate("nosuch", ...)`; second `defineQuery` with a used name | each throws; message contains `NoSuchQuery` / `Move` / `nosuch` / the query name |
| `adoptReturnsTheCanonicalInstance` | serialize and deserialize an image by value, `adopt` it | same object as the original; `byId(idOf(x)) == x` |

- [ ] **Step 2: Run and see them fail** — `mvn test "-Dtest=ContextEngineTest"`; compilation failure.
- [ ] **Step 3: Implement `QueryResult` and `ContextEngine`.**
- [ ] **Step 4: Run and see them pass.**
- [ ] **Step 5: Commit** — `git commit -m "Add the context engine"` (after `git add src`).

---

### Task 5: Attaching to BPjs: definitions, effects, reads

**Files:**
- Create: `ContextRow.java`, `ValueRow.java`, `ContextAccess.java`, `ContextJsProxy.java`, `EffectDbProxy.java`, `ContextHook.java`, `ContextStorageStrategy.java`, `ContextBProgram.java`, `src/main/resources/context.js`
- Test: `TestSupport.java`, `EffectsAndReadsTest.java`

**Interfaces:**
- Consumes: `ContextEngine` (Task 4), `SyncSnapshotHook` / `HookContext` (Task 1).
- Produces:

```java
public class ContextBProgram extends ResourceBProgram implements AutoCloseable {
    public static final String STORE_KEY = "COBP.context";
    public ContextBProgram(String aResourceName);
    public ContextBProgram(String... resourceNames);
    public ContextBProgram(Collection<String> someResourceNames);
    public ContextBProgram(Collection<String> someResourceNames, String aName);
    /** Attaches the context layer to any b-program that has not been set up yet. */
    public static ContextEngine install(BProgram bprog, boolean addLibrarySources);
    public ContextEngine getEngine();
    @Override public void close();
}

abstract class ContextRow implements org.mozilla.javascript.Scriptable, java.io.Serializable { /* put() and delete() throw */ }
final class ValueRow extends ContextRow { ValueRow(String[] columns, Object[] canonicalValues); }

final class ContextAccess {
    /** The image in the store of the b-thread running on this thread. With no b-thread on this
        thread: BPjsRuntimeException("The context can be read only from a b-thread or an effect"). */
    static ContextImage currentImage();
    /** The session of the effect running on this thread, or null. */
    static ContextEngine.EffectSession currentEffectSession();
    /** Whether currentImage() or currentEffectSession() would give something. */
    static boolean canRead();
}

/** In the global scope as ctx_proxy. One per b-program; holds that program's engine. */
public final class ContextJsProxy {
    public void schema(String sql);
    public void populate(String table, Object jsArrayOfObjects);
    public void exec(String sql, Object jsParamsOrNull);
    public void defineQuery(String name, String sql);
    public void defineEffect(String eventName, String sqlOrNull);
    public Object runQuery(String nameOrSql, Object jsParamsOrNull);   // a JS array of ContextRow
}

/** Passed to effect functions as db. */
public final class EffectDbProxy {
    public Object query(String sql, Object jsParamsOrNull);   // a JS array of ValueRow
    public int exec(String sql, Object jsParamsOrNull);
}
```

`TestSupport` (test code):

```java
static BProgram program(String... jsSources);                  // StringBProgram of the joined sources + install(bprog, true)
static List<String> run(BProgram bprog);                       // names of selected events, in order
static List<BEvent> runEvents(BProgram bprog);
static VerificationResult verify(BProgram bprog);              // DfsBProgramVerifier, default inspections
static final class SnapshotRecorder extends SimpleEventSelectionStrategy {   // records every snapshot passed to select()
    List<BProgramSyncSnapshot> snapshots();
}
```

`context.js` defines, in the global scope:

| Name | Behaviour |
|------|-----------|
| `ctx.schema(sql)`, `ctx.populate(table, rows)`, `ctx.exec(sql, params)` | delegate to `ctx_proxy` |
| `ctx.query(name, sql)` | `ctx_proxy.defineQuery(name, sql)`. A third argument throws an `Error` saying that a query's identity is the primary keys it selects and that there is no `key` option |
| `ctx.effect(eventName, sqlOrFunction)` | a string goes to `ctx_proxy.defineEffect(eventName, sql)`; a function calls `ctx_proxy.defineEffect(eventName, null)` first, then is kept in a registry object owned by `ctx` |
| `ctx.bthread(name, queryName, fn, options)` | Task 6 |
| `ctx.runQuery(nameOrSql, params)` | `ctx_proxy.runQuery(nameOrSql, params)`; returns a JS array of rows |
| `ctx.isActive(seed)` | Task 6 |
| `__cobp_effect__(eventName, db, event)` | calls the registered function with `(db, event)` |
| `db` | a global whose `query` and `exec` throw `Error("db is available only inside an effect function")` |

`ctx` is frozen. The first argument type of every call is checked and a wrong type throws an `Error` naming the call.

Decisions:
- `install`: creates the engine, gives it to the hook and the proxy it creates, and keeps a weak `BProgram -> ContextEngine` map so that `ContextBProgram.engineOf(BProgram)` (package-private, returns null if none) can find it later. It sets the `ContextHook`, sets `ContextStorageStrategy`, puts the `ContextJsProxy` in the global scope as `ctx_proxy`. With `addLibrarySources`, it prepends `base.js` and `context.js` with `prependSource` (in that order). The resource-based constructors list `base.js` and `context.js` before the user's resources and call `install(this, false)`.
- `ContextBProgram.setStorageModificationStrategy` rejects any other strategy, as today.
- `ContextHook.beforeStart`: `image = engine.start()`, `hc.putInStore(STORE_KEY, image)`.
- `ContextHook.afterEventSelected`: read the image from `hc.getStore()` and `adopt` it (put it back if `adopt` returned a different object); if `!engine.hasEffect(e.getName())` return; build the `ParamSource` from `e.getData()`; apply; if the result is a different object, `hc.putInStore`.
- `ParamSource` from event data: a `Scriptable` resolves the dotted path property by property with `ScriptableObject.getProperty`; any other value resolves only the path `data`. A missing property is an error. Every value passes through `SqlValues.fromJs`.
- JS-function effects are called through `__cobp_effect__`, looked up in `hc.getGlobalScope()`, with an `EffectDbProxy` and the `BEvent`. The effect session is exposed to `ContextAccess` in a thread-local for the duration of the call.
- `ctx_proxy.runQuery`: inside an effect, a defined query's SQL or the given SQL runs on the session. In a b-thread, a defined query name returns `engine.results(image, name)` as `ValueRow`s in identity order; anything else goes to `engine.select(image, sql, params)`. `params` may be a JS object, a row, or absent.
- The image visible to a b-thread is read through `BProgramJsProxy.getCurrentChanges().get(STORE_KEY)`.
- `ContextStorageStrategy.incomingModifications` throws `BPjsRuntimeException("B-threads may not write the store key COBP.context")` when the updates contain the key; otherwise passes through. `resolve` returns the conflict.
- `ValueRow`: `get` returns `SqlValues.toJs(value)` or `NOT_FOUND`; `getIds` returns the columns; `put` and `delete` throw a JS `TypeError` with the message `Context rows are read-only (column '<name>'). Change the context by requesting an event that has an effect.`; `equals`/`hashCode` by columns and values; `toString` is `{col: value, ...}`. It must not extend `ScriptableObject` or implement `Map`, `List` or `Set`.

- [ ] **Step 1: Write the failing tests** in `EffectsAndReadsTest`. Common `dal`:

```js
ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, occupied BOOLEAN)`)
ctx.populate('room', [{id: 'r1', occupied: false}, {id: 'r2', occupied: false}])
ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)
ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)
```

| Test (spec test no.) | Behaviour JS added to `dal` | Assertion |
|------|------|-----------|
| `bthreadSeesNewContextWhenSyncReturns` (1) | b-thread: `sync({request: Event('enter', {room: 'r1'})}); sync({request: Event('n=' + ctx.runQuery('Occupied').length)})` | trace `["enter", "n=1"]` |
| `sleepingBThreadsAreNotResumed` (2) | plus b-thread `sleeper`: `sync({waitFor: Event('never')})`; run with `SnapshotRecorder` | the `BThreadSyncSnapshot` named `sleeper` is the same object in every recorded snapshot |
| `eventWithoutEffectKeepsTheSameImage` (3) | b-thread requests `a` then `b` (no effects) | `getDataStore().get("COBP.context")` is the same object in all recorded snapshots |
| `functionEffectGetsDbAndEvent` | `ctx.effect('leaveAll', function (db, e) { const rs = db.query('SELECT id FROM room WHERE occupied'); for (let i = 0; i < rs.length; i++) db.exec('UPDATE room SET occupied = FALSE WHERE id = :id', rs[i]) })`; b-thread: enter r1, enter r2, leaveAll, then `n=` event | trace ends with `"n=0"` |
| `adHocSelectWithParameters` | b-thread: after entering r1, `Event('got=' + ctx.runQuery('SELECT id FROM room WHERE occupied = :o', {o: true})[0].id)` | trace contains `"got=r1"` |
| `primitiveEventDataIsTheDataParameter` | `ctx.effect('enterId', 'UPDATE room SET occupied = TRUE WHERE id = :data')`; request `Event('enterId', 'r2')` | then `n=1` |
| `regularBThreadKeepsItsOwnStoreKeys` (9) | b-thread: `bp.store.put('mine', 7); sync({request: Event('enter', {room: 'r1'})}); sync({request: Event('mine=' + bp.store.get('mine'))})` | trace `["enter", "mine=7"]` |
| `missingParameterFailsAndLeavesContextUnchanged` (10) | request `Event('enter', {})`; verify | `res.isViolationFound()`; violation message contains `room` |
| `sqlErrorInEffectIsAViolation` (10) | `ctx.effect('bad', 'UPDATE nosuch SET x = 1')`, request `bad`; verify | violation found, message contains `bad` |
| `writingARowThrows` (10) | b-thread: `const r = ctx.runQuery('SELECT * FROM room')[0]; try { r.occupied = true } catch (e) { sync({request: Event('threw')}) }` | trace `["threw"]` |
| `dbIsNotAvailableInBThreads` (10) | b-thread: `try { db.exec('DELETE FROM room') } catch (e) { sync({request: Event('threw')}) }` | trace `["threw"]` |
| `definitionsInsideBThreadsThrow` (10) | b-thread tries `ctx.schema(...)`, `ctx.query('x', 'SELECT 1')`, `ctx.effect('e', 'SELECT 1')` each in its own try/catch, requesting `t1`, `t2`, `t3` | trace `["t1", "t2", "t3"]` |
| `nonReadInRunQueryThrows` (10) | b-thread: `try { ctx.runQuery('DELETE FROM room') } catch (e) { sync({request: Event('threw')}) }` | trace `["threw"]` |
| `writingTheReservedKeyIsAViolation` (10) | b-thread: `bp.store.put('COBP.context', 1); sync({request: Event('x')})`; verify | violation found |
| `readingOutsideBThreadOrEffectFails` | top-level `ctx.runQuery('Occupied')` in the program | `BPjsRuntimeException` (or a wrapper of it) when the program is set up, message contains `b-thread or an effect` |

- [ ] **Step 2: Run and see them fail** — `mvn test "-Dtest=EffectsAndReadsTest"`.
- [ ] **Step 3: Implement** the files listed, following the decisions above.
- [ ] **Step 4: Run and see them pass.**
- [ ] **Step 5: Commit** — `git commit -m "Attach the context engine to BPjs: effects and reads"`.

---

### Task 6: Contextual b-threads

**Files:**
- Create: `SeedRow.java`
- Modify: `ContextHook.java`, `ContextJsProxy.java`, `src/main/resources/context.js`
- Test: `LiveCopiesTest.java`

**Interfaces:**
- Consumes: Task 5.
- Produces:

```java
final class SeedRow extends ContextRow {
    SeedRow(String queryName, String[] keyColumns, Object[] keyValues);
    String queryName(); List<Object> identity();
}
// ContextJsProxy
void defineCbt(String name, String queryName, boolean endWithContext);
boolean isActive(Object seed);
Object freeze(Object seedOrRow);   // a ValueRow
// ContextHook (package-private helper)
static String liveCopyName(String cbtName, List<Object> identity);
```

`context.js` additions: `ctx.bthread(name, queryName, fn, options)` calls `ctx_proxy.defineCbt(name, queryName, !(options && options.endWithContext === false))` and keeps `fn` in a registry owned by `ctx`; `ctx.isActive(seed)`; `ctx.freeze(seedOrRow)`; and the dispatcher `__cobp_spawn__(liveCopyName, cbtName, seed)`, which calls `bthread(liveCopyName, function () { fn(seed) })` with the registered function.

Decisions:
- `beforeStart`, after storing the image: for every CBT and every identity of its query's results (in identity order), spawn.
- `afterEventSelected`, after storing a changed image: for each `QueryChange` and each CBT of that query: if `endWithContext`, remove every b-thread snapshot whose name is the live-copy name of a removed identity (none found is not an error); then spawn for each added identity.
- Spawning calls `__cobp_spawn__` found in `hc.getGlobalScope()`. The Java side never holds a JS function.
- `SeedRow.get`: a key column is answered from the stored key. Any other column is read from `engine.results(ContextAccess.currentImage(), queryName).row(identity)`; if the identity is absent it throws a JS error `The result [<identity>] of query '<name>' is no longer in the context`. Unknown column: `NOT_FOUND`.
- `SeedRow.getIds`: all the query's columns when a context is readable on the calling thread, the key columns otherwise (BPjs compares and prints snapshots on threads that have no b-thread).
- `SeedRow.equals`/`hashCode`: query name and identity. `toString`: `<query>[<identity>]`. Serializable fields: query name, key columns, key values only.
- `freeze`: a `SeedRow` gives a new `ValueRow` with all the query's columns and the values of its result in the context visible to the caller; if the identity is absent it throws the same "no longer in the context" error. A `ValueRow` is returned as it is. Anything else throws an error naming `ctx.freeze`.
- A2 applies: no check for an existing live copy before spawning.

- [ ] **Step 1: Write the failing tests** in `LiveCopiesTest`. Common `dal`:

```js
ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, kind VARCHAR, occupied BOOLEAN)`)
ctx.populate('room', [{id: 'r1', kind: 'office', occupied: true}, {id: 'r2', kind: 'kitchen', occupied: false}])
ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)
ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)
ctx.effect('leave', `UPDATE room SET occupied = FALSE WHERE id = :room`)
ctx.effect('rename', `UPDATE room SET kind = :kind WHERE id = :room`)
```

| Test (spec test no.) | Behaviour JS | Assertion |
|------|------|-----------|
| `liveCopyForEachInitialResult` (4) | `ctx.bthread('light', 'Occupied', function (room) { sync({request: Event('on ' + room.id)}) })` | trace `["on r1"]` |
| `liveCopyForResultAddedByEffect` (4) | same, plus `bthread('env', function () { sync({waitFor: Event('on r1')}); sync({request: Event('enter', {room: 'r2'})}) })` | trace `["on r1", "enter", "on r2"]` |
| `liveCopyIsNamedAfterCbtAndIdentity` | CBT whose live copy requests `Event(bp.thread.name)` | trace `["Live copy: light [r1]"]` |
| `liveCopyEndsWithItsContext` (5) | CBT `guard` on `Occupied`: `sync({request: Event('leave', {room: room.id})}); sync({request: Event('resumed ' + room.id)})`; verify too | run trace `["leave"]`; verification finds no deadlock violation and no `resumed` event is ever selectable |
| `interruptHandlerRunsWhenContextEnds` (5) | CBT: `bp.setInterruptHandler(function () { flag.set(true) }); sync({waitFor: Event('never')})`; b-thread requests `leave` for `r1`; `flag` is an `AtomicBoolean` in the global scope | `flag.get()` is true |
| `finishedLiveCopyIsNotRestartedWhileResultStays` | CBT requests `on <id>` once; b-thread then requests `rename` for `r1` | `on r1` appears exactly once |
| `resultThatLeavesAndReturnsGetsANewLiveCopy` | CBT requests `on <id>`; b-thread: leave r1, enter r1 | `on r1` appears twice |
| `keepAliveCopySurvivesAndSeesOnlyItsKey` (6) | CBT with `{endWithContext: false}`: `sync({waitFor: Event('leave')}); let t = ''; try { room.kind } catch (e) { t = 'threw' }; sync({request: Event(room.id + ' ' + ctx.isActive(room) + ' ' + t)})`; b-thread requests leave r1 | trace `["leave", "r1 false threw"]` |
| `joinQuerySpawnsPerPairAndEndsWhenEitherSideLeaves` (7) | add `CREATE TABLE guest(id VARCHAR PRIMARY KEY, room VARCHAR)`, two guests in `r1`; query `GuestInOccupied`: `SELECT g.id AS guest, r.id AS room FROM guest g JOIN room r ON g.room = r.id WHERE r.occupied`; CBT requests `hello <guest>@<room>` then waits forever; effect `checkout`: `DELETE FROM guest WHERE id = :id`; b-thread: after both hellos, `checkout g1`, then `leave r1`; run with `SnapshotRecorder` | both hellos selected; after `checkout` one live copy remains; after `leave` none |
| `seedShowsCurrentValues` (8) | CBT on `Occupied`: `sync({waitFor: Event('rename')}); sync({request: Event('kind=' + room.kind)})`; b-thread requests `rename` for `r1` to `lab` | trace `["rename", "kind=lab"]` |
| `seedOfAnUnfilteredQueryFollowsItsRow` (16) | add `ctx.query('Room.All', 'SELECT * FROM room')`; CBT on `Room.All`: `if (room.id !== 'r2') return; sync({request: Event('before=' + room.occupied)}); sync({waitFor: Event('enter')}); sync({request: Event('after=' + room.occupied)})`; b-thread waits for `before=false`, then requests `enter` for `r2` | trace `["before=false", "enter", "after=true"]` |
| `frozenCopyKeepsItsValues` (16) | CBT on `Occupied`: `const old = ctx.freeze(room); sync({waitFor: Event('rename')}); sync({request: Event(old.kind + '>' + room.kind + ' ' + (ctx.freeze(old) === old))})`; b-thread requests `rename` for `r1` to `lab` | trace `["rename", "office>lab true"]` |
| `frozenCopyIsReadOnly` (16) | CBT: `const old = ctx.freeze(room); try { old.kind = 'x' } catch (e) { sync({request: Event('threw')}) }` | trace `["threw"]` |
| `freezingADepartedSeedThrows` (16) | CBT with `{endWithContext: false}`: `sync({waitFor: Event('leave')}); try { ctx.freeze(room) } catch (e) { sync({request: Event('threw')}) }`; b-thread requests leave r1 | trace `["leave", "threw"]` |
| `writingASeedThrows` (10) | CBT: `try { room.kind = 'x' } catch (e) { sync({request: Event('threw')}) }` | trace `["threw"]` |
| `seedCanBeEventData` | two CBTs on `Occupied`: one requests `Event('pick', room)`, the other waits for `Event('pick', room)` then requests `matched` | trace `["pick", "matched"]` |
| `cbtInsideBThreadThrows` (10) | b-thread calls `ctx.bthread(...)` in try/catch, requests `threw` | trace `["threw"]` |
| `removingAFinishedLiveCopyIsNotAnError` | CBT finishes immediately; b-thread requests leave r1 | trace `["leave"]`, no error |
| `onlyTheNetChangeOfAnEffectCounts` | `ctx.effect('blink', 'UPDATE room SET occupied = FALSE WHERE id = :room; UPDATE room SET occupied = TRUE WHERE id = :room')`; CBT: `sync({waitFor: Event('blink')}); sync({request: Event('still ' + room.id)})`; b-thread requests `blink` for `r1`; `SnapshotRecorder` | trace `["blink", "still r1"]`; the store's image is the same object before and after `blink` |
| `duplicateIdentityAfterAnEffectIsAViolation` (10) | add `CREATE TABLE tag(room VARCHAR, label VARCHAR, PRIMARY KEY(room, label))`; query `Tagged`: `SELECT r.id AS id FROM room r JOIN tag t ON t.room = r.id` (the tag table only filters, so its key is not required); CBT on it; effect `tag`: `INSERT INTO tag VALUES (:room, :label)`; b-thread requests `tag` twice for `r1` with labels `a`, `b`; verify | violation found, message contains `Tagged` |
| `seedsAndRowsCanBePrinted` | CBT: `sync({request: Event(String(room) + '|' + String(ctx.runQuery('SELECT id FROM room WHERE id = :id', room)[0]))})` | trace `["Occupied[r1]|{id: r1}"]` |
| `secondCopyStartsNextToAKeptAliveOne` (A2) | CBT with `{endWithContext: false}` requests `on <id>`, then waits forever; b-thread: leave r1, enter r1; `SnapshotRecorder` | `on r1` twice; the last snapshot holds two b-threads named `Live copy: ... [r1]` or one if they reached the same state |

- [ ] **Step 2: Run and see them fail** — `mvn test "-Dtest=LiveCopiesTest"`.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run and see them pass**, together with `EffectsAndReadsTest`.
- [ ] **Step 5: Commit** — `git commit -m "Add contextual b-threads: live copies and seeds"`.

---

### Task 7: Verification and serialization

**Files:**
- Create: `ContextImageStubber.java` (stubber and its factory)
- Modify: `ContextBProgram.java` (register the factory once per JVM in `install`), others as the tests require
- Test: `VerificationTest.java`, `SerializationTest.java`

**Interfaces:**
- Consumes: Tasks 5 and 6; `BPjs.registerStubberFactory`, `SerializationStubber`, `StreamObjectStub`, `BProgramIO`.
- Produces: `ContextImageStubber implements SerializationStubber` with id `"cobp-context-image"`; `ContextBProgram.setPortableSnapshots(boolean)` delegating to the engine.

Decisions:
- The factory's `build(bprog)` returns a stubber bound to that b-program's engine, or one with an empty class set when the b-program has no context layer or is null.
- `getClasses()` is `{ContextImage.class}`; `canStub` is `!engine.isPortableSnapshots()`; the stub's data is `Long.valueOf(engine.idOf(image))`; `objectFor` is `engine.byId(id)`.
- In portable mode the image is written by value; after reading, the hook's `adopt` call (Task 5) re-attaches it. Reads from a b-thread before any event is selected must also work on a by-value image: `ContextAccess.currentImage()` adopts an image that has no engine.

- [ ] **Step 1: Write the failing tests**

`VerificationTest`:

| Test (spec test no.) | Program | Assertion |
|------|---------|-----------|
| `branchesDoNotLeak` (11) | table `t(id INT PRIMARY KEY, v VARCHAR)` with row `(1,'none')`; effects `setA`/`setB` set `v`; b-thread: `const e = sync({request: [Event('setA'), Event('setB')]}); const v = ctx.runQuery('SELECT v FROM t')[0].v; bp.ASSERT(v === (e.name === 'setA' ? 'a' : 'b'), 'saw ' + v)` | no violation |
| `globalVariablesDoNotLeakBetweenBranches` (7.3) | top-level `var n = 0`; table `item(id INT PRIMARY KEY)` empty; query `Items`; effects `add1`/`add2` insert id 1 / 2; CBT on `Items`: `n++; bp.ASSERT(n === 1, 'n=' + n)`; b-thread requests `[add1, add2]` once | no violation |
| `stateAndEdgeCountsOfAToggle` (12) | table `lamp(id INT PRIMARY KEY, is_on BOOLEAN)` one row off; effects `on`/`off`; b-thread: `while (true) { sync({request: Event('on')}); sync({request: Event('off')}) }` | `getScannedStatesCount() == 2`, `getScannedEdgesCount() == 2` |
| `sameContextByDifferentPathsIsOneState` (13) | table `c(id INT PRIMARY KEY, a BOOLEAN, b BOOLEAN)` one row false/false; effects `setA`, `setB`; b-threads `A` requests `setA` once, `B` requests `setB` once | states 4, edges 4 |
| `liveCopiesTakePartInTheStateSpace` (12) | Task 6 `dal`; CBT `light` on `Occupied` requests `on <id>` then waits forever for `Event('never')`; b-thread requests `enter r2` once | states 6, edges 7. Derivation: with L1, L2 the two live copies (`-` not yet spawned, `r` requesting, `w` waiting) and E the b-thread (`r` requesting, `d` done), the states are (L1,L2,E) = (r,-,r), (w,-,r), (r,r,d), (w,r,d), (r,w,d), (w,w,d); edges: 2 + 1 + 2 + 1 + 1 + 0 |
| `effectErrorIsReportedWithItsTrace` | effect with a SQL error behind event `bad`, requested after event `a` | violation found; its counter-example trace ends with `bad` |
| `twoProgramsAtOnceDoNotMix` | two programs with different schemas, verified one after the other and then run interleaved in the same JVM | each gives its own expected result |

`SerializationTest` (run a program to a snapshot with `BProgramSyncSnapshot` API: `setup().start(...)`, then `triggerEvent` for chosen events; program = Task 6 `dal` + CBT `light` that requests `on <id>` then `sync({request: Event('kind=' + room.kind)})` + b-thread that requests `rename r1 lab`):

| Test (spec test no.) | Action | Assertion |
|------|--------|-----------|
| `copyKeepsTheSameImageObject` (14) | `BProgramSyncSnapshotCloner.clone(s)` | `clone.getDataStore().get(STORE_KEY)` is the same object; `clone.equals(s)` |
| `copyContinuesIdentically` (14) | trigger the same events on the original and on a clone | same selectable events after each step; final event `kind=lab` on both |
| `portableRoundTripContinuesIdentically` (14) | `setPortableSnapshots(true)`; `new BProgramIO(bprog)` serialize + deserialize | deserialized image `equals` the original; continuing gives the same events |
| `seedStaysLiveAndFrozenStaysFrozenAfterRoundTrip` (16) | CBT on `Occupied`: `const old = ctx.freeze(room); sync({waitFor: Event('rename')}); sync({request: Event(old.kind + '>' + room.kind)})`; b-thread requests `rename` for `r1` to `lab`. Take the snapshot after start (before `rename`); make three continuations: a clone, a copy-mode `BProgramIO` round trip, and a portable round trip; trigger `rename` on each | on each of the three, the only selectable event afterwards is `office>lab` |
| `stubbedBytesDoNotGrowWithTheContext` | same program with 10 rows and with 1000 rows in a second table; `BProgramIO.forCopying(bprog).serialize(s).length` | the two lengths differ by less than 64 bytes |
| `snapshotsWithEqualSeedsAreEqual` | reach the same state by two event orders | `s1.equals(s2)` and equal `hashCode()` |

- [ ] **Step 2: Run and see them fail** — `mvn test "-Dtest=VerificationTest,SerializationTest"`.
- [ ] **Step 3: Implement the stubber; fix whatever the tests expose** in `SeedRow`, `ValueRow`, `ContextHook` and `ContextAccess`. If a count in `VerificationTest` differs from the table, stop and report the trace before changing either side: the counts were derived by hand from the spec and a mismatch is either a bug or a wrong derivation, and the reviewer decides which.
- [ ] **Step 4: Run the whole suite** — `mvn test`; `BUILD SUCCESS`.
- [ ] **Step 5: Commit** — `git commit -m "Verification and serialization of contextual programs"`.

---

### Task 8: Entry points and the legacy scenarios

**Files:**
- Create: `DebugableContextBProgram.java`, `CliRunner.java`
- Create: `src/test/resources/TestCases/*.js`, `LegacyScenariosTest.java`, `EntryPointsTest.java`

**Interfaces:**
- Consumes: `ContextBProgram.install` (Task 5).
- Produces: `DebugableContextBProgram` with the same four constructors as `master`'s; `CliRunner.main(String[])` with the same command line as `master`'s.

Decisions:
- `DebugableContextBProgram` extends `ResourceBProgram`, does not add the library sources itself, and calls `ContextBProgram.install(this, false)`.
- `CliRunner`: start from `git show master:src/main/java/il/ac/bgu/cs/bp/bpjs/context/CliRunner.java`; replace `ContextBProgram.initBProgram(bprog)` with `ContextBProgram.install(bprog, true)` and remove its own loading of `base.js`/`context.js` if it has any; change nothing else.
- Legacy scenarios: read each of `activeOnlyIfInContext.js`, `activeOnlyIfInContext_2Contexts.js`, `alwaysOffContext.js`, `checkingPriority.js`, `noOneInContext.js` and `helpFunctions.js` from `master:src/test/resources/TestingResources/TestCases/`, and `master:src/test/java/il/ac/bgu/cs/bp/bpjs/context/Tests/BPContextTests.java` for what each asserts. Rewrite each JS file for the new API (entities become rows of a table, predicate queries become `SELECT`s, effects become DML) keeping the scenario, and keep the old test's assertion about **which events can occur**. Where the old test asserted exact state or edge counts, recompute them for the new program (no manager b-threads exist any more) and say in a comment how the number was derived.

- [ ] **Step 1: Write the failing tests**

`EntryPointsTest`:

| Test | Assertion |
|------|-----------|
| `resourceProgramRuns` | `new ContextBProgram("TestCases/minimal_dal.js", "TestCases/minimal_bl.js")` runs and its trace equals the expected one |
| `installOnPlainProgramRuns` | `ContextBProgram.install(new StringBProgram(src), true)` gives the same trace |
| `debugableProgramNeedsTheLibrarySources` | `new DebugableContextBProgram("base.js", "context.js", dal, bl)` gives the same trace |
| `otherStorageStrategyIsRejected` | `setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH)` on a `ContextBProgram` throws `UnsupportedOperationException` |
| `closeReleasesTheDatabase` | after a run and `close()`, `getEngine().select(image, "SELECT 1", ParamSource.NONE)` throws `IllegalStateException`; a second `close()` does nothing |
| `cliRunnerRunsAFile` | `CliRunner.main` with a temp file program prints the expected event names to `System.out` (captured) |

`LegacyScenariosTest`: one test per legacy scenario, as decided above.

- [ ] **Step 2: Run and see them fail.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run the whole suite** — `mvn test`.
- [ ] **Step 5: Commit** — `git commit -m "Entry points and the legacy scenarios on the new API"`.

---

### Task 9: Ported examples

**Files:**
- Create: `src/test/resources/TicTacToe/{dal.js,bl.js,verification.js}`, `src/test/resources/HotCold/{dal.js,bl.js}`, `src/test/resources/SampleProgram/{dal.js,bl.js}`
- Create (from `master`, adapted): `src/test/java/il/ac/bgu/cs/bp/bpjs/context/{Example.java,Main.java}`, `HotCold/HotColdActuator.java`, `TicTacToe/{TicTacToeGameMain.java,TTTDisplayGame.java,TTTDisplayMC.java}`
- Test: `ExamplesTest.java`

**Interfaces:**
- Consumes: `ContextBProgram`.
- Produces: runnable, verifiable examples; `Example` keeps its current public shape, without `Chess`.

Decisions:
- Read the originals with `git show master:<path>`. Keep every b-thread's behaviour and name. Only the data access changes.
- Event data must stay plain JS objects built from column values (`{i: c.i, j: c.j}`), never a row or a seed, because TicTacToe matches events structurally against such objects.
- TicTacToe schema: `cell(id VARCHAR PRIMARY KEY, i INT, j INT)`, `line(id VARCHAR PRIMARY KEY)`, `line_cell(line VARCHAR, i INT, j INT, PRIMARY KEY(line, i, j))`, `fork(id VARCHAR PRIMARY KEY, x1i INT, x1j INT, x2i INT, x2j INT, bi INT, bj INT)`. Queries keep their names: `Cell.All`, `Cell.Center` (`i = 1 AND j = 1`), `Cell.Corner` (`i <> 1 AND j <> 1`), `Cell.Sides` (`(i = 1) <> (j = 1)`), `Line.All`, `Fork.All`. A line's cells are read once at the top of the live copy with `ctx.runQuery('SELECT i, j FROM line_cell WHERE line = :id ORDER BY i, j', l)`.
- `verification.js` fix: the simulated X move is `Event('X', {i: cell.i, j: cell.j})`.
- HotCold schema: `room(id VARCHAR PRIMARY KEY, subtype VARCHAR)`, `flag(id VARCHAR PRIMARY KEY, is_on BOOLEAN)`; queries `Night`, `Room.WithTaps`, `Room.Kitchen`; effects `time 21:00` / `time 08:00`. Note that `master`'s `Room.WithTaps` predicate is `type == 'room' && subtype == 'kitchen' || subtype == 'bathroom'`; port it as `subtype IN ('kitchen', 'bathroom')`.
- SampleProgram: keep it a tour of the API (schema, populate, query, both effect forms, a regular b-thread, two CBTs, a join). Drop the line `ctx.runQuery((e)=>null.length)`.
- The Swing classes are copied as they are; only compile errors caused by the API change are fixed.

- [ ] **Step 1: Write the failing tests** in `ExamplesTest`

| Test | Assertion |
|------|-----------|
| `sampleProgramRuns` | runs to completion without an error event; trace contains the events its `bl.js` documents |
| `sampleProgramVerifiesToCompletion` | `verify` returns without a violation |
| `hotColdRuns` | first 30 events with a seeded `SimpleEventSelectionStrategy(1L)`: no `vacuum` between `time 21:00` and the next `time 08:00`; `cold r3` and `hot r3` each occur |
| `hotColdVerifiesToCompletion` | `verify` returns; record states and edges in the test output |
| `ticTacToeRunsToAnEndGame` | with `PrioritizedBSyncEventSelectionStrategy` and `verification.js` appended, the trace ends with one of `OWin`, `XWin`, `Draw` |
| `ticTacToeVerifiesToCompletion` | `verify` (max trace length 2000) returns; the verdict (violation or not, and its message) is written to `target/ttt-verdict.txt` |

- [ ] **Step 2: Run and see them fail.**
- [ ] **Step 3: Port the examples.**
- [ ] **Step 4: Run** — `mvn test "-Dtest=ExamplesTest"`, then `mvn test`.
- [ ] **Step 5: Commit** — `git commit -m "Port TicTacToe, HotCold and SampleProgram to the SQL context"`.

---

### Task 10: Benchmark, old against new

**Files:**
- Create: `src/test/java/il/ac/bgu/cs/bp/bpjs/context/benchmark/Benchmark.java`, `src/test/resources/Benchmark/ring.js`
- Create: `benchmarks/old/OldBenchmark.java`, `benchmarks/old/ring.js`, `benchmarks/old/README.md`
- Create: `docs/benchmarks.md`

**Interfaces:**
- Consumes: the examples of Task 9.
- Produces: `Benchmark.main` printing one line per case: `case;mode;states;edges;millis`.

Cases, identical on both sides:
- `ttt-verify`: TicTacToe with `verification.js`, `PrioritizedBSyncEventSelectionStrategy`, max trace length 2000.
- `hotcold-verify`: HotCold as ported.
- `ring-N` for N = 10, 100, 1000, in two modes. Program: N rooms, exactly one active; event `advance` deactivates the active room and activates the next (mod N); a CBT on the active room requests `advance`; N regular b-threads each wait forever for an event that never occurs. Mode `verify`: full verification (N states expected). Mode `run`: 10·N events with a seeded strategy, wall-clock time.

Each case runs three times after one warm-up; report the median.

- [ ] **Step 1: Write `Benchmark.java` and `ring.js` for the new API**; run `mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark" "-Dexec.classpathScope=test"`; expected: eight result lines.
- [ ] **Step 2: Measure the old implementation**

```powershell
cd C:\Repositories\COBPjs; git worktree add --detach ..\COBPjs-baseline master
```

In `C:\Repositories\COBPjs-baseline` only (never committed): delete `src\test\java\il\ac\bgu\cs\bp\bpjs\context\Tests\BPContextTests.java` (it references a class that is not in the repository), apply the one-line fix to `src\test\resources\TicTacToe\verification.js` (`Event("X", cell.location)`), copy in `OldBenchmark.java` and the old-API `ring.js`, and run the same cases. BPjs 0.13.0 is downloaded by Maven. If the old code cannot be built or a case does not finish within 30 minutes, record that instead of a number.

- [ ] **Step 3: Compare the TicTacToe verdicts** of old and new (violation or not, and which kind). They must agree. If they do not, stop and report both verdicts and traces.
- [ ] **Step 4: Write `docs/benchmarks.md`**: machine and JDK, the table of medians for old and new, the verdict comparison, and anything that could not be measured. Remove the baseline worktree: `git worktree remove --force ..\COBPjs-baseline`.
- [ ] **Step 5: Commit** — `git add src benchmarks docs; git commit -m "Benchmark the SQL context against the old implementation"`.

---

### Task 11: README

**Files:**
- Create: `README.md` (start from `git show master:README.md`)

- [ ] **Step 1: Rewrite** the sections "Writing COBP Programs" and "Running a COBP Program" for the new API, using spec sections 5.1 to 5.4 as the content: a `dal.js` / `bl.js` pair, the `ctx` API table, the rules, a join example, and how to run and verify. State that building needs the BPjs build `0.15.0-cobp-hook` installed locally until the hook is released. Say that the CI workflows cannot build until then. Link `docs/benchmarks.md`. Remove the warning against calling `bp.sync` directly, and list only the examples that exist on this branch (TicTacToe, HotCold, SampleProgram). Keep licence, links and citation.
- [ ] **Step 2: Check every code sample** by pasting it into a throwaway test built with `TestSupport.program` and running it; delete the throwaway test.
- [ ] **Step 3: Commit** — `git add README.md; git commit -m "Document the SQL context API"`.
