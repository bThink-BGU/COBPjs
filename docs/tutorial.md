# Tutorial

This tutorial builds one program step by step. A person enters a room and leaves it, and the light should be on only while somebody is there. The result is the [complete example](index.md#a-complete-example) of the front page.

The program lives in two files, `dal.js` (data) and `bl.js` (behavior). Create them in the root folder of a clone of the repository. After each step you can run the program from that folder:

```powershell
mvn -q compile exec:java "-Dexec.args=dal.js bl.js"
```

See [Getting started](getting-started.md) for the setup.

## Step 1: schema and initial data

Put the tables and their first rows in `dal.js`. Every table needs a primary key.

```js
ctx.schema(`
  CREATE TABLE room(id VARCHAR PRIMARY KEY, light BOOLEAN);
  CREATE TABLE person(id VARCHAR PRIMARY KEY, room VARCHAR)
`)

ctx.populate('room', [{id: 'kitchen', light: false}, {id: 'study', light: false}])
ctx.populate('person', [{id: 'dana', room: null}])
```

## Step 2: a regular b-thread

Put a plain BPjs b-thread in `bl.js`:

```js
bthread('visitor', function () {
  sync({request: Event('enter', {person: 'dana', room: 'kitchen'})})
  sync({request: Event('leave', {person: 'dana', room: 'kitchen'})})
})
```

The program selects `enter` and then `leave`. Neither event has an effect yet, so the context does not change.

## Step 3: effects with parameters

An effect says what selecting an event does to the context. Add to `dal.js`:

```js
// effects written as SQL: :room and :person are read from the event's data
ctx.effect('enter', `UPDATE person SET room = :room WHERE id = :person`)
ctx.effect('light on', `UPDATE room SET light = TRUE WHERE id = :room`)
```

```js
ctx.effect('leave', `UPDATE person SET room = NULL WHERE id = :person`)
```

`:room` and `:person` take the values of `room` and `person` in the event's data. Now `enter` moves Dana into the kitchen and `leave` moves her out. Nothing requests `light on` yet.

## Step 4: a named query

A named query has a name, and selects the primary key of each table its columns come from. Add one to `dal.js`:

```js
ctx.query('Present', `SELECT id, room FROM person WHERE room IS NOT NULL`)
```

A b-thread can read it with `ctx.runQuery`. Add this to `bl.js`:

```js
bthread('report', function () {
  while (true) {
    sync({waitFor: bp.all})
    bp.log.info('in a room: {0}', ctx.runQuery('Present').length)
  }
})
```

The log shows `in a room: 1` after `enter` and `in a room: 0` after `leave`.

## Step 5: a join query and a contextual b-thread

The light is a property of the room, so the program wants, for every person who is in a room, also the room's light. Replace the query `Present` and the b-thread `report` with the following. First, in `dal.js`, a join query:

```js
// a join: one result for every person who is in a room
ctx.query('Occupied', `
  SELECT r.id AS room, p.id AS person, r.light
  FROM room r JOIN person p ON p.room = r.id
`)
```

Then, in `bl.js`, a b-thread that is bound to it:

```js
// contextual: one live copy per result of Occupied, with the result as its seed
ctx.bthread('light for a visitor', 'Occupied', function (visit) {
  sync({request: Event('light on', {room: visit.room})})
})
```

The query must be defined before the b-thread that is bound to it, which is the case when `dal.js` is loaded first. The identity of a result of `Occupied` is the pair of keys `r.id` and `p.id`.

When `enter` is selected, its effect runs, `Occupied` gets one result, and a live copy starts with that result as `visit`. The copy requests `light on`. The visitor requests `leave` at the same time, so either event may be selected first. If `leave` is selected first, the result leaves the query and the live copy is ended without being woken.

## Step 6: a regular b-thread that checks the context

A regular b-thread can live next to the contextual ones. Add this one to `bl.js`:

```js
bthread('no light in an empty room', function () {
  while (true) {
    sync({waitFor: bp.all})
    let wasted = ctx.runQuery(`
      SELECT id FROM room r
      WHERE light AND NOT EXISTS (SELECT * FROM person p WHERE p.room = r.id)`)
    bp.ASSERT(wasted.length == 0, 'A light is on in an empty room')
  }
})
```

Now verify the program:

```powershell
mvn -q compile exec:java "-Dexec.args=--verify dal.js bl.js"
```

Verification finds the failed assertion `A light is on in an empty room`, with the trace `enter`, `light on`, `leave`: nothing turns the light off.

## Step 7: a function effect

Turning the light off depends on who else is in the room, so this effect needs logic. Replace the SQL effect of `leave` in `dal.js` (there is one effect per event name) with a function:

```js
// an effect written as a function, for when there is logic
ctx.effect('leave', function (db, e) {
  db.exec(`UPDATE person SET room = NULL WHERE id = :person`, e.data)
  const others = db.query(`SELECT id FROM person WHERE room = :room`, e.data)
  if (others.length == 0) {
    db.exec(`UPDATE room SET light = FALSE WHERE id = :room`, e.data)
  }
})
```

`db.query` sees the change that `db.exec` just made, and the whole effect is one transaction. Verification now finds no violation.

## Step 8: a live seed, `ctx.freeze` and `endWithContext: false`

Add a second contextual b-thread to `bl.js`:

```js
// endWithContext: false keeps the live copy after its result left the context
ctx.bthread('visit log', 'Occupied', function (visit) {
  const arrived = ctx.freeze(visit)
  sync({waitFor: Event('light on', {room: visit.room})})
  bp.log.info('light is {0}, on arrival it was {1}', visit.light, arrived.light)
  sync({waitFor: Event('leave', {person: visit.person, room: visit.room})})
  bp.log.info('{0} left, visit still in the context: {1}', visit.person, ctx.isActive(visit))
}, {endWithContext: false})
```

* `visit` is live: it shows the current values of its result. `arrived` is a frozen copy and keeps the values of the moment it was made.
* With `endWithContext: false` the copy is not ended when its result leaves the context. The identity columns (`visit.room`, `visit.person`) stay readable, `visit.light` would then be an error, and `ctx.isActive(visit)` is `false`.

If `light on` is selected before `leave`, the log shows:

```text
[BP][Info] light is true, on arrival it was false
[BP][Info] dana left, visit still in the context: false
```

If `leave` is selected first, `light on` is not selected at all, so this copy stays waiting and logs nothing.

The program is now the [complete example](index.md#a-complete-example). Read on with the [API reference](reference/api.md), [verification](verification.md) and [pitfalls](pitfalls.md).
