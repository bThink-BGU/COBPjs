package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.BProgramRunnerListenerAdapter;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.SafetyViolationTag;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Builds and runs b-programs that use the context. */
final class TestSupport {

    /** The engines of the programs built since the last closeEngines(). */
    private static final List<ContextEngine> ENGINES = new ArrayList<>();

    private TestSupport() {
    }

    static void closeEngines() {
        ENGINES.forEach(ContextEngine::close);
        ENGINES.clear();
    }

    /** A b-program of the given sources, with the context layer and its libraries. */
    static BProgram program(String... jsSources) {
        BProgram bprog = new StringBProgram(String.join("\n", jsSources));
        ENGINES.add(ContextBProgram.install(bprog, true));
        return bprog;
    }

    /** The names of the selected events, in order. */
    static List<String> run(BProgram bprog) {
        return runEvents(bprog).stream().map(BEvent::getName).collect(Collectors.toList());
    }

    /** The selected events, in order. Fails if the run reports an error or a failed assertion. */
    static List<BEvent> runEvents(BProgram bprog) {
        List<BEvent> events = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        List<SafetyViolationTag> failedAssertions = new ArrayList<>();
        run(bprog, events, errors, failedAssertions);
        if (!errors.isEmpty()) {
            throw new AssertionError("The run failed: " + errors.get(0).getMessage(), errors.get(0));
        }
        if (!failedAssertions.isEmpty()) {
            throw new AssertionError("The run failed an assertion: " + failedAssertions.get(0).getMessage()
                    + ", after " + events);
        }
        return events;
    }

    /** Runs a program that is expected to fail, and returns the one error its listener got. */
    static Exception runToError(BProgram bprog) {
        List<Exception> errors = new ArrayList<>();
        run(bprog, new ArrayList<>(), errors, new ArrayList<>());
        if (errors.size() != 1) {
            throw new AssertionError("One error was expected, but got " + errors);
        }
        return errors.get(0);
    }

    private static void run(BProgram bprog, List<BEvent> events, List<Exception> errors,
            List<SafetyViolationTag> failedAssertions) {
        BProgramRunner runner = new BProgramRunner(bprog);
        runner.addListener(new BProgramRunnerListenerAdapter() {
            @Override
            public void eventSelected(BProgram bp, BEvent theEvent) {
                events.add(theEvent);
            }

            @Override
            public void assertionFailed(BProgram bp, SafetyViolationTag theFailedAssertion) {
                failedAssertions.add(theFailedAssertion);
            }

            @Override
            public void error(BProgram bp, Exception ex) {
                errors.add(ex);
            }
        });
        runner.run();
    }

    static VerificationResult verify(BProgram bprog) {
        try {
            return new DfsBProgramVerifier().verify(bprog);
        } catch (Exception e) {
            throw new AssertionError("Verification failed: " + e.getMessage(), e);
        }
    }

    /** Selects events as usual, and keeps every snapshot it selects from. */
    static final class SnapshotRecorder extends SimpleEventSelectionStrategy {
        private final List<BProgramSyncSnapshot> snapshots = new ArrayList<>();

        @Override
        public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectableEvents) {
            snapshots.add(bpss);
            return super.select(bpss, selectableEvents);
        }

        List<BProgramSyncSnapshot> snapshots() {
            return snapshots;
        }
    }
}
