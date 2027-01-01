# COBPjs: A Context-Oriented Behavioral Programming Environment based on BPjs

This repository contains a javascript-based [Context-Oriented Behavioral Programming (COBP)](https://www.sciencedirect.com/science/article/pii/S095058492030094X) library.

The context of a program is an in-memory SQL database (H2). The program defines it, queries it and changes it with SQL from its JavaScript files.

**Documentation site:** https://bthink-bgu.github.io/COBPjs/

[![](https://jitpack.io/v/bThink-BGU/COBPjs.svg)](https://jitpack.io/#bThink-BGU/COBPjs)


#### License
* COBPjs is open sourced under the [MIT license](http://www.opensource.org/licenses/mit-license.php). If you use it in a system, please provide
  a link to this page somewhere in the documentation/system about section.
* COBPjs uses the BPjs. Project page and source code can be found [here](https://github.com/bThink-BGU/BPjs).
* COBPjs uses the Mozilla Rhino JavaScript engine. Project page and source code can be found [here](https://developer.mozilla.org/en-US/docs/Mozilla/Projects/Rhino).

---

## Getting COBPjs

This version (0.7.0) is built from source. The releases up to 0.6.15, including those on JitPack, have an earlier API (see [Migrating from the old API](#migrating-from-the-old-api)).

Building and using it needs Java 25 or later (the current long-term-support release). Building also needs Maven, and the BPjs build `0.15.0-cobp-hook` (branch `cobp-sync-snapshot-hook` of BPjs) installed in your local Maven repository, until that hook is part of a BPjs release. The `Build and test` workflow of this repository installs it the same way and then runs the tests, on every pull request to `develop` and on every merge into it. The release and JitPack workflows do not install it, so they cannot build until then.

To install that BPjs build:

````powershell
git clone -b cobp-sync-snapshot-hook https://github.com/bThink-BGU/BPjs.git
cd BPjs
mvn install "-Dmaven.test.skip=true"
````

This installs `0.15.0-cobp-hook`, without running BPjs's tests. Then run `mvn install` in this repository and add the dependency to your project:

````xml
<dependencies>
    <dependency>
        <groupId>com.github.bthink-bgu</groupId>
        <artifactId>COBPjs</artifactId>
        <version>0.7.0</version>
    </dependency>
</dependencies>
````

## Writing COBP Programs
This section assumes that you are already familiar with the COBP paradigm. If this is not the case, you should start by reading the [COBP Paper](https://www.sciencedirect.com/science/article/pii/S095058492030094X).

A COBP program usually includes at least two files:
* dal.js: the context schema, the initial data, the queries and the effects.
* bl.js: the behaviors.

### A complete example

A person enters a room and leaves it. The light should be on only while somebody is there.

`dal.js`:

````js
ctx.schema(`
  CREATE TABLE room(id VARCHAR PRIMARY KEY, light BOOLEAN);
  CREATE TABLE person(id VARCHAR PRIMARY KEY, room VARCHAR)
`)

ctx.populate('room', [{id: 'kitchen', light: false}, {id: 'study', light: false}])
ctx.populate('person', [{id: 'dana', room: null}])

// a join: one result for every person who is in a room
ctx.query('Occupied', `
  SELECT r.id AS room, p.id AS person, r.light
  FROM room r JOIN person p ON p.room = r.id
`)

// effects written as SQL: :room and :person are read from the event's data
ctx.effect('enter', `UPDATE person SET room = :room WHERE id = :person`)
ctx.effect('light on', `UPDATE room SET light = TRUE WHERE id = :room`)

// an effect written as a function, for when there is logic
ctx.effect('leave', function (db, e) {
  db.exec(`UPDATE person SET room = NULL WHERE id = :person`, e.data)
  const others = db.query(`SELECT id FROM person WHERE room = :room`, e.data)
  if (others.length == 0) {
    db.exec(`UPDATE room SET light = FALSE WHERE id = :room`, e.data)
  }
})
````

`bl.js`:

````js
// contextual: one live copy per result of Occupied, with the result as its seed
ctx.bthread('light for a visitor', 'Occupied', function (visit) {
  sync({request: Event('light on', {room: visit.room})})
})

// endWithContext: false keeps the live copy after its result left the context
ctx.bthread('visit log', 'Occupied', function (visit) {
  const arrived = ctx.freeze(visit)
  sync({waitFor: Event('light on', {room: visit.room})})
  bp.log.info('light is {0}, on arrival it was {1}', visit.light, arrived.light)
  sync({waitFor: Event('leave', {person: visit.person, room: visit.room})})
  bp.log.info('{0} left, visit still in the context: {1}', visit.person, ctx.isActive(visit))
}, {endWithContext: false})

// regular BPjs b-threads
bthread('visitor', function () {
  sync({request: Event('enter', {person: 'dana', room: 'kitchen'})})
  sync({request: Event('leave', {person: 'dana', room: 'kitchen'})})
})

bthread('no light in an empty room', function () {
  while (true) {
    sync({waitFor: bp.all})
    let wasted = ctx.runQuery(`
      SELECT id FROM room r
      WHERE light AND NOT EXISTS (SELECT * FROM person p WHERE p.room = r.id)`)
    bp.ASSERT(wasted.length == 0, 'A light is on in an empty room')
  }
})
````

What happens:

* When `enter` is selected its effect runs at once, before any b-thread continues. `Occupied` now has one result, so each contextual b-thread gets a live copy, in the same step.
* Then `light on` and `leave` are both requested, and either may be selected first.
* When `leave` removes the result, the live copy of `light for a visitor` is ended without being woken. The one of `visit log` stays.
* `visit` is live: `visit.light` is `true` once `light on` was selected. `arrived` is a frozen copy and stays `false`.

Verification explores both orders and finds no violation. Without the light handling in `leave`, that is with

````js
ctx.effect('leave', `UPDATE person SET room = NULL WHERE id = :person`)
````

it reports the failed assertion `A light is on in an empty room`, with the trace `enter`, `light on`, `leave`.

### The `ctx` API

Definitions are allowed only at the top level of the program, not in a b-thread or an effect. A definition that fails (bad SQL, a table without a primary key, a duplicate name, an argument of the wrong type, ...) throws an error and leaves no trace: nothing is defined under that name and the context is as it was before the call. A caught error has no further effect, and the program starts without that definition; an error that is not caught stops the program, like any error in top-level code.

| Call | Meaning |
|------|---------|
| `ctx.schema(sql)` | Define tables and views. Only these statements: `CREATE TABLE` (also `OR REPLACE`, which does not replace a table that exists, `CACHED` or `MEMORY`), `CREATE INDEX` (also `UNIQUE`, with or without `NULLS DISTINCT`, `NULLS NOT DISTINCT` or `NULLS ALL DISTINCT`, and `HASH` or `SPATIAL`), `CREATE VIEW` (also `OR REPLACE`, `FORCE`), `ALTER TABLE`, `ALTER INDEX` and `ALTER VIEW`. Materialized views are not allowed. |
| `ctx.populate(table, rows)` | Insert initial rows; each row is an object keyed by column name. |
| `ctx.exec(sql, params)` | Change the initial data. |
| `ctx.query(name, sql)` | Define a named query. |
| `ctx.effect(eventName, sqlOrFunction)` | Define what selecting an event with this name does: SQL statements, or `function (db, e)`. One effect per name. |
| `ctx.bthread(name, queryName, fn, options)` | Define a contextual b-thread; `fn(seed)` runs in each live copy. `options` is optional: `{endWithContext: false}`, default `true`. |

Reads, in b-threads and in function effects (not in top-level code):

| Call | Meaning |
|------|---------|
| `ctx.runQuery(name)` | The results of a named query, as an array of read-only rows. |
| `ctx.runQuery(selectSql, params)` | A single `SELECT`, `WITH`, `VALUES` or `TABLE` statement. |
| `ctx.isActive(seed)` | Whether the seed's result is still in the context. |
| `ctx.freeze(seedOrRow)` | A read-only copy of the current values, which never changes. |

In a function effect only:

| Call | Meaning |
|------|---------|
| `db.query(sql, params)` | A read that sees the changes the effect has made so far. |
| `db.exec(sql, params)` | Change the context; returns the number of changed rows. |

`sync`, `bthread`, `Event` and `EventSet` are short forms of the `bp` calls. `sync` is a plain BPjs sync that adds the b-thread's `request`, `waitFor`, `block` and `interrupt` stack in `bp.thread.data`. `bp.sync` and `bp.registerBThread` can be used too, but `sync` fails in a b-thread that was registered with `bp.registerBThread`: use `bp.sync` there, or register the b-thread with `bthread`.

### Rules

**Tables and values**

* Every table has a primary key. The program supplies its own ids.
* Rejected: identity (auto-increment) columns, sequences, invisible columns, triggers, synonyms, user-defined functions and aggregates, temporary tables, linked tables, and tables outside the default schema.
* Rejected in every statement, since it would let state that is not part of the context reach the program: session variables (`@x`), `_ROWID_`, and the data change delta tables `FINAL TABLE`, `NEW TABLE` and `OLD TABLE`. The same text inside a string literal or a comment is fine.
* `{` and `}` are allowed only inside ordinary `'...'` string literals, `"..."` quoted identifiers and comments. They are rejected everywhere else, also in dollar-quoted strings (`$$...$$`) and backtick-quoted names: the JDBC escape syntax, such as `{d '2020-01-01'}`, is not supported (write `DATE '2020-01-01'`).
* Also rejected outside string literals, quoted identifiers and comments: the control characters U+0000 to U+0008 and U+000E to U+001B.
* A number stands alone. H2's forms are accepted: decimal integers and decimals with an optional exponent (`12`, `1.5`, `.5`, `1.`, `1e10`), hexadecimal, binary and octal integers (`0x1F`, `0b101`, `0o17`), `_` between digits (`1_000`) and `L` after an integer (`2L`). No letter, digit, `_` or `$` may follow a number, so `x=1and y=2` is rejected. A parameter (`:name` or `?`) may not be followed by `$`.
* Values are booleans, numbers, strings and `null`. Reading a value of another type (`DATE`, `TIMESTAMP`, `CLOB`, ...) is an error, at start if the initial data has one.
* A row has its columns under the names written in `CREATE TABLE`, or under the `AS` alias. The names are case-sensitive in JS.

**Parameters**

* `:x` reads `x` from the parameter object. A dotted path such as `:from.row` reads nested data.
* In an SQL effect the parameter object is the event's data. If the data is a single value, it is `:data`.
* A parameter that has no value is an error. `null` is SQL `NULL`.

**Effects**

* An effect runs once for each selected event that has its name. Events without an effect do not touch the context.
* A function effect gets its own copy of the event. Changing the event, or the plain objects and arrays in its data, has no effect outside the function; other values, such as rows and seeds, are not copied. An event that is an instance of a Java subclass of `BEvent` and whose data is a plain JS object or array arrives in a function effect as a plain `BEvent` with the same name and a copy of the data, so the subclass's own members are not available there. Only when the data needs no copy is the subclass instance itself passed; an effect must not change it.
* Effects, `ctx.exec` and `db.exec` accept only `INSERT`, `UPDATE`, `DELETE` and `MERGE` (not `TRUNCATE`).
* One effect is one transaction. If an SQL statement of an SQL effect fails, or a function effect throws an error that it does not catch, the context is unchanged and the run reports an error; verification reports a violation. Inside a function effect, a call that throws leaves the context as it was before the call (a `db.exec` of several statements changes all or nothing), so the function may catch the error and go on: a caught error has no further effect. Only a Java `Error`, or a failure to undo a `db.exec`, fails the effect although it was caught.
* A failed `bp.ASSERT` in a function effect is a failed assertion.
* Effects must be deterministic: no clock, no random numbers, in JS or in SQL.

**Named queries**

* A named query selects the primary-key columns of every table that one of its result columns comes from. These columns are the identity of a result. Tables that only filter need not be selected.
* A self-join selects the key once per side, under different names:

  ````js
  ctx.query('Roommates', `
    SELECT a.id AS person1, b.id AS person2
    FROM person a JOIN person b ON a.room = b.room AND a.id < b.id
  `)
  ````

* Views, subqueries and common table expressions in `FROM` cannot supply identity columns. A pure aggregate such as `SELECT COUNT(*) FROM person` has no identity, so it cannot be a named query; pass it to `ctx.runQuery` instead.
* Two results with the same identity are an error, also if they exist only in the middle of an effect that reads the query.
* Named queries take no parameters.

**Order of results**

* Every read, of a named query or of a statement, gives the rows in the query's own order. If the words `ORDER BY` appear in the statement (also in a subquery or a window function, but not in a string literal or a comment), that is the order in which the database returns them; otherwise the rows are sorted by all their columns.
* Rows that an `ORDER BY` leaves tied follow the order in which the database holds the tables. During a function effect that is not yet the order it will have after the effect, so tied rows can come in another order there.
* Live copies start in the order of their identities, whatever the order of the query.

**Contextual b-threads**

* There is one live copy per result. Results in the initial data get theirs when the program starts. A later copy starts in the same step as the effect that created the result, and sees the updated context at once. A change to a column that is not part of the identity keeps the same copy.
* When the result leaves, the copy is ended, without being woken, even if it requested or waited for that event. If it set an interrupt handler (`bp.setInterruptHandler`), the handler runs. B-threads forked by the copy (`bp.fork()`) end with it.
* Only the net change of an effect counts: a result that leaves and returns within one effect changes nothing.
* A copy whose function returned is not restarted while its result stays.
* With `endWithContext: false` the copy keeps running, and a result that returns starts a second copy. BPjs merges two copies that are in the same state into one.

**Seeds and rows**

* A seed is a read-only row that shows the current values of its result, also after the program state was copied or serialized. `ctx.freeze(seed)` gives a copy that does not change.
* If the result has left the context (`endWithContext: false`), the identity columns are still readable, reading another column is an error, and `ctx.isActive(seed)` is `false`.
* Inside an effect, a seed reached through the event's data shows the values it had when the event was selected. In a function effect `ctx.isActive(seed)` also answers for that moment, even after the effect deleted the row.
* The rows returned by `ctx.runQuery` and `db.query` are copies. Assigning to a column of a row or a seed is an error.

**Regular b-threads**

* They are plain BPjs b-threads and live next to the contextual ones. They read the context with `ctx.runQuery`, and change it only by requesting an event that has an effect.

## Running a COBP Program

`ContextBProgram` is a `BProgram` that loads your files from the classpath (for example `src/main/resources`). Close it to release the database. The database of a b-program that is never closed stays in memory until the JVM exits or, once the b-program was garbage collected, until H2 notices the unused connection while it opens later ones.

````java
// the imports for all the Java samples in this README
import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.context.ContextBProgram;
import il.ac.bgu.cs.bp.bpjs.context.ContextEngine;
import il.ac.bgu.cs.bp.bpjs.context.DebugableContextBProgram;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.PrintBProgramRunnerListener;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;

public class Main {
    public static void main(String[] args) {
        try (ContextBProgram bprog = new ContextBProgram("dal.js", "bl.js")) {
            BProgramRunner runner = new BProgramRunner(bprog);
            runner.addListener(new PrintBProgramRunnerListener());
            runner.run();
        }
    }
}
````

## Verifying a COBP Program

The context is part of the program state, so BPjs verification works as usual:

````java
static void verify() throws Exception {
    try (ContextBProgram bprog = new ContextBProgram("dal.js", "bl.js")) {
        VerificationResult result = new DfsBProgramVerifier().verify(bprog);
        System.out.println(result.isViolationFound()
                ? result.getViolation().get().describe()
                : "No violation found");
    }
}
````

### A game that ends

With the verifier's default inspections, the first finished game of the [Tic-Tac-Toe example](src/test/resources/TicTacToe) is reported as a deadlock, since the end of the game blocks every event. To explore all games, inspect only failed assertions. The example's files are in `src/test/resources`, so this works with the test classpath of this repository:

````java
// in a method that throws Exception
try (ContextBProgram bprog = new ContextBProgram(
        "TicTacToe/dal.js", "TicTacToe/bl.js", "TicTacToe/verification.js")) {
    bprog.setEventSelectionStrategy(new PrioritizedBSyncEventSelectionStrategy());
    DfsBProgramVerifier verifier = new DfsBProgramVerifier();
    verifier.setMaxTraceLength(2000);
    verifier.addInspection(ExecutionTraceInspections.FAILED_ASSERTIONS);
    VerificationResult result = verifier.verify(bprog);
    System.out.println(result.isViolationFound() ? "Violation" : "No violation found");
}
````

## From the command line

`CliRunner` takes file paths. It runs the files as one program, or verifies them with `--verify`. From a clone of this repository:

````powershell
mvn -q compile exec:java "-Dexec.args=dal.js bl.js"
mvn -q compile exec:java "-Dexec.args=--verify dal.js bl.js"
````

Or build a single jar and use that:

````powershell
mvn package -P uber-jar "-DskipTests"
java -jar target/BPjs-Context-0.7.0.uber.jar --verify dal.js bl.js
````

Run it without arguments to list the other options, such as `--max-trace-length=<n>` and `--use_sync_priority_ess`.

## Other entry points

To add the context to a `BProgram` of your own, install it before the program is set up. The second argument says whether to add the library sources (`base.js` and `context.js`):

````java
BProgram bprog = new StringBProgram(source);
try (ContextEngine engine = ContextBProgram.install(bprog, true)) {
    new BProgramRunner(bprog).run();
}
````

`install` refuses a b-program that already has a storage modification strategy of its own. On a plain `BProgram`, do not replace the strategy afterwards either: the one the context sets keeps b-threads from writing the store key `COBP.context`.

`DebugableContextBProgram` does not add the libraries itself, so that a debugger can stop in your copies of them:

````java
new DebugableContextBProgram("base.js", "context.js", "dal.js", "bl.js")
````

A serialized snapshot normally holds a reference to the context, which only the b-program that wrote it can resolve. To write snapshots that another b-program of the same program can read, call `setPortableSnapshots(true)` on the writer. The reader must be started (`setup().start(...)`) before it continues the snapshot.

## Limits and Pitfalls

**SQL checks**

The checks on SQL text exist to catch mistakes: a statement that would keep state outside the context, or change the context outside an effect. They are not a sandbox. They read the text with their own scanner, and SQL written so that H2 reads it differently can get past them; a program that does this is no longer verified soundly. Treat the SQL of a program as you treat its JavaScript: as trusted code.

**Context**

* Interrupt handlers of live copies that ended with their context can read the context as it is after the effect, and the key columns of their seed. `bp.store` is not available there.
* Handlers of ordinary BPjs interrupts, and event-set predicates, cannot read the context.
* BPjs does not report every error thrown inside an interrupt handler. A failed `bp.ASSERT` there is lost.
* `bp.store` is not available inside an effect. The store key `COBP.context` is reserved.
* `ctx.runQuery` cannot be called while an SQL effect is applied, for example from a getter in the event data. Use a function effect to read.
* Do not start the name of your own b-threads with `Live copy: `. Live copies are named `Live copy: <name> [<identity>]` and are ended by name.
* Rows and seeds are not ordinary JS objects: `Object.defineProperty` and similar fail on them.
* Integers beyond 2^53 lose precision in JS.

**JavaScript pitfalls of Rhino and BPjs**

* `e.name === 'x'` is always `false`, because the name is a Java string. Use `==`.
* A `const` declared inside a loop keeps its first value on later passes. Use `var` or `let`.
* `Event('x')` does not equal an `x` event that carries data. Wait for it with an event set: `bp.EventSet('x', function (e) { return e.name == 'x' })`.
* Event data that other b-threads match by value should be a plain object built from column values, such as `{room: visit.room}`, not a row or a seed.

## Efficiency

* A query that a contextual b-thread is bound to is re-run only after an effect that changed a table it is taken to read. This is decided by the names in the SQL text: a query that names a view is taken to read all tables, and a column or alias that has the name of a table counts as reading that table. In the example above, `person.room` has the name of the table `room`, so a bound query on `person` that mentions the column is also re-run after `light on`.
* A join is re-run when either table changes. Keeping fast-changing data in a table of its own avoids re-running queries over data that rarely changes.
* Every live copy is a b-thread, and part of every program state. In the profiled verifications most of the time went to copying and serializing states, so keep an eye on the number of live copies.

[Benchmarks](docs/benchmarks.md) against the earlier implementation, in short:

* Faster: executing programs with effects (about 2.7 times on a synthetic program with 100 rooms, and 3.5 times with 1000, comparing one cold run on each side; within the spread with 10), and their verification now completes.
* Not faster: TicTacToe verification is slower per transition (18.7 ms against 14.3 ms); its total is lower only because fewer nodes are explored, and with two changes to the old code that make the state counts equal, it is higher. Part of that time is the new BPjs build itself.
* That is one program, without effects, on different BPjs and Rhino versions. Memory, and old against new verification of programs with effects, were not measured.

## Migrating from the old API

Old programs must be ported.

| Old | New |
|-----|-----|
| `ctx.Entity(id, type, data)` | A row of a table that `ctx.schema` defines. |
| `ctx.populateContext(entities)` | `ctx.populate(table, rows)` |
| `ctx.registerQuery(name, predicate)`, `ctx.registerWholeDbQuery(name, fn)` | `ctx.query(name, selectSql)` |
| `ctx.registerEffect(name, function (data) {...})` | `ctx.effect(name, sql)` or `ctx.effect(name, function (db, e) {...})`; the data is `e.data`. |
| `ctx.insertEntity(entity)`, `ctx.removeEntity(entity)`, changing an entity's fields | `INSERT`, `DELETE`, `UPDATE` in an effect |
| `ctx.getEntityById(id)` | `ctx.runQuery('SELECT * FROM t WHERE id = :id', {id: id})`, which returns an array; it is empty where the old call threw. |
| `ctx.runQuery(nameOrPredicate)` | `ctx.runQuery(name)` or `ctx.runQuery(selectSql, params)` |
| `ctx.bthread(name, queryName, fn)` | The same; `fn` gets a read-only seed instead of an entity. |
| `ctx.isEndOfContextException(e)`, `ctx.rethrowException(e)` | Nothing; they are no longer needed. |

## Documentation & Relevant links
* [COBP Paper](https://www.sciencedirect.com/science/article/pii/S095058492030094X) introducing COBP, COLSC, and COBPjs.
* [A presentation at MORSE18](https://youtu.be/eqwhFPQfDjk) introduces COLSC and the paper "A Context-Based Behavioral Language for IoT".
* [COLSC paper](http://ceur-ws.org/Vol-2245/morse_paper_6.pdf) introduces the LCS implementation for COBP.
* [SampleProgram](src/test/resources/SampleProgram) sample usage of many language idioms.
* [Tic-Tac-Toe](src/test/resources/TicTacToe) introduces a COBP implementation of the game.
* [Hot-Cold](src/test/resources/HotCold) introduces a COBP implementation of an extended hot-cold example.
* [A main class](src/test/java/il/ac/bgu/cs/bp/bpjs/context/Main.java) that runs the examples.
* Written before this version, so expect the earlier API: [Checkers](https://github.com/AlmogZhivov/Checkers-COBP), a COBP implementation of the Checkers game, and the template project [SampleBPProject](https://github.com/achiyae/SampleBPProject) (branch `COBP`).
* [BPjs documentation and tutorials](http://bpjs.readthedocs.io/en/master/) - a great starting point for BP.
* [Behavioral Programming](http://www.b-prog.org/) - introduces behavioral programming.
* [BPjs Google group](https://groups.google.com/forum/#!forum/bpjs)

---

## Citation
To cite the paper on COBP:
```bibtex
@article{cobp,
title = {Context-Oriented Behavioral Programming},
journal = {Information and Software Technology},
volume = {133},
pages = {106504},
year = {2021},
issn = {0950-5849},
doi = {https://doi.org/10.1016/j.infsof.2020.106504},
url = {https://www.sciencedirect.com/science/article/pii/S095058492030094X},
author = {Achiya Elyasaf},
keywords = {Behavioral programming, Scenario-based programming, Programming paradigm, Context awareness, Context-oriented programming, Context-Oriented Behavioral Programming}
}
```

To cite this repository in publications:
```bibtex
@misc{cobpjs,
  author = {Achiya Elyasaf},
  title = {COBPjs: Context-oriented behavioral programming in JavaScript},
  year = {2021},
  publisher = {GitHub},
  journal = {GitHub repository},
  howpublished = {\url{https://github.com/bThink-BGU/COBPjs}},
}
```
