# The benchmark on the old implementation

`OldBenchmark.java` and `ring.js` are the counterparts of `src/test/java/.../benchmark/Benchmark.java` and
`src/test/resources/Benchmark/ring.js` for the implementation on `master` (commit `86f82df` when measured).
They are not part of the build of this branch. Results are in `docs/benchmarks.md`.

## Running

From the repository root, in PowerShell:

```powershell
git worktree add --detach ..\COBPjs-baseline master
cd ..\COBPjs-baseline

# the changes to the old code, listed below
Remove-Item src\test\java\il\ac\bgu\cs\bp\bpjs\context\Tests\BPContextTests.java
$f = 'src\test\resources\TicTacToe\verification.js'
(Get-Content $f -Raw).Replace('Event("X", cell)', 'Event("X", cell.location)') | Set-Content $f -NoNewline
New-Item -ItemType Directory -Force src\test\java\il\ac\bgu\cs\bp\bpjs\context\benchmark, src\test\resources\Benchmark
Copy-Item ..\COBPjs\benchmarks\old\OldBenchmark.java src\test\java\il\ac\bgu\cs\bp\bpjs\context\benchmark\
Copy-Item ..\COBPjs\benchmarks\old\ring.js src\test\resources\Benchmark\

mvn -q test-compile exec:java "-Dexec.mainClass=il.ac.bgu.cs.bp.bpjs.context.benchmark.OldBenchmark" "-Dexec.classpathScope=test"

cd ..\COBPjs
git worktree remove --force ..\COBPjs-baseline
```

## Local changes to the old code

Nothing is committed to `master`.

- `Tests/BPContextTests.java` is deleted: it refers to a class that is not in the repository.
- `TicTacToe/verification.js`: the simulated X player requests `Event("X", cell.location)` instead of
  `Event("X", cell)`, so that it requests the events that the game's b-threads wait for.
- `OldBenchmark.java` and `ring.js` are added.

The `pom.xml` is unchanged. BPjs 0.13.0 was downloaded by Maven, and the code compiled under JDK 25 as it is.

## How `OldBenchmark` differs from `Benchmark`

- The old b-program has no `close()`.
- A ring verification that ends with the wrong number of states, or a verification that finds a violation, is
  reported on a `#` line and still gets a result line. `Benchmark` fails instead.
