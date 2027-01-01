# Benchmarks: the SQL context against the old implementation

"Old" is `master` (`86f82df`): context entities in the BPjs store, queries as JS predicates. "New" is the
SQL context at `cd01109`, with the benchmark added on top (no change under `src/main`).

## Summary

- `ttt-verify`: new takes 59.2 s and old 74.5 s. New explores fewer states, and is **slower per state**:
  19.1 ms against 14.3 ms.
- Event execution (`ring-N;run`): new takes less time at N = 100 and N = 1000. At N = 10 the two are within
  the spread of the single runs.
- The old verifier does not explore `ring-N` correctly, and does not finish `hotcold-verify` in 10 minutes, so
  there is **no verification comparison for any program that has effects**.
- 81% of the profile samples of the new `ttt-verify` are in BPjs serialization and state copying, and 0.5% in
  H2 and the context engine together. TicTacToe has no effects, so this says nothing about their cost.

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

The two sides therefore differ in more than the context layer. In particular, the BPjs of the new side keeps
verification states in a packed form (`SavedStates`), which BPjs 0.13.0 does not have.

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
- The old `ring` and HotCold effects change entity objects in place; the new ones run SQL.

## Results

Times are in milliseconds. "Runs" are the three timed runs, without the warm-up.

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

### TicTacToe verdicts

Both implementations explore TicTacToe to the end and find **no failed assertion**: no game in which X wins,
and none in which O misses a win. The state counts differ, and are not expected to match, since the old side
has manager b-threads. How much of the difference they account for was not investigated.

### What could not be measured

**Old `ring-N;verify`.** The old verifier applies the effect of `advance` only once along a path. Printing from
the effect and from each state of the `ring-10` verification gives (shortened):

```
state 1: active=room0, live copy of room0
effect applied
state 2: active=room1, live copy of room1
state 3: active=room1, no live copy
```

The second `advance` is selected, but its effect is not applied, and the exploration ends. The times in the
table are those of exploring 3 states and must not be compared with the new side's. The same program does
apply every effect in `run` mode: each live copy requests `advance` once, and all 10·N events are selected.
The cause was not investigated.

**Old `hotcold-verify`.** It did not finish in 10 minutes. HotCold also has effects, so the problem above may
be involved; this was not checked.

## Where the new `ttt-verify` spends its time

One run without warm-up was recorded with JDK Flight Recorder (`settings=profile`, a Java sample every 10 ms,
stack depth 2048). It took 63.2 s. There are **5228 execution samples**, none with a truncated stack. Each
sample counts once, for the first category of this table that occurs anywhere in its stack (frames of the
benchmark program itself are ignored):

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

TicTacToe's context never changes, so after start-up the database has next to nothing to do. The largest share
of the time is in BPjs's saving and restoring of states (`SavedStates`). It is a plausible reason for the higher
time per state than on the old side, whose BPjs has no such code, but that was not measured: the old run was not
profiled, and the new context layer was not run on the old BPjs.

Not measured: a breakdown for any case with effects (`ring-N`), where the database is reloaded and queried
during the exploration, and memory use.

## Reproducing

New side:

```powershell
mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark" "-Dexec.classpathScope=test"
```

The output is one line per case, `case;mode;states;edges;millis`; lines that start with `#` give the single
runs. In `run` mode there are no states, and "edges" is the number of events. To run one case in the current
JVM, add `"-Dexec.args=ring-100 run"`, and `once` to run it a single time.

Old side: see `benchmarks/old/README.md`.

The profile was recorded by running the benchmark class directly, with the test class path:

```powershell
java "-XX:FlightRecorderOptions=stackdepth=2048" "-XX:StartFlightRecording=filename=ttt.jfr,settings=profile" -cp <test class path> il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark ttt-verify verify once
```
