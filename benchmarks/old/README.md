# The benchmark on the old implementation

`OldStateMatching.java`, `independent.js` and `cycle.js` check whether the old verification recognises visited
states. `OldBenchmark.java` and `ring.js` are the counterparts of `src/test/java/.../benchmark/Benchmark.java` and
`src/test/resources/Benchmark/ring.js` for the implementation on `deprecated-master` (commit `86f82df` when measured).
They are not part of the build of this branch. Results are in `docs/benchmarks.md`.

## Running

From the repository root, in PowerShell:

```powershell
git worktree add --detach ..\COBPjs-baseline deprecated-master
cd ..\COBPjs-baseline

# the changes to the old code, listed below
Remove-Item src\test\java\il\ac\bgu\cs\bp\bpjs\context\Tests\BPContextTests.java
$f = 'src\test\resources\TicTacToe\verification.js'
(Get-Content $f -Raw).Replace('Event("X", cell)', 'Event("X", cell.location)') | Set-Content $f -NoNewline
New-Item -ItemType Directory -Force src\test\java\il\ac\bgu\cs\bp\bpjs\context\benchmark, src\test\resources\Benchmark
Copy-Item ..\COBPjs\benchmarks\old\*.java src\test\java\il\ac\bgu\cs\bp\bpjs\context\benchmark\
Copy-Item ..\COBPjs\benchmarks\old\ring.js src\test\resources\Benchmark\
New-Item -ItemType Directory -Force src\test\resources\StateMatching
Copy-Item ..\COBPjs\benchmarks\old\independent.js, ..\COBPjs\benchmarks\old\cycle.js src\test\resources\StateMatching\

mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.OldBenchmark" "-Dexec.classpathScope=test"
mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.OldStateMatching" "-Dexec.classpathScope=test"

cd ..\COBPjs
git worktree remove --force ..\COBPjs-baseline
```

## Local changes to the old code

Nothing is committed to `deprecated-master`.

- `Tests/BPContextTests.java` is deleted: it refers to a class that is not in the repository.
- `TicTacToe/verification.js`: the simulated X player requests `Event("X", cell.location)` instead of
  `Event("X", cell)`, so that it requests the events that the game's b-threads wait for.
- The files of this directory are added.

The `pom.xml` is unchanged. BPjs 0.13.0 was downloaded by Maven, and the code compiled under JDK 25 as it is.

## Temporary changes to test the causes

`docs/benchmarks.md` also reports runs with `ContextProxy.java` changed in the worktree. These changes are for
diagnosis only; the benchmark's results for the old side are without them.

- All instances equal: add to `ContextProxy`
  `public boolean equals(Object o) { return o instanceof ContextProxy; }` and
  `public int hashCode() { return 1; }`.
- `private boolean effectFinished` becomes `private transient boolean effectFinished`.

Undo them with `git checkout -- src/main`.

## How `OldBenchmark` differs from `Benchmark`

- The old b-program has no `close()`.
- A ring verification that ends with the wrong number of states, or a verification that finds a violation, is
  reported on a `#` line and still gets a result line. `Benchmark` fails instead.
