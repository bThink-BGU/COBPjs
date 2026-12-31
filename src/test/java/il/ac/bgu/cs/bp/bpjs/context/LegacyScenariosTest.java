package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspection;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The scenarios of the tests of the first implementation, rewritten for the context API. As those tests did,
 * each is verified under priority event selection, with the failed-assertion and liveness inspections.
 * <p>
 * The state counts are derived by hand. A state is what the context holds and where each b-thread is; a b-thread
 * that loops on one sync, a live copy included, is at the same place every time. An edge is an event that can be
 * selected in a state.
 */
class LegacyScenariosTest {

    @Test
    void onlyInContextBThreadsRun() throws Exception {
        // States: the context is on or off. On: a, b, ToggleContext. Off: b, ToggleContext.
        assertStateSpace("activeOnlyIfInContext.js", 2, 3 + 2, Set.of("a", "b", "ToggleContext"));
    }

    @Test
    void onlyInContextBThreadsRunWithTwoContexts() throws Exception {
        // States: each of the two contexts is on or off. In each of the three states with a context on: a (one
        // edge, even when both live copies request it), b and the two toggles. With both off: b and the toggles.
        assertStateSpace("activeOnlyIfInContext_2Contexts.js", 4, 3 * 4 + 3,
                Set.of("a", "b", "ToggleContext1", "ToggleContext2"));
    }

    @Test
    void bThreadOfAnOffContextDoesNotWakeUp() throws Exception {
        // States: Context1 is on or off. On: a, b, ToggleContext1. Off: b, ToggleContext1.
        assertStateSpace("alwaysOffContext.js", 2, 3 + 2, Set.of("a", "b", "ToggleContext1"));
    }

    @Test
    void noBThreadIsInContext() throws Exception {
        // Only the initial state, with no b-thread and so no event.
        assertStateSpace("noOneInContext.js", 1, 0, Set.of());
    }

    @Test
    void priorityOfTwoBThreads() throws Exception {
        // 0: a (priority 10) beats ToggleContext (9). 1: ToggleContext (9) beats c (1), and ends the live copy.
        // 2: the toggling b-thread is done too, so nothing is requested.
        assertStateSpace("checkingPriority.js", 3, 2, Set.of("a", "ToggleContext"));
    }

    /** Verifies the program, and checks its size and which events are selected anywhere in it. */
    private static void assertStateSpace(String resource, long states, long edges, Set<String> events)
            throws Exception {
        try (ContextBProgram bprog = new ContextBProgram("TestCases/" + resource)) {
            PrioritizedBSyncEventSelectionStrategy priority = new PrioritizedBSyncEventSelectionStrategy();
            priority.setDefaultPriority(0);
            bprog.setEventSelectionStrategy(priority);

            Set<String> selected = new TreeSet<>();
            DfsBProgramVerifier verifier = new DfsBProgramVerifier();
            verifier.addInspection(ExecutionTraceInspections.FAILED_ASSERTIONS);
            verifier.addInspection(ExecutionTraceInspections.HOT_SYSTEM);
            verifier.addInspection(ExecutionTraceInspections.HOT_TERMINATIONS);
            verifier.addInspection(ExecutionTraceInspections.HOT_BTHREADS);
            // every edge is inspected, so this sees every event that can be selected
            verifier.addInspection(ExecutionTraceInspection.named("Records the events", trace -> {
                trace.getNodes().forEach(node -> node.getEvent().ifPresent(e -> selected.add(e.getName())));
                return Optional.empty();
            }));

            VerificationResult result = verifier.verify(bprog);

            assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
            assertAll(
                    () -> assertEquals(states, result.getScannedStatesCount(), "states"),
                    () -> assertEquals(edges, result.getScannedEdgesCount(), "edges"),
                    () -> assertEquals(new TreeSet<>(events), selected, "selected events"));
        }
    }
}
