# API reference

The library gives a program the object `ctx`, and gives function effects the object `db`.

## Where each call is allowed

| Calls | Where |
|-------|-------|
| `ctx.schema`, `ctx.populate`, `ctx.exec`, `ctx.query`, `ctx.effect`, `ctx.bthread` | Only at the top level of the program, before it starts. Not in a b-thread or an effect. |
| `ctx.runQuery`, `ctx.isActive`, `ctx.freeze` | In b-threads, interrupt handlers and function effects. Not in top-level code. |
| `db.query`, `db.exec` | In a function effect only. |

## Errors

* A definition that fails (bad SQL, a table without a primary key, a duplicate name, an argument of the wrong type, ...) throws an error and leaves no trace: nothing is defined under that name and the context is as it was before the call. A caught error has no further effect, and the program starts without that definition; an error that is not caught stops the program, like any error in top-level code.
* An error in an effect that the effect does not catch leaves the context unchanged. The run reports an error and verification reports a violation. A failed `bp.ASSERT` in a function effect is a failed assertion instead. See [Effects](#effects).
* `ctx.runQuery` at the top level fails with `The context can be read only from a b-thread, an interrupt handler or an effect`.

## Definitions

### `ctx.schema(sql)`

Defines tables and views.

* **Arguments:** `sql`, a string with one or more statements, separated by `;`. The [SQL rules](sql-rules.md#schema) list the accepted statements.
* **Returns:** nothing.
* **Errors:** a statement that is not accepted; a table without a primary key; anything the [SQL rules](sql-rules.md#rejected) reject.

### `ctx.populate(table, rows)`

Inserts initial rows.

* **Arguments:** `table`, the name of a table (matched ignoring case); `rows`, an array of objects keyed by column name.
* **Returns:** nothing.
* **Errors:** there is no such table; `rows` is not an array or a row is not an object; a value that cannot be used in SQL, such as `undefined`; the insert fails.

### `ctx.exec(sql, params)`

Changes the initial data.

* **Arguments:** `sql`, one or more `INSERT`, `UPDATE`, `DELETE` or `MERGE` statements; `params` (optional), an object with the values of the [parameters](sql-rules.md#parameters).
* **Returns:** nothing.
* **Errors:** another kind of statement; a parameter without a value; the statement fails.

### `ctx.query(name, sql)`

Defines a named query. See [named queries](sql-rules.md#named-queries) for what it must select.

* **Arguments:** `name`, a string; `sql`, one `SELECT`, `WITH`, `VALUES` or `TABLE` statement. It takes no parameters.
* **Returns:** nothing.
* **Errors:** the name is already defined; a third argument is given (there is no key option); the statement is not a single read. When the program starts: the SQL fails in the database, for example on an unknown table or column; the query selects no primary key, misses a part of a table's key, has two result columns with the same name, or gives two results with the same identity.

### `ctx.effect(eventName, sqlOrFunction)`

Defines what selecting an event with this name does. See [Effects](#effects).

* **Arguments:** `eventName`, a string; `sqlOrFunction`, either a string of SQL statements or `function (db, e)`. In the function, `e` is the event: `e.name` and `e.data`.
* **Returns:** nothing.
* **Errors:** the event already has an effect (one effect per name); the second argument is neither a string nor a function. In an SQL effect (a string), text that the SQL rules reject in any statement ([rejected features](sql-rules.md#rejected) and [braces, control characters and numbers](sql-rules.md#braces-control-characters-and-numbers)) is reported at definition: `ctx.effect` throws, and nothing is defined. Its statements run only when the effect is applied, so other mistakes, such as a statement kind that effects do not accept or an unknown column, are reported then. The SQL inside a function effect is all checked when the effect runs.

### `ctx.bthread(name, queryName, fn, options)`

Defines a contextual b-thread. There is one live copy per result of the query, and `fn(seed)` runs in each.

* **Arguments:** `name`, a string; `queryName`, the name of a query that was defined before; `fn`, a function of the seed; `options` (optional), `{endWithContext: false}`. The default is `true`.
* **Returns:** nothing.
* **Errors:** the name is already used by a contextual b-thread; the query is not defined; `queryName` is not a string or `fn` is not a function.

## Reads

The reads return [read-only rows](#seeds-and-rows).

### `ctx.runQuery(name)`

* **Arguments:** the name of a named query. Named queries take no parameters. A single word is taken as a query name.
* **Returns:** an array of rows.
* **Errors:** there is no query of that name; parameters were given.

### `ctx.runQuery(selectSql, params)`

* **Arguments:** one `SELECT`, `WITH`, `VALUES` or `TABLE` statement; `params` (optional), an object with the parameter values.
* **Returns:** an array of rows, in the [order of results](sql-rules.md#order-of-results).
* **Errors:** the statement is not a single read; a parameter without a value; two result columns with the same name.

In a function effect, `ctx.runQuery` sees the changes the effect has made so far. It cannot be called while an SQL effect is applied, for example from a getter in the event data; use a function effect to read.

### `ctx.isActive(seed)`

* **Arguments:** the seed of a live copy.
* **Returns:** whether the seed's result is still in the context. In a function effect it answers for the moment the event was selected, even after the effect deleted the row.
* **Errors:** the argument is not a seed.

### `ctx.freeze(seedOrRow)`

* **Arguments:** a seed or a row.
* **Returns:** a read-only copy of the current values, which never changes.
* **Errors:** the argument is neither a seed nor a row; the seed's result is no longer in the context.

## The `db` object

`db` is the first argument of a function effect. It can be used only while that effect runs.

### `db.query(sql, params)`

* **Arguments:** one `SELECT`, `WITH`, `VALUES` or `TABLE` statement; `params` (optional). It takes a statement, not the name of a named query; use `ctx.runQuery(name)` for that.
* **Returns:** an array of rows, which includes the changes the effect has made so far.
* **Errors:** the statement is not a single read; a parameter without a value; two result columns with the same name. Outside a function effect: `db is available only inside an effect function`. A `db` object that was kept from an effect and is used afterwards: `db can be used only while its effect runs`.

### `db.exec(sql, params)`

Changes the context.

* **Arguments:** one or more `INSERT`, `UPDATE`, `DELETE` or `MERGE` statements; `params` (optional).
* **Returns:** the number of changed rows.
* **Errors:** another kind of statement; a parameter without a value; the statement fails. Outside a function effect: `db is available only inside an effect function`. A `db` object that was kept from an effect and is used afterwards: `db can be used only while its effect runs`.

## Effects

* An effect runs once for each selected event that has its name. Events without an effect do not touch the context.
* One effect is one transaction. If an SQL statement of an SQL effect fails, or a function effect throws an error that it does not catch, the context is unchanged and the run reports an error; verification reports a violation. Inside a function effect, a call that throws leaves the context as it was before the call (a `db.exec` of several statements changes all or nothing), so the function may catch the error and go on: a caught error has no further effect. Only a Java `Error`, or a failure to undo what a call changed, fails the effect although it was caught.
* A failed `bp.ASSERT` in a function effect that the effect does not catch is a failed assertion, not an error: the context is unchanged, the run stops and tells its listeners of the failed assertion (`assertionFailed`), and verification reports a failed assertion with the trace.
* Effects must be deterministic: no clock, no random numbers, in JS or in SQL.
* A function effect gets its own copy of the event. Changing the event, or the plain objects and arrays in its data, has no effect outside the function; other values, such as rows and seeds, are not copied. An event that is an instance of a Java subclass of `BEvent` and whose data is a plain JS object or array arrives in a function effect as a plain `BEvent` with the same name and a copy of the data, so the subclass's own members are not available there. Only when the data needs no copy is the subclass instance itself passed; an effect must not change it.

A function effect from the [SampleProgram](https://github.com/bThink-BGU/COBPjs/tree/develop/src/test/resources/SampleProgram) example:

```js
ctx.effect('doB', function (db, e) {
  // a function and not an SQL string, since which statement runs depends on what it reads
  const small = db.query(`SELECT id FROM b WHERE NOT done AND hahaData < 5`)
  if (small.length > 0) {
    db.exec(`UPDATE b SET done = TRUE WHERE hahaData < 5`)
  } else {
    db.exec(`UPDATE b SET done = TRUE`)
  }
})
```

## Live copies

* There is one live copy per result. Results in the initial data get theirs when the program starts. A later copy starts in the same step as the effect that created the result, and sees the updated context at once. A change to a column that is not part of the identity keeps the same copy.
* When the result leaves, the copy is ended, without being woken, even if it requested or waited for that event. If it set an interrupt handler (`bp.setInterruptHandler`), the handler runs. B-threads forked by the copy (`bp.fork()`) end with it.
* Only the net change of an effect counts: a result that leaves and returns within one effect changes nothing.
* A copy whose function returned is not restarted while its result stays.
* With `endWithContext: false` the copy keeps running, and a result that returns starts a second copy. BPjs merges two copies that are in the same state into one.

## Seeds and rows

* A seed is a read-only row that shows the current values of its result, also after the program state was copied or serialized. `ctx.freeze(seed)` gives a copy that does not change.
* If the result has left the context (`endWithContext: false`), the identity columns are still readable, reading another column is an error, and `ctx.isActive(seed)` is `false`.
* Inside an effect, a seed reached through the event's data shows the values it had when the event was selected.
* The rows returned by `ctx.runQuery` and `db.query` are copies. Assigning to a column of a row or a seed is an error.
* A row has its columns under the names written in `CREATE TABLE`, or under the `AS` alias. The names are case-sensitive in JS.

## Regular b-threads and helper functions

Regular b-threads are plain BPjs b-threads and live next to the contextual ones. They read the context with `ctx.runQuery`, and change it only by requesting an event that has an effect.

`sync`, `bthread`, `Event` and `EventSet` are short forms of the `bp` calls. `sync` is a plain BPjs sync that adds the b-thread's `request`, `waitFor`, `block` and `interrupt` stack in `bp.thread.data`. `bp.sync` and `bp.registerBThread` can be used too, but `sync` fails in a b-thread that was registered with `bp.registerBThread`: use `bp.sync` there, or register the b-thread with `bthread`.
