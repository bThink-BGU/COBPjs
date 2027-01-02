# Verification and serialization

## Verifying a program

The context is part of the program state, so BPjs verification works as usual. The imports are those of the [Java sample](getting-started.md#run-a-program-from-java).

```java
static void verify() throws Exception {
    try (ContextBProgram bprog = new ContextBProgram("dal.js", "bl.js")) {
        VerificationResult result = new DfsBProgramVerifier().verify(bprog);
        System.out.println(result.isViolationFound()
                ? result.getViolation().get().describe()
                : "No violation found");
    }
}
```

An effect that fails is a violation that verification reports, with the trace. This includes a failed `bp.ASSERT` in a function effect, which is an error of the effect; an invariant that should be a failed assertion belongs in a b-thread.

From the command line, use `--verify` (see [Getting started](getting-started.md#run-a-program-from-the-command-line)).

## A game that ends

With the verifier's default inspections, the first finished game of the [Tic-Tac-Toe example](https://github.com/bThink-BGU/COBPjs/tree/develop/src/test/resources/TicTacToe) is reported as a deadlock, since the end of the game blocks every event. To explore all games, inspect only failed assertions. The example's files are in `src/test/resources`, so this works with the test classpath of the repository:

```java
// in a method that throws Exception
try (ContextBProgram bprog = new ContextBProgram(
        "TicTacToe/dal.js", "TicTacToe/bl.js", "TicTacToe/verification.js")) {
    bprog.setEventSelectionStrategy(new PrioritizedBSyncEventSelectionStrategy());
    DfsBProgramVerifier verifier = new DfsBProgramVerifier();
    verifier.setMaxTraceLength(2000);
    verifier.addInspection(ExecutionTraceInspections.FAILED_ASSERTIONS);
    VerificationResult result = verifier.verify(bprog);
    System.out.println(result.isViolationFound() ? "Violation" : "No violation found");
}
```

## What is part of the state

Besides what BPjs keeps in every program state (the b-threads, among them the live copies of the contextual b-threads, the program store `bp.store` and the queue of external events), the state holds the content of the context's tables.

The context is kept in the program's store, under the key `COBP.context`, which b-threads cannot write. SQL through which state that is not part of the context could reach the program, such as session variables or sequences, is [rejected](reference/sql-rules.md#rejected).

## Determinism

* Effects must be deterministic: no clock, no random numbers, in JS or in SQL.
* Definitions should be deterministic too: after a failed `ctx.schema` call the earlier definitions are run again to restore the database, and SQL such as `RAND()`, `CURRENT_TIMESTAMP` or `CSVREAD` can then give other rows than the first time.
* Rows that an `ORDER BY` leaves tied can come in another order during a function effect than after it (see [order of results](reference/sql-rules.md#order-of-results)).
* SQL written to get past the checks on SQL text makes a program no longer verified soundly (see [what the checks are for](reference/sql-rules.md#what-the-checks-are-for)).

## Serialization and portable snapshots

A serialized snapshot normally holds a reference to the context, which only the b-program that wrote it can resolve. To write snapshots that another b-program of the same program can read, call `setPortableSnapshots(true)` on the writer. The reader must be started (`setup().start(...)`) before it continues the snapshot.

A seed shows the current values of its result also after the program state was copied or serialized.

## Closing a b-program

Close a `ContextBProgram` to release the database. The database of a b-program that is never closed stays in memory until the JVM exits or, once the b-program was garbage collected, until H2 notices the unused connection while it opens later ones.
