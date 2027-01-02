# SQL rules

The context is an H2 in-memory database. This page says what SQL is accepted where.

| Where | Accepted |
|-------|----------|
| `ctx.schema` | `CREATE` and `ALTER` statements of the kinds listed below. |
| `ctx.query`, `ctx.runQuery(selectSql)`, `db.query` | A single `SELECT`, `WITH`, `VALUES` or `TABLE` statement. |
| SQL effects, `ctx.exec`, `db.exec` | `INSERT`, `UPDATE`, `DELETE` and `MERGE` only (not `TRUNCATE`). |

## Schema

Only these statements are accepted in `ctx.schema`:

* `CREATE TABLE`, also `OR REPLACE` (which does not replace a table that exists), `CACHED` or `MEMORY`.
* `CREATE INDEX`, also `UNIQUE`, with or without `NULLS DISTINCT`, `NULLS NOT DISTINCT` or `NULLS ALL DISTINCT`, and `HASH` or `SPATIAL`.
* `CREATE VIEW`, also `OR REPLACE`, `FORCE`.
* `ALTER TABLE`, `ALTER INDEX` and `ALTER VIEW`.

Materialized views are not allowed.

## Primary keys

Every table has a primary key. The program supplies its own ids.

## Values

Values are booleans, numbers, strings and `null`. Reading a value of another type (`DATE`, `TIMESTAMP`, `CLOB`, ...) is an error, at start if the initial data has one.

A row has its columns under the names written in `CREATE TABLE`, or under the `AS` alias. The names are case-sensitive in JS.

## Named queries

* A named query selects the primary-key columns of every table that one of its result columns comes from. These columns are the identity of a result. Tables that only filter need not be selected.
* A self-join selects the key once per side, under different names:

```js
ctx.query('Roommates', `
  SELECT a.id AS person1, b.id AS person2
  FROM person a JOIN person b ON a.room = b.room AND a.id < b.id
`)
```

* Views, subqueries and common table expressions in `FROM` cannot supply identity columns. A pure aggregate such as `SELECT COUNT(*) FROM person` has no identity, so it cannot be a named query; pass it to `ctx.runQuery` instead.
* Two results with the same identity are an error, also if they exist only in the middle of an effect that reads the query.
* Named queries take no parameters.

## Order of results

* Every read, of a named query or of a statement, gives the rows in the query's own order. If the words `ORDER BY` appear in the statement (also in a subquery or a window function, but not in a string literal or a comment), that is the order in which the database returns them; otherwise the rows are sorted by all their columns.
* Rows that an `ORDER BY` leaves tied follow the order in which the database holds the tables. During a function effect that is not yet the order it will have after the effect, so tied rows can come in another order there.
* Live copies start in the order of their identities, whatever the order of the query.

## Parameters

* `:x` reads `x` from the parameter object. A dotted path such as `:from.row` reads nested data.
* In an SQL effect the parameter object is the event's data. If the data is a single value, it is `:data`.
* A parameter that has no value is an error. `null` is SQL `NULL`.

## Effects

* Effects, `ctx.exec` and `db.exec` accept only `INSERT`, `UPDATE`, `DELETE` and `MERGE` (not `TRUNCATE`).
* One effect is one transaction. If an SQL statement of an SQL effect fails, or a function effect throws an error that it does not catch, the context is unchanged and the run reports an error; verification reports a violation. A failed `bp.ASSERT` in a function effect is [a failed assertion instead](api.md#effects). Inside a function effect, a call that throws leaves the context as it was before the call, so a caught error has no further effect.
* Effects must be deterministic: no clock, no random numbers, in JS or in SQL.

## Rejected

| What | Why |
|------|-----|
| Identity (auto-increment) columns and sequences | Their counters are not part of the context's state, so the program supplies its own ids. |
| Invisible columns and triggers | Rewriting a table would lose the values of invisible columns and fire triggers. |
| Synonyms, user-defined functions and aggregates | A query must name every table it reads, or its cached results would not be known to be outdated. |
| Temporary tables, linked tables and tables outside the default schema | Only the ordinary tables of the default schema are part of the state. |
| Materialized views | Their content does not follow their source tables. |
| Session variables (`@x`), `_ROWID_`, and the data change delta tables `FINAL TABLE`, `NEW TABLE` and `OLD TABLE` | They would let state that is not part of the context reach the program. |

The last row applies to every statement. The same text inside a string literal or a comment is fine.

### Braces, control characters and numbers

* `{` and `}` are allowed only inside ordinary `'...'` string literals, `"..."` quoted identifiers and comments. SQL that has a nested block comment (a `/* ... */` comment with another `/*` in it) may have no brace at all, not even there: remove the nesting of the comment or the braces. Braces are rejected everywhere else, also in dollar-quoted strings (`$$...$$`) and backtick-quoted names: the JDBC escape syntax, such as `{d '2020-01-01'}`, is not supported (write `DATE '2020-01-01'`).
* Also rejected outside string literals, quoted identifiers and comments: the control characters U+0000 to U+0008 and U+000E to U+001B.
* A number stands alone. H2's forms are accepted: decimal integers and decimals with an optional exponent (`12`, `1.5`, `.5`, `1.`, `1e10`), hexadecimal, binary and octal integers (`0x1F`, `0b101`, `0o17`), `_` between digits (`1_000`) and `L` after an integer (`2L`). No letter, digit, `_` or `$` may follow a number, so `x=1and y=2` is rejected. A parameter (`:name` or `?`) may not be followed by `$`.

## What the checks are for

The checks on SQL text exist to catch mistakes: a statement that would keep state outside the context, or change the context outside an effect. They are not a sandbox. They read the text with their own scanner, and SQL written so that H2 reads it differently can get past them; a program that does this is no longer verified soundly. Treat the SQL of a program as you treat its JavaScript: as trusted code.
