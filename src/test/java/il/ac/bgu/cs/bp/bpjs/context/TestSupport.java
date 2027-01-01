package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTrace;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspection;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
        return runToError(bprog, new ArrayList<>());
    }

    /** As runToError, and adds the selected events to the list. */
    static Exception runToError(BProgram bprog, List<BEvent> events) {
        List<Exception> errors = new ArrayList<>();
        run(bprog, events, errors, new ArrayList<>());
        if (errors.size() != 1) {
            throw new AssertionError("One error was expected, but got " + errors);
        }
        return errors.get(0);
    }

    /**
     * Runs a program as BProgramRunner does, without external events, and returns the snapshot after the last
     * event, which a run does not give: when no b-thread is left, the event selection strategy is not asked
     * about it. The selected events are added to the list. Fails on an error or a failed assertion.
     */
    static BProgramSyncSnapshot runToLastSnapshot(BProgram bprog, List<BEvent> events) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot current = bprog.setup().start(executor, bprog.getStorageModificationStrategy());
            while (current.isStateValid() && !current.noBThreadsLeft()) {
                Set<BEvent> selectable = bprog.getEventSelectionStrategy().selectableEvents(current);
                if (selectable.isEmpty()) {
                    break;
                }
                Optional<EventSelectionResult> selected =
                        bprog.getEventSelectionStrategy().select(current, selectable);
                if (selected.isEmpty()) {
                    break;
                }
                events.add(selected.get().getEvent());
                current = current.triggerEvent(selected.get().getEvent(), executor, List.of(),
                        bprog.getStorageModificationStrategy());
            }
            if (!current.isStateValid()) {
                throw new AssertionError("The run failed an assertion: " + current.getViolationTag().getMessage());
            }
            return current;
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        } finally {
            executor.shutdown();
        }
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
        return verify(new DfsBProgramVerifier(), bprog);
    }

    private static VerificationResult verify(DfsBProgramVerifier verifier, BProgram bprog) {
        try {
            return verifier.verify(bprog);
        } catch (Exception e) {
            throw new AssertionError("Verification failed: " + e.getMessage(), e);
        }
    }

    /** What running and what verifying one program gave. */
    static final class Outcomes {
        /** The names of the events the run selected, in order. */
        final List<String> runEvents;
        /** The errors the run's listener got. */
        final List<Exception> errors;
        /** The failed assertions the run's listener got. */
        final List<SafetyViolationTag> failedAssertions;
        final VerificationResult verification;
        /** The event names of every trace the verification inspected or reported. */
        final Set<List<String>> verifiedPaths;

        private Outcomes(List<String> runEvents, List<Exception> errors, List<SafetyViolationTag> failedAssertions,
                VerificationResult verification, Set<List<String>> verifiedPaths) {
            this.runEvents = runEvents;
            this.errors = errors;
            this.failedAssertions = failedAssertions;
            this.verification = verification;
            this.verifiedPaths = verifiedPaths;
        }

        private boolean runViolated() {
            return !errors.isEmpty() || !failedAssertions.isEmpty();
        }

        /** Both found a violation or neither did, and the run is a path the verification explored. */
        void assertAgree() {
            String found = verification.getViolation().map(Violation::describe).orElse("no violation");
            if (runViolated() != verification.isViolationFound()) {
                throw new AssertionError("The run gave " + errors + " " + failedAssertions.stream()
                        .map(SafetyViolationTag::getMessage).collect(Collectors.toList())
                        + " after " + runEvents + ", but verification gave: " + found);
            }
            if (!verifiedPaths.contains(runEvents)) {
                throw new AssertionError("Verification did not explore " + runEvents + ", only " + verifiedPaths);
            }
        }
    }

    /** Runs a program and verifies it, each in a b-program of its own. */
    static Outcomes runAndVerify(String... jsSources) {
        List<BEvent> events = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        List<SafetyViolationTag> failedAssertions = new ArrayList<>();
        run(program(jsSources), events, errors, failedAssertions);

        Set<List<String>> paths = new HashSet<>();
        DfsBProgramVerifier verifier = new DfsBProgramVerifier();
        ExecutionTraceInspections.DEFAULT_SET.forEach(verifier::addInspection);
        verifier.addInspection(ExecutionTraceInspection.named("recorder", trace -> {
            paths.add(eventNames(trace));
            return Optional.empty();
        }));
        VerificationResult result = verify(verifier, program(jsSources));
        result.getViolation().ifPresent(violation -> paths.add(eventNames(violation.getCounterExampleTrace())));
        return new Outcomes(events.stream().map(BEvent::getName).collect(Collectors.toList()), errors,
                failedAssertions, result, paths);
    }

    private static List<String> eventNames(ExecutionTrace trace) {
        return trace.getNodes().stream()
                .flatMap(node -> node.getEvent().stream())
                .map(BEvent::getName)
                .collect(Collectors.toList());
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
