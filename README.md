# COBPjs

[![](https://jitpack.io/v/bThink-BGU/COBPjs.svg)](https://jitpack.io/#bThink-BGU/COBPjs) [![Documentation](https://github.com/bThink-BGU/COBPjs/actions/workflows/docs.yml/badge.svg)](https://bthink-bgu.github.io/COBPjs/)

A JavaScript-based library for [Context-Oriented Behavioral Programming (COBP)](https://www.sciencedirect.com/science/article/pii/S095058492030094X), built on [BPjs](https://github.com/bThink-BGU/BPjs).

The context of a program is an in-memory SQL database (H2). The program defines it, queries it and changes it with SQL from its JavaScript files. B-threads can be bound to a named query: there is then one live copy of the b-thread for every result of the query.

**Documentation: https://bthink-bgu.github.io/COBPjs/**

## Example

`dal.js`, the data:

```js
ctx.schema(`
  CREATE TABLE room(id VARCHAR PRIMARY KEY, light BOOLEAN);
  CREATE TABLE person(id VARCHAR PRIMARY KEY, room VARCHAR)
`)
ctx.populate('room', [{id: 'kitchen', light: false}])
ctx.populate('person', [{id: 'dana', room: null}])

// one result for every person who is in a room
ctx.query('Occupied', `
  SELECT r.id AS room, p.id AS person
  FROM room r JOIN person p ON p.room = r.id
`)

// effects: :room and :person are read from the event's data
ctx.effect('enter', `UPDATE person SET room = :room WHERE id = :person`)
ctx.effect('light on', `UPDATE room SET light = TRUE WHERE id = :room`)
```

`bl.js`, the behavior:

```js
// contextual: one live copy per result of Occupied, with the result as its seed
ctx.bthread('light for a visitor', 'Occupied', function (visit) {
  sync({request: Event('light on', {room: visit.room})})
})

// a regular BPjs b-thread
bthread('visitor', function () {
  sync({request: Event('enter', {person: 'dana', room: 'kitchen'})})
})
```

When `enter` is selected, its effect runs at once, before any b-thread continues. `Occupied` then has one result, so a live copy of `light for a visitor` starts and requests `light on`.

The [tutorial](https://bthink-bgu.github.io/COBPjs/tutorial/) builds a fuller version of this example step by step.

## Getting started

COBPjs 0.7.0 is built from source. It needs Java 25 or later, Maven, and the BPjs build `0.15.0-cobp-step` (branch `266-bthread-done-and-handler-errors` of BPjs) in your local Maven repository, until the code COBPjs needs is part of a BPjs release. The `versions:set` command renames the build, because the branch carries the version number of the released BPjs 0.15.0, which lacks what COBPjs needs.

```powershell
git clone -b 266-bthread-done-and-handler-errors https://github.com/bThink-BGU/BPjs.git
cd BPjs
mvn -B -q versions:set "-DnewVersion=0.15.0-cobp-step" "-DgenerateBackupPoms=false"
mvn install "-Dmaven.test.skip=true"
```

Then, from a clone of this repository, run or verify a program:

```powershell
mvn -q compile exec:java "-Dexec.args=dal.js bl.js"
mvn -q compile exec:java "-Dexec.args=--verify dal.js bl.js"
```

To use COBPjs from your own project, run `mvn install` here and add the dependency:

```xml
<dependency>
    <groupId>com.github.bthink-bgu</groupId>
    <artifactId>COBPjs</artifactId>
    <version>0.7.0</version>
</dependency>
```

The releases up to 0.6.15, including those on JitPack, have an earlier API; see [Migrating from the old API](https://bthink-bgu.github.io/COBPjs/migration/). More on building and running: [Getting started](https://bthink-bgu.github.io/COBPjs/getting-started/).

## Documentation

* [Getting started](https://bthink-bgu.github.io/COBPjs/getting-started/): build, run from Java or from the command line.
* [Tutorial](https://bthink-bgu.github.io/COBPjs/tutorial/): a program built step by step.
* [API reference](https://bthink-bgu.github.io/COBPjs/reference/api/) and [SQL rules](https://bthink-bgu.github.io/COBPjs/reference/sql-rules/).
* [Verification and serialization](https://bthink-bgu.github.io/COBPjs/verification/).
* [Limits and pitfalls](https://bthink-bgu.github.io/COBPjs/pitfalls/).
* [Performance](https://bthink-bgu.github.io/COBPjs/performance/), with the measurements in [docs/benchmarks.md](docs/benchmarks.md).
* [About](https://bthink-bgu.github.io/COBPjs/about/): version, links to papers, talks and example programs.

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

## License

COBPjs is open sourced under the [MIT license](http://www.opensource.org/licenses/mit-license.php). If you use it in a system, please provide a link to this page somewhere in the documentation/system about section. COBPjs uses [BPjs](https://github.com/bThink-BGU/BPjs) and the [Mozilla Rhino](https://developer.mozilla.org/en-US/docs/Mozilla/Projects/Rhino) JavaScript engine.
