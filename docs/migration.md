# Migrating from the old API

Version 0.7.0 has a different API from the releases up to 0.6.15, including those on JitPack. Old programs must be ported. The old implementation is on the branch [`deprecated-master`](https://github.com/bThink-BGU/COBPjs/tree/deprecated-master).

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

External projects that were written before this version expect the earlier API; see [About](about.md#links).
