# Getting started

## Requirements

Version 0.7.0 of COBPjs is built from source. The releases up to 0.6.15, including those on JitPack, have an earlier API (see [Migrating from the old API](migration.md)).

Building and using it needs Java 25 or later (the current long-term-support release). Building also needs Maven, and the BPjs build `0.15.0-cobp-step` (branch `266-bthread-done-and-handler-errors` of BPjs) installed in your local Maven repository, until the code COBPjs needs is part of a BPjs release.

## Install the BPjs build

```powershell
git clone -b 266-bthread-done-and-handler-errors https://github.com/bThink-BGU/BPjs.git
cd BPjs
mvn -B -q versions:set "-DnewVersion=0.15.0-cobp-step" "-DgenerateBackupPoms=false"
mvn install "-Dmaven.test.skip=true"
```

This installs `0.15.0-cobp-step`, without running BPjs's tests. The `versions:set` command renames the build, because the branch carries the version number of the released BPjs 0.15.0, which lacks what COBPjs needs.

The `Build and test` workflow of the COBPjs repository installs it the same way and then runs the tests, on every pull request to `develop` and on every merge into it. The release and JitPack workflows do not install it, so they cannot build until the code COBPjs needs is part of a BPjs release.

## Build COBPjs and add the dependency

Run `mvn install` in the [COBPjs repository](https://github.com/bThink-BGU/COBPjs) and add the dependency to your project:

```xml
<dependencies>
    <dependency>
        <groupId>com.github.bthink-bgu</groupId>
        <artifactId>COBPjs</artifactId>
        <version>0.7.0</version>
    </dependency>
</dependencies>
```

## Run a program from Java

`ContextBProgram` is a `BProgram` that loads your files from the classpath (for example `src/main/resources`). Close it to release the database. The database of a b-program that is never closed stays in memory until the JVM exits or, once the b-program was garbage collected, until H2 notices the unused connection while it opens later ones.

The imports below are the imports for all the Java samples on this site.

```java
import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.context.ContextBProgram;
import il.ac.bgu.cs.bp.bpjs.context.ContextEngine;
import il.ac.bgu.cs.bp.bpjs.context.DebuggableContextBProgram;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.PrintBProgramRunnerListener;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;

public class Main {
    public static void main(String[] args) {
        try (ContextBProgram bprog = new ContextBProgram("dal.js", "bl.js")) {
            BProgramRunner runner = new BProgramRunner(bprog);
            runner.addListener(new PrintBProgramRunnerListener());
            runner.run();
        }
    }
}
```

## Run a program from the command line

`CliRunner` takes file paths. It runs the files as one program, or verifies them with `--verify`. From a clone of the repository:

```powershell
mvn -q compile exec:java "-Dexec.args=dal.js bl.js"
mvn -q compile exec:java "-Dexec.args=--verify dal.js bl.js"
```

Or build a single jar and use that:

```powershell
mvn package -P uber-jar "-DskipTests"
java -jar target/BPjs-Context-0.7.0.uber.jar --verify dal.js bl.js
```

Run it without arguments to see the usage text:

```text
Usage: CliRunner [switches] file...

Runs, or verifies, the BPjs files as a single contextual b-program. base.js and context.js are loaded first.
The b-program log and the selected events are written to stdout.

Arguments:
  -                           Read code from stdin too.
  -v                          Verbose: log every synchronization point; with --verify, debug the verifier.
  --verify                    Verify the program instead of running it.
  --liveness                  With --verify: check the liveness properties only.
  --full-state-storage        With --verify: use full state storage for the visited states.
  --max-trace-length=<value>  With --verify: set the maximal length of a trace.
  --use_sync_priority_ess     Select events by the priorities given as sync data.
```

## Other entry points

To add the context to a `BProgram` of your own, install it before the program is set up. The second argument says whether to add the library sources (`base.js` and `context.js`):

```java
BProgram bprog = new StringBProgram(source);
try (ContextEngine engine = ContextBProgram.install(bprog, true)) {
    new BProgramRunner(bprog).run();
}
```

`install` refuses a b-program that already has a storage modification strategy of its own. On a plain `BProgram`, do not replace the strategy afterwards either: the one the context sets applies the effects and keeps b-threads from writing the store key `COBP.context`.

`DebuggableContextBProgram` does not add the libraries itself, so that a debugger can stop in your copies of them:

```java
new DebuggableContextBProgram("base.js", "context.js", "dal.js", "bl.js")
```
