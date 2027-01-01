# COBPjs

COBPjs is a JavaScript-based library for [Context-Oriented Behavioral Programming (COBP)](https://www.sciencedirect.com/science/article/pii/S095058492030094X), built on [BPjs](https://github.com/bThink-BGU/BPjs).

The context of a program is an in-memory SQL database (H2). The program defines it, queries it and changes it with SQL from its JavaScript files. B-threads can be bound to a named query: there is then one live copy of the b-thread for every result of the query.

A COBP program usually includes at least two files:

* `dal.js`: the context schema, the initial data, the queries and the effects.
* `bl.js`: the behaviors.

If you are not familiar with the COBP paradigm, start with the [COBP paper](https://www.sciencedirect.com/science/article/pii/S095058492030094X).

## A complete example

A person enters a room and leaves it. The light should be on only while somebody is there.

`dal.js`:

```js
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
```

`bl.js`:

```js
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
```

What happens:

* When `enter` is selected its effect runs at once, before any b-thread continues. `Occupied` now has one result, so each contextual b-thread gets a live copy, in the same step.
* Then `light on` and `leave` are both requested, and either may be selected first.
* When `leave` removes the result, the live copy of `light for a visitor` is ended without being woken. The one of `visit log` stays.
* `visit` is live: `visit.light` is `true` once `light on` was selected. `arrived` is a frozen copy and stays `false`.

Verification explores both orders and finds no violation. Without the light handling in `leave`, that is with

```js
ctx.effect('leave', `UPDATE person SET room = NULL WHERE id = :person`)
```

it reports the failed assertion `A light is on in an empty room`, with the trace `enter`, `light on`, `leave`.

## What the library guarantees

* The effect of an event runs right after the event is selected, and before any b-thread continues.
* The context is part of the program state, so BPjs [verification and serialization](verification.md) work. Reading a serialized snapshot in another b-program needs [portable snapshots](verification.md#serialization-and-portable-snapshots).

## Where to go next

* [Getting started](getting-started.md): build COBPjs and run a program.
* [Tutorial](tutorial.md): the example above, step by step.
* [API reference](reference/api.md) and [SQL rules](reference/sql-rules.md).
* The [COBP paper](https://www.sciencedirect.com/science/article/pii/S095058492030094X) and the [BPjs project](https://github.com/bThink-BGU/BPjs).

## How to cite

If you use COBPjs or COBP in academic work, please cite the paper:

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

The entry for citing the repository itself is on the [About](about.md#how-to-cite) page.
