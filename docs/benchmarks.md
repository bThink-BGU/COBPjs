# Benchmarks: the SQL context against the old implementation

"Old" is `master` (`86f82df`): context entities in the BPjs store, queries as JS predicates. "New" is the
SQL context at `cd01109`, with the benchmark added on top (no change under `src/main`).

## Summary

**Under verification, the old implementation does not recognise states it has visited, and on programs with
effects it applies only the first effect of a path.** Its state counts are therefore nodes of an unrolled tree, and
its verification results on programs with effects are not comparable with anything. The only like-for-like
verification comparison with the old implementation is TicTacToe's time per transition, and there the **new side
is slower**: 18.7 ms against 14.3 ms. The old HotCold and ring verification results are not a speed comparison
at all. See "The old verifier" below.

- `ttt-verify`: new takes 59.2 s and old 74.5 s. The lower total comes from exploring fewer nodes, not from
  faster steps. With two temporary changes to the old code that remove the two problems above, both sides
  explore the same 3094 states and 3165 edges, and **the new side is slower in total**: 59.2 s against 51.1 s.
- Event execution (`ring-N;run`): new takes less time at N = 100 and N = 1000. At N = 10 the two are within
  the spread of the single runs.
- In profiles of the new side, BPjs serialization and state copying has 81% of the samples of `ttt-verify` and
  83% of those of `ring-1000;verify`; H2 and the context engine together have 0.5% and 2.1%.

## Machine

- AMD Ryzen 9 5900X (12 cores, 24 logical processors), 128 GB RAM.
- Windows 11 Pro 10.0.26300, power plan "Balanced".
- Java HotSpot 25.0.5.1 LTS, default options (G1, maximum heap about 30 GiB), Maven 3.10.3.
- A desktop machine that was not reserved for the measurement: other programs may have been running.

## Libraries

| | BPjs | Rhino | H2 |
|-|------|-------|----|
| Old | 0.13.0 | 1.8.0 | none |
| New | 0.15.0-cobp-hook | 1.9.1 | 2.2.224 |

The two sides therefore differ in more than the context layer. Both BPjs versions copy a snapshot by serialization
on every transition of a verification. BPjs 0.13.0 lacks the packed form (`SavedStates`) in which the BPjs of the new
side keeps the states.

## Cases and settings

The same on both sides:

- Each case and mode runs in a JVM of its own: one warm-up run, then three runs, and the **median** of the
  three is reported. A case whose first run takes more than 2 minutes is run once. A single run is stopped
  after 10 minutes.
- The time of a run covers creating the b-program (and with it the context) and verifying or running it. On
  the new side it also covers closing it.
- Verification: `DfsBProgramVerifier`, maximum trace length 2000, the default visited-state store
  (`BProgramSnapshotVisitedStateStore`, whose implementation differs between the BPjs versions), and a progress
  listener that records the number of states.
- Inspections: the default set, except for `ttt-verify`, which inspects failed assertions only. With the
  default set the verifier stops at the deadlock at the end of the first game.
- Event selection: `PrioritizedBSyncEventSelectionStrategy` for `ttt-verify`, otherwise
  `SimpleEventSelectionStrategy`, with seed 1 in `run` mode.

The cases:

- `ttt-verify`: TicTacToe with its simulated X player.
- `hotcold-verify`: HotCold.
- `ring-N`: N rooms, exactly one active; the event `advance` moves the activity to the next room; a contextual
  b-thread on the active room requests `advance`; N other b-threads wait for an event that never occurs.
  `verify` is a full verification, `run` executes 10·N events.

The programs are each written in the API of their side:

- The old TicTacToe keeps the cells of lines and forks inside entities; the new one keeps them in tables. The old
  contextual b-threads are started and maintained by one manager b-thread each; the new ones have none. Neither
  version defines an effect.
- One line of the old TicTacToe's `verification.js` was changed for the measurement: the simulated X player
  requests `Event("X", cell.location)` instead of `Event("X", cell)`, so that it requests the events that the
  game's b-threads wait for.
- The old `ring` and HotCold effects change entity objects in place; the new ones run SQL.

## Results

Times are in milliseconds. "Runs" are the three timed runs, without the warm-up. The old side is the unchanged
implementation (apart from the line above); its verification state counts are tree nodes.

| Case | Mode | Old median | Old runs | New median | New runs |
|------|------|-----------:|----------|-----------:|----------|
| ttt-verify | verify | 74509 | 76457, 74509, 73049 | 59207 | 59557, 58990, 59207 |
| hotcold-verify | verify | did not finish in 10 min | | 378 | 424, 378, 318 |
| ring-10 | verify | not comparable (3 states) | 44, 34, 30 | 89 | 116, 89, 81 |
| ring-10 | run | 142 | 183, 142, 114 | 117 | 155, 117, 95 |
| ring-100 | verify | not comparable (3 states) | 92, 67, 51 | 898 | 899, 898, 756 |
| ring-100 | run | 1901 | 1901, 1977, 1566 | 694 | 965, 694, 566 |
| ring-1000 | verify | not comparable (3 states) | 279, 236, 239 | 65582 | 66865, 65582, 65483 |
| ring-1000 | run | 122700 (one run) | | 30154 | 30765, 29817, 30154 |

The old `ring-1000;run` is a single run in a cold JVM, because it took more than 2 minutes. The warm-up run of
the new side, which is the comparable figure, took 35404 ms.

States and edges:

| Case (verify) | Old states / edges | New states / edges |
|---------------|--------------------|--------------------|
| ttt-verify | 5218 / 5217 | 3094 / 3165 |
| hotcold-verify | 12526 states when stopped (12337 in an earlier trial) | 34 / 103 |
| ring-10 | 3 / 2 (10 states expected) | 10 / 10 |
| ring-100 | 3 / 2 (100 states expected) | 100 / 100 |
| ring-1000 | 3 / 2 (1000 states expected) | 1000 / 1000 |

Runs of under a second vary by tens of percent between repetitions; read those rows as orders of magnitude.

Per transition (median time divided by edges), `ttt-verify` takes 18.7 ms on the new side (59207 / 3165) and
14.3 ms on the old side (74509 / 5217).

On the new side `ring-100;verify` takes 898 ms for 100 states and `ring-1000;verify` 65582 ms for 1000, about 9 ms
and 66 ms per state. The number of b-threads grows tenfold too. The profile below shows where the time goes at
N = 1000; N = 100 was not profiled, so why the cost per state grows was not measured.

### TicTacToe verdicts

Both implementations explore TicTacToe to the end and find **no failed assertion**: no game in which X wins,
and none in which O misses a win.

## The old verifier

### What small programs show

Run on the unchanged old code with `benchmarks/old/OldStateMatching.java`. The first two programs define no
query and no effect, and are also run without the context layer, as plain BPjs 0.13.0 programs:

| Program | With the old context layer (states / edges) | Without it |
|---------|---------------------------------------------|------------|
| `independent.js`: three b-threads, each requesting its own event once | 11 / 15 | 8 / 12 |
| `cycle.js`: a cycle of two states, trace limit 50 | 50 / 49 | 2 / 2 |
| `ring.js` with 5 rooms (5 states expected) | 3 / 2 | |

- With the context layer, states that have running b-threads are not recognised when reached again. `independent`
  follows all 15 transitions of the tree of event orders (its 11 states are the 10 nodes before the ends, and the
  six ends, where no b-thread is left, counted once), and `cycle` is unrolled up to the trace limit.
- The same shows in `ttt-verify`: 5218 states and 5217 edges, so no transition reached a known state. The new side
  has 3165 edges for 3094 states.
- `ring` stops after three states. Printing from the effect and from each state of `ring-10` gives (shortened):

```
state 1: active=room0, live copy of room0
effect applied
state 2: active=room1, live copy of room1
state 3: active=room1, no live copy
```

The second `advance` is selected, but its effect is not applied. In `run` mode every effect is applied: each live
copy requests `advance` once, and all 10·N events are selected.

### The causes

Both are in `ContextProxy` on `master`. The b-program holds one instance of it in its global scope (`ctx_proxy`),
and BPjs copies that scope along with each snapshot, by serialization, under verification. A run does not copy.

- `ContextProxy` does not define `equals` or `hashCode`. Each explored state has its own copy of it, and the
  copies do not compare equal, so neither do the states.
- `waitForEffect` applies an effect only when the field `effectFinished` is false, and then sets it. The field is
  reset by `resetEffect()`, which `CtxStorageModificationStrategy` calls on the instance it was created with. A
  copy is serialized with the field set and is not reset, so later effects on that path are skipped.

Each was checked by changing `ContextProxy` temporarily, in the throwaway worktree only:

| Change | `independent` | `cycle` | `ring`, 5 rooms |
|--------|---------------|---------|-----------------|
| none | 11 / 15 | 50 / 49 | 3 / 2 |
| `equals` and `hashCode` that make all instances equal | 8 / 12 | 2 / 2 | 3 / 2 |
| `effectFinished` made `transient` | 11 / 15 | 50 / 49 | 2000 / 1999 |
| both | 8 / 12 | 2 / 2 | 5 / 5 |

### The old verifier with both changes

To see what the times would be without these two problems, the benchmark's verification cases were also run with
both changes. **This is modified old code, not the old implementation**, measured in the same way (median of three
runs after a warm-up):

| Case | Old with both changes: states / edges, median ms (runs) | New: states / edges, median ms |
|------|---------------------------------------------------------|--------------------------------|
| ttt-verify | 3094 / 3165, 51082 (47405, 51082, 53169) | 3094 / 3165, 59207 |
| hotcold-verify | 115 / 348, 1385 (1495, 1385, 1221) | 34 / 103, 378 |

- TicTacToe is explored identically, and the new side is slower: 18.7 ms per transition against 16.1 ms.
- HotCold now finishes. The state counts of the two sides differ, which was not investigated, so its times are
  not like-for-like. Which of the two changes lets it finish was not tried.

The unchanged old `hotcold-verify` did not finish in 10 minutes (12526 states by then).

## Where the new side spends its time

### ttt-verify

One run without warm-up was recorded with JDK Flight Recorder (`settings=profile`, a Java sample every 10 ms,
stack depth 2048). It took 63.2 s. There are **5228 execution samples**, none with a truncated stack. Each
sample counts once, for the first category of this list that has a frame anywhere in its stack, by the prefix of
the frame's class name. Frames under `il.ac.bgu.cs.bp.bpjs.context.benchmark.` are ignored.

1. H2 / JDBC: `org.h2.`
2. COBPjs engine outside H2: `il.ac.bgu.cs.bp.bpjs.context.`
3. BPjs serialization and state copying: `il.ac.bgu.cs.bp.bpjs.bprogramio.`, `java.io.ObjectOutputStream`,
   `java.io.ObjectInputStream` (with their nested classes)
4. Rhino: `org.mozilla.javascript.`
5. Other BPjs: `il.ac.bgu.cs.bp.bpjs.`
6. Everything else

| Category | Samples | Share |
|----------|--------:|------:|
| H2 / JDBC (`org.h2`) | 6 | 0.1% |
| COBPjs engine outside H2 | 21 | 0.4% |
| BPjs serialization and state copying (`bprogramio`, Java serialization) | 4239 | 81.1% |
| Rhino (running b-thread code) | 276 | 5.3% |
| Other BPjs | 682 | 13.0% |
| Everything else | 4 | 0.1% |

The 4239 serialization samples, by the BPjs method outside `bprogramio` that led to them:

| Caller | Samples |
|--------|--------:|
| `SavedStates$State.rebuild` | 1777 |
| `SavedStates.of` | 1429 |
| `SavedStates$State.pack` | 652 |
| `ScriptableUtils.jsScriptableObjectHashCode` (and its lambda) | 203 |
| `SavedStates$State.getBytes` | 130 |
| Others | 48 |

Notes:

- Samples are taken of threads running Java code. Time in native code and garbage collection is not in the
  shares; there were 43 collections, with 153 ms of pauses in total.
- 5154 of the samples are on the thread that runs the verifier, and 74 on the b-thread pool.

Counts of the context layer's work, from a second run that timed those methods (`jdk.MethodTiming`):

| What | Count |
|------|------:|
| Events selected (calls of `ContextHook.afterEventSelected`) | 3165 |
| Effects applied (`ContextEngine.applyEffect`) | 0 |
| Database reloads from an image (`ContextDatabase.load`) | 0 |
| Tables read into an image (`ContextDatabase.readTable`) | 4 |
| Tables rewritten in canonical order (`ContextDatabase.reload`) | 3 |
| Queries run on the database (`ContextDatabase.select`) | 46 |

TicTacToe's context never changes, so after start-up the database has next to nothing to do, and this profile
says nothing about the cost of effects.

### ring-1000;verify

One run without warm-up, recorded and counted in the same way. It took 69.7 s. There are **5835 samples**, none
with a truncated stack:

| Category | Samples | Share |
|----------|--------:|------:|
| H2 / JDBC | 55 | 0.9% |
| COBPjs engine outside H2 | 69 | 1.2% |
| BPjs serialization and state copying | 4857 | 83.2% |
| Rhino | 323 | 5.5% |
| Other BPjs | 529 | 9.1% |
| Everything else | 2 | 0.0% |

Of the serialization samples, 2145 were led to by `SavedStates$State.rebuild`, 2072 by `SavedStates.of`, 351 by
`SavedStates$State.pack`, and 289 by other methods. There were 48 garbage collections, with 272 ms of pauses.

## Is the cost per transition from the BPjs build?

The new side's `ttt-verify` was also run with another BPjs jar: the 0.15.0 release with the hook only (B), in
place of the build the new side uses (A). **A and B differ by 17 commits, not only by the packed saved states.**
Only that jar differs on the class path. The two were run alternately, one run each time, without warm-up:

| Run | States / edges | Time (ms) |
|-----|----------------|----------:|
| A, first | 3094 / 3165 | 68203 |
| B, first | 3094 / 3165 | 57165 |
| A, second | 3094 / 3165 | 63036 |
| B, second | 3094 / 3165 | 56253 |

In both pairs B was faster, by 11.0 s and by 6.8 s. So those 17 commits add to the time of this case, and most of
the time remains without them. Which of the commits, and what share belongs to the saved states, was not measured.

Not measured: memory use.

## Reproducing

New side:

```powershell
mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark" "-Dexec.classpathScope=test"
```

The output is one line per case, `case;mode;states;edges;millis`; lines that start with `#` give the single
runs. In `run` mode there are no states, and "edges" is the number of events. To run one case in the current
JVM, add `"-Dexec.args=ring-100 run"`, and `once` to run it a single time.

Old side, including the small programs and the temporary changes: see `benchmarks/old/README.md`.

For the A and B runs, the jar of the 0.15.0 release with the hook was built (not installed) and put in place of
the `0.15.0-cobp-hook` jar on the test class path.

The profiles were recorded by running the benchmark class directly, with the test class path:

```powershell
java "-XX:FlightRecorderOptions=stackdepth=2048" "-XX:StartFlightRecording=filename=ttt.jfr,settings=profile" -cp <test class path> il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark ttt-verify verify once
```

and the same with `ring-1000 verify once`.
