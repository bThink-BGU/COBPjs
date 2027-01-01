# Benchmarks: the SQL context against the old implementation

The "New" side was measured again on 2027-01-01, on the current implementation, which applies effects in the event
step of BPjs's storage strategy. The "Old" side's figures are the earlier ones, unchanged.

"Old" is `deprecated-master` (`86f82df`): context entities in the BPjs store, queries as JS predicates. "New" is the
SQL context at `15caa9b` (the benchmark is part of the tree).

## Summary

**Clearly better on the new side**

- Executing events: `ring-100;run` takes 829 ms against 1901 ms (about 2.3 times faster). `ring-1000;run` takes
  32.3 s against 122.7 s (about 3.8 times), comparing one cold run on each side. With 10 rooms the difference is
  within the spread of the runs.
- Verifying programs with effects completes: every ring reaches the expected 10, 100 and 1000 states, and HotCold
  takes 354 ms. The old verifier stops the rings at 3 states and did not finish HotCold in 10 minutes.

**Where the new side is not faster**

- **On TicTacToe verification the new side is slower**: 19.4 ms per transition against 14.3 ms. Its lower total
  (61.4 s against 74.5 s) comes from exploring fewer nodes, not from faster steps. With two temporary changes to
  the old code, both sides reach the same number of states and edges, and **the new side is slower in total**:
  61.4 s against 51.1 s.
- This is one program, and it defines no effect.
- The two sides run different BPjs versions (0.13.0 and 0.15.0-cobp-step) and Rhino versions (1.8.0 and 1.9.1).
- The new side's BPjs build was part of its time when measured on the earlier hook build: on this case that build
  took 11.0 s and 6.8 s longer than the 0.15.0 release with the hook, in two pairs of cold runs. How much of the gap
  to the old side the build explains was not measured.

**Not comparable**

- Old verification results on programs with effects, and old state counts, because the old verifier does not
  recognise visited states and applies only the first effect of a path (see "The old verifier").

**Not measured**

- Among other things, memory use, and the speed of verifying programs with effects against the old side (the one
  HotCold figure from modified old code is not like-for-like). See "What was not measured" at the end.

## Machine

- AMD Ryzen 9 5900X (12 cores, 24 logical processors), 128 GB RAM.
- Windows 11 Pro 10.0.26300, power plan "Balanced".
- Java HotSpot 25.0.5.1 LTS, default options (G1, maximum heap about 30 GiB), Maven 3.10.3.
- The JVM options were the defaults, except that security software on the machine adds an agent to the JVM
  (`-agentpath`). It was attached in the recorded runs of this re-measurement and in a JVM started as the timed runs
  were; whether it was attached in the earlier runs, and what it costs, was not checked.
- A desktop machine that was not reserved for the measurement: other programs may have been running.

## Libraries

| | BPjs | Rhino | H2 |
|-|------|-------|----|
| Old | 0.13.0 | 1.8.0 | none |
| New | 0.15.0-cobp-step | 1.9.1 | 2.2.224 |

The new side's BPjs was built from BPjs commit `4dab886`.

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
implementation (apart from the line above); its verification state counts include a state again each time it is
reached.

| Case | Mode | Old median | Old runs | New median | New runs |
|------|------|-----------:|----------|-----------:|----------|
| ttt-verify | verify | 74509 | 76457, 74509, 73049 | 61380 | 62269, 61380, 61029 |
| hotcold-verify | verify | not comparable (did not finish in 10 min) | | 354 | 426, 354, 320 |
| ring-10 | verify | not comparable (3 states) | 44, 34, 30 | 94 | 124, 94, 84 |
| ring-10 | run | 142 | 183, 142, 114 | 140 | 170, 140, 113 |
| ring-100 | verify | not comparable (3 states) | 92, 67, 51 | 1034 | 1132, 1034, 893 |
| ring-100 | run | 1901 | 1901, 1977, 1566 | 829 | 860, 829, 722 |
| ring-1000 | verify | not comparable (3 states) | 279, 236, 239 | 67064 | 67064, 67287, 65475 |
| ring-1000 | run | 122700 (one run) | | 28943 | 28910, 29692, 28943 |

The old `ring-1000;run` is a single run in a cold JVM, because it took more than 2 minutes. The warm-up run of
the new side, which is the comparable figure, took 32328 ms: about 3.8 times less. In `ring-100;run` the new median is
about 2.3 times less than the old one.

States and edges:

| Case (verify) | Old states / edges | New states / edges |
|---------------|--------------------|--------------------|
| ttt-verify | 5218 / 5217 | 3094 / 3165 |
| hotcold-verify | 12526 states when stopped (12337 in an earlier trial) | 34 / 103 |
| ring-10 | 3 / 2 (10 states expected) | 10 / 10 |
| ring-100 | 3 / 2 (100 states expected) | 100 / 100 |
| ring-1000 | 3 / 2 (1000 states expected) | 1000 / 1000 |

Runs of under a second vary by tens of percent between repetitions; read those rows as orders of magnitude.

Per transition (median time divided by edges), `ttt-verify` takes 19.4 ms on the new side (61380 / 3165) and
14.3 ms on the old side (74509 / 5217).

On the new side `ring-100;verify` takes 1034 ms for 100 states and `ring-1000;verify` 67064 ms for 1000, about 10 ms
and 67 ms per state. The number of b-threads grows tenfold too. The profile below shows where the time goes at
N = 1000; N = 100 was not profiled, so why the cost per state grows was not measured.

### Against the hook build

The new side's medians now, and those measured earlier on the hook build (COBPjs at `cd01109`, with the benchmark
added on top, and BPjs `0.15.0-cobp-hook`), in milliseconds:

| Case | Mode | Now | Hook build |
|------|------|----:|-----------:|
| ttt-verify | verify | 61380 | 59207 |
| hotcold-verify | verify | 354 | 378 |
| ring-10 | verify | 94 | 89 |
| ring-10 | run | 140 | 117 |
| ring-100 | verify | 1034 | 898 |
| ring-100 | run | 829 | 694 |
| ring-1000 | verify | 67064 | 65582 |
| ring-1000 | run | 28943 | 30154 |

The two sets were measured at different times on a desktop machine that was not reserved, with BPjs builds that
differ by many commits besides the hook and the step, so small differences cannot be attributed to the change. Among
the rows that take a second or more in both sets, the largest difference is in `ring-1000;run`, 4.0% less now than on
the hook build. The rows around or under a second vary by tens of percent between repetitions; now,
`ring-10;run` is 20% more, `ring-100;run` 19% more and `ring-100;verify` 15% more.

### TicTacToe verdicts

Both implementations explore TicTacToe to the end and find **no failed assertion**: no game in which X wins,
and none in which O misses a win.

## The old verifier

### What small programs show

Run on the unchanged old code with `benchmarks/old/OldStateMatching.java`. The first two programs define no
query and no effect, and are also run without the context layer, as plain BPjs 0.13.0 programs:

| Program | With the old context layer (states / edges) | Without it |
|---------|---------------------------------------------|------------|
| `independent.js`: three b-threads, each requesting its own event once, trace limit 50 | 11 / 15 | 8 / 12 |
| `cycle.js`: a cycle of two states, trace limit 50 | 50 / 49 | 2 / 2 |
| `ring.js` with 5 rooms, trace limit 2000 (5 states expected) | 3 / 2 | |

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

Both are in `ContextProxy` on `deprecated-master`. The b-program holds one instance of it in its global scope (`ctx_proxy`),
and BPjs copies that scope along with each snapshot, by serialization, under verification. A run does not copy.

- `ContextProxy` does not define `equals` or `hashCode`. Each explored state has its own copy of it, and the
  copies do not compare equal, so neither do the states.
- `waitForEffect` applies an effect only when the field `effectFinished` is false, and then sets it. The field is
  reset by `resetEffect()`, which `CtxStorageModificationStrategy` calls on the instance it was created with. A
  copy is serialized with the field set and is not reset, so later effects on that path are skipped.

Each was checked by changing `ContextProxy` temporarily, in the throwaway worktree only:

| Change | `independent` | `cycle` | `ring`, 5 rooms, trace limit 2000 |
|--------|---------------|---------|-----------------|
| none | 11 / 15 | 50 / 49 | 3 / 2 |
| `equals` and `hashCode` that make all instances equal | 8 / 12 | 2 / 2 | 3 / 2 |
| `effectFinished` made `transient` | 11 / 15 | 50 / 49 | 2000 / 1999 |
| both | 8 / 12 | 2 / 2 | 5 / 5 |

With only `effectFinished` transient, the ring's effects are applied but states are still not recognised, so the
ring is unrolled up to the trace limit (2000 / 1999).

### The old verifier with both changes

To see how the old side does without these two problems, the benchmark's verification cases were also run with
both changes. **This is modified old code, not the old implementation**, measured in the same way (median of three
runs after a warm-up):

| Case | Old with both changes: states / edges, median ms (runs) | New: states / edges, median ms |
|------|---------------------------------------------------------|--------------------------------|
| ttt-verify | 3094 / 3165, 51082 (47405, 51082, 53169) | 3094 / 3165, 61380 |
| hotcold-verify | 115 / 348, 1385 (1495, 1385, 1221) | 34 / 103, 354 |

- On TicTacToe both sides reach the same number of states and edges (only the counts were compared), and the new
  side is slower: 19.4 ms per transition against 16.1 ms.
- HotCold now finishes. The state counts of the two sides differ, which was not investigated, so its times are
  not like-for-like. Which of the two changes lets it finish was not tried.

The unchanged old `hotcold-verify` did not finish in 10 minutes (12526 states by then).

## Where the new side spends its time

### ttt-verify

One run without warm-up was recorded with JDK Flight Recorder (`settings=profile`, a Java sample every 10 ms,
stack depth 2048). It took 63.5 s. There are **5146 execution samples**, none with a truncated stack. Each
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
| H2 / JDBC (`org.h2`) | 4 | 0.1% |
| COBPjs engine outside H2 | 18 | 0.3% |
| BPjs serialization and state copying (`bprogramio`, Java serialization) | 4137 | 80.4% |
| Rhino (running b-thread code) | 357 | 6.9% |
| Other BPjs | 628 | 12.2% |
| Everything else | 2 | 0.0% |

The 4137 serialization samples, by the BPjs method outside `bprogramio` that led to them:

| Caller | Samples |
|--------|--------:|
| `SavedStates$State.rebuild` | 1699 |
| `SavedStates.of` | 1416 |
| `SavedStates$State.pack` | 612 |
| `ScriptableUtils.jsScriptableObjectHashCode` (and its lambda) | 200 |
| `SavedStates$State.getBytes` | 140 |
| Others | 70 |

Notes:

- Samples are taken of threads running Java code. Time in native code and garbage collection is not in the
  shares; there were 43 collections, with 154 ms of pauses in total.
- 5093 of the samples are on the thread that runs the verifier, and 53 on the b-thread pool.
- The samples are counted on their whole stacks, read with `jdk.jfr.consumer.RecordingFile`; `jfr print` shows only
  the top 5 frames of a stack by default.

Counts of the context layer's work, from a second run that timed those methods (`jdk.MethodTiming`):

| What | Count |
|------|------:|
| Events selected (calls of `ContextStorageStrategy.eventSelected`) | 3165 |
| Effects applied (`ContextEngine.applyEffect`) | 0 |
| Database reloads from an image (`ContextDatabase.load`) | 0 |
| Tables read into an image (`ContextDatabase.readTable`) | 4 |
| Tables rewritten in canonical order (`ContextDatabase.reload`) | 3 |
| Queries run on the database (`ContextDatabase.select`) | 46 |

TicTacToe's context never changes, so after start-up the database has next to nothing to do, and this profile
says nothing about the cost of effects.

### ring-1000;verify

One run without warm-up, recorded and counted in the same way. It took 70.1 s. There are **5820 samples**, none
with a truncated stack:

| Category | Samples | Share |
|----------|--------:|------:|
| H2 / JDBC | 83 | 1.4% |
| COBPjs engine outside H2 | 54 | 0.9% |
| BPjs serialization and state copying | 4794 | 82.4% |
| Rhino | 369 | 6.3% |
| Other BPjs | 520 | 8.9% |
| Everything else | 0 | 0.0% |

Of the serialization samples, 2088 were led to by `SavedStates$State.rebuild`, 2056 by `SavedStates.of`, 360 by
`SavedStates$State.pack`, and 290 by other methods. There were 46 garbage collections, with 282 ms of pauses.

## Is the cost per transition from the BPjs build?

This comparison was made on the hook build and was not repeated: there is no release-based BPjs that has the event
step. The new side's `ttt-verify` was also run with another BPjs jar in place of the one the new side used then:

- A, the one the new side used then: BPjs branch `cobp-sync-snapshot-hook` at `ad5e1ee`, which is three hook commits
  (`97ff0a4`, `bf65452`, `ad5e1ee`) on top of `3e1fa48`.
- B: the tag `0.15.0` (`f4352b6`) with the first two hook commits, `97ff0a4` and `bf65452`, applied on top.

The branch `cobp-sync-snapshot-hook` was deleted from BPjs on 2027-01-01, after COBPjs stopped using the hook, so
these commits are no longer on any BPjs branch.

**A and B differ by 18 commits: the 17 from `0.15.0` to `3e1fa48`, which include the packed saved states, and the
third hook commit.** Only that jar differs on the class path. The two were run alternately, one run each time,
without warm-up:

| Run | States / edges | Time (ms) |
|-----|----------------|----------:|
| A, first | 3094 / 3165 | 68203 |
| B, first | 3094 / 3165 | 57165 |
| A, second | 3094 / 3165 | 63036 |
| B, second | 3094 / 3165 | 56253 |

In both pairs B was faster, by 11.0 s and by 6.8 s. So what A has and B lacks adds to the time of this case, and
most of the time remains without it. Which of the commits, and what share belongs to the saved states, was not
measured.

## Reproducing

New side:

```powershell
mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark" "-Dexec.classpathScope=test"
```

The output is one line per case, `case;mode;states;edges;millis`; lines that start with `#` give the single
runs. In `run` mode there are no states, and "edges" is the number of events. To run one case in the current
JVM, add `"-Dexec.args=ring-100 run"`, and `once` to run it a single time.

Old side, including the small programs and the temporary changes: see `benchmarks/old/README.md`.

For the A and B runs, which belong to the hook build, B was built in a separate clone of BPjs, without installing it.
The steps record how the comparison was made. They can no longer be repeated from the BPjs repository, because the
branch with the hook commits was deleted. They applied to COBPjs at `4b814f7` (`cd01109` with the benchmark): with the
current tree the hook jar is the wrong BPjs.

```powershell
git switch -c hook-on-release 0.15.0
git cherry-pick 97ff0a4 bf65452
mvn -q -B "-Dmaven.test.skip=true" package
```

The tests are skipped, including their compilation, because a test of the hook calls `Violation.describe()`, which
0.15.0 does not have. For the measurement the version in `pom.xml` was also changed to
`0.15.0-cobp-hook-on-release`, which changes only the name of the jar. Its path then replaced that of the
`0.15.0-cobp-hook` jar (A, built from `ad5e1ee`) on the test class path, and the benchmark class was run directly:

```powershell
java -cp <test class path> il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark ttt-verify verify once
```

The profiles were recorded by running the benchmark class directly, with the test class path:

```powershell
java "-XX:FlightRecorderOptions=stackdepth=2048" "-XX:StartFlightRecording=filename=ttt.jfr,settings=profile" -cp <test class path> il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark ttt-verify verify once
```

and the same with `ring-1000 verify once`.

The methods of the context layer were timed in a separate run, and the counts printed from its recording:

```powershell
$p = "il.ac.bgu.cs.bp.bpjs.context."
$methods = "${p}ContextStorageStrategy::eventSelected;${p}ContextEngine::applyEffect;${p}ContextDatabase::load;${p}ContextDatabase::readTable;${p}ContextDatabase::reload;${p}ContextDatabase::select"
java "-XX:StartFlightRecording:filename=ttt-timing.jfr,method-timing=$methods" -cp <test class path> il.ac.bgu.cs.bp.bpjs.context.benchmark.Benchmark ttt-verify verify once
jfr print --events jdk.MethodTiming ttt-timing.jfr
```

## What was not measured

- Memory use.
- The effect on the times of the agent that security software attaches to the JVM (see "Machine").
- The old side was not measured again when the new side was measured again.
- The comparison of the BPjs builds A and B was not repeated on the current implementation.
- The speed of verification of programs with effects, old against new. The only figure is HotCold on modified old
  code, which reaches a different number of states (115 against 34); that difference was not investigated, and nor
  was which of the two changes lets the old HotCold verification finish.
- The old side was not profiled, so why its time per transition differs is not established.
- `run` mode was profiled on neither side, so why the new side is faster there is not known.
- `ring-100;verify` was not profiled, so why the time per state grows from N = 100 to N = 1000 is not known.
- Which of the commits between the BPjs builds A and B account for their difference.
