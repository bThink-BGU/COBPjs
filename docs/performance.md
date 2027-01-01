# Performance

## Efficiency notes

* A query that a contextual b-thread is bound to is re-run only after an effect that changed a table it is taken to read. This is decided by the names in the SQL text: a query that names a view is taken to read all tables, and a column or alias that has the name of a table counts as reading that table. In the [complete example](index.md#a-complete-example), `person.room` has the name of the table `room`, so a bound query on `person` that mentions the column is also re-run after `light on`.
* A join is re-run when either table changes. Keeping fast-changing data in a table of its own avoids re-running queries over data that rarely changes.
* Every live copy is a b-thread, and part of every program state. In the profiled verifications most of the time went to copying and serializing states, so keep an eye on the number of live copies.

## Benchmarks against the earlier implementation

The "New" side was measured on 2027-01-01, on the current implementation, which applies effects in the event step of BPjs's storage strategy; the "Old" side's figures are earlier ones and were not measured again. The full results compare the new figures with those of the earlier build, which used a hook in BPjs.

The full results, method and limits are in [docs/benchmarks.md](https://github.com/bThink-BGU/COBPjs/blob/develop/docs/benchmarks.md).

### Conditions

* "Old" is `deprecated-master` (`86f82df`): context entities in the BPjs store, queries as JS predicates. "New" is the SQL context at `15caa9b` (the benchmark is part of the tree).
* AMD Ryzen 9 5900X (12 cores, 24 logical processors), 128 GB RAM, Windows 11 Pro 10.0.26300, Java HotSpot 25.0.5.1 LTS with default options (plus, in the re-measurement, an agent added by security software on the machine), Maven 3.10.3. A desktop machine that was not reserved for the measurement.
* Old: BPjs 0.13.0, Rhino 1.8.0, no H2. New: BPjs 0.15.0-cobp-step (built from BPjs commit `4dab886`), Rhino 1.9.1, H2 2.2.224.
* Each case and mode ran in a JVM of its own: one warm-up run, then three runs, and the median of the three is reported. A case whose first run takes more than 2 minutes is run once. A single run is stopped after 10 minutes.
* The time of a run covers creating the b-program (and with it the context) and verifying or running it. On the new side it also covers closing it.
* Verification: maximum trace length 2000. The inspections are the default set, except for TicTacToe, which inspects failed assertions only.
* Runs of under a second, such as HotCold's 354 ms, vary by tens of percent between repetitions; read them as orders of magnitude.

### Faster

| Case | Old | New |
|------|-----|-----|
| `ring-100`, run (synthetic, 100 rooms) | 1901 ms | 829 ms (about 2.3 times faster) |
| `ring-1000`, run (1000 rooms), comparing one cold run on each side | 122.7 s | 32.3 s (about 3.8 times) |

With 10 rooms the difference is within the spread of the runs.

Verifying programs with effects completes: every ring reaches the expected 10, 100 and 1000 states, and HotCold takes 354 ms. The old verifier stops the rings at 3 states and did not finish HotCold in 10 minutes.

### Not faster

* On TicTacToe verification the new side is slower per transition: 19.4 ms against 14.3 ms. Its lower total (61.4 s against 74.5 s) comes from exploring fewer nodes, not from faster steps.
* With two temporary changes to the old code, both sides reach the same number of states and edges, and the new side is slower in total: 61.4 s against 51.1 s.
* This is one program, and it defines no effect. The two sides run different BPjs and Rhino versions.
* The new side's BPjs build was part of its time when measured on the earlier hook build: on this case that build took 11.0 s and 6.8 s longer than the 0.15.0 release with the hook, in two pairs of cold runs. How much of the gap to the old side the build explains was not measured.

### Not comparable or not measured

* Old verification results on programs with effects, and old state counts, are not comparable, because the old verifier does not recognise visited states and applies only the first effect of a path.
* Among other things, memory use, and the speed of verifying programs with effects against the old side, were not measured (the one HotCold figure from modified old code is not like-for-like).
