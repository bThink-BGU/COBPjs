package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.DeadlockViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.runEvents;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The example programs run and can be verified. */
class ExamplesTest {

    /** How a game may end: the strategy of O does not let X win. */
    private static final Set<String> END_OF_GAME = Set.of("OWin", "Draw");

    /**
     * Runs an action and collects its standard output, which the sample program's b-threads log to, instead of
     * printing it. A log level does not silence them, since BPjs gives the b-threads of a verification a logger of
     * their own.
     */
    private static <T> T capturing(ByteArrayOutputStream output, Supplier<T> action) {
        PrintStream original = System.out;
        System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
        try {
            return action.get();
        } finally {
            System.setOut(original);
        }
    }

    private static ContextBProgram ticTacToeWithSimulatedX() {
        ContextBProgram bprog = new ContextBProgram("TicTacToe/dal.js", "TicTacToe/bl.js",
                "TicTacToe/verification.js");
        bprog.setEventSelectionStrategy(new PrioritizedBSyncEventSelectionStrategy());
        return bprog;
    }

    /**
     * Selects as its superclass does, up to a number of events, and keeps the names of the live copies and the
     * last snapshot it was asked about.
     */
    private static final class Recorder extends SimpleEventSelectionStrategy {
        private final int limit;
        private final Set<String> liveCopies = new TreeSet<>();
        private int selected;
        private BProgramSyncSnapshot last;

        Recorder(long seed, int limit) {
            super(seed);
            this.limit = limit;
        }

        /** Also asked about the last snapshot of a run, from which nothing can be selected. */
        @Override
        public Set<BEvent> selectableEvents(BProgramSyncSnapshot bpss) {
            last = bpss;
            return super.selectableEvents(bpss);
        }

        @Override
        public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectableEvents) {
            bpss.getBThreadSnapshots().stream()
                    .map(BThreadSyncSnapshot::getName)
                    .filter(name -> name.startsWith("Live copy: "))
                    .forEach(liveCopies::add);
            if (selected == limit) {
                return Optional.empty();
            }
            selected++;
            return super.select(bpss, selectableEvents);
        }
    }

    @Test
    void sampleProgramRuns() {
        try (ContextBProgram bprog = new ContextBProgram(Example.SampleProgram.getResourcesNames())) {
            Recorder recorder = bprog.setEventSelectionStrategy(new Recorder(1L, 100));

            ByteArrayOutputStream log = new ByteArrayOutputStream();

            List<BEvent> events = capturing(log, () -> runEvents(bprog));

            List<String> trace = events.stream()
                    .map(e -> e.getData() == null ? e.getName() : e.getName() + " " + e.getData())
                    .collect(Collectors.toList());
            assertTrue(trace.indexOf("haha 5") >= 0 && trace.indexOf("haha 5") < trace.indexOf("haha 3"),
                    trace::toString);
            assertTrue(trace.contains("doB"), trace::toString);
            assertEquals(Set.of(
                    "Live copy: do something with b objects [a3]",
                    "Live copy: do something with b objects [a5]",
                    "Live copy: do something with b objects with hahaData smaller than 5 [a3]"),
                    recorder.liveCopies);
            // the b-thread "test" logs the row it read with a join
            String printed = log.toString(StandardCharsets.UTF_8);
            assertTrue(printed.contains("entity with id \"a5\": {id: a5, hahaData: 5, ownerName: Alice}"), printed);
            // doB marks the rows with hahaData smaller than 5 first, so a5 is done only if doB came before a3 was
            ContextImage image = (ContextImage) recorder.last.getDataStore().get(ContextBProgram.STORE_KEY);
            List<List<Object>> done = bprog.getEngine()
                    .select(image, "SELECT id, done FROM b ORDER BY id", ParamSource.NONE).rows().stream()
                    .map(List::of)
                    .collect(Collectors.toList());
            assertEquals(List.of(
                    List.of("a3", true),
                    List.of("a5", trace.indexOf("doB") < trace.indexOf("haha 3"))), done, trace::toString);
        }
    }

    @Test
    void sampleProgramVerifiesToCompletion() throws IOException {
        try (ContextBProgram bprog = new ContextBProgram(Example.SampleProgram.getResourcesNames())) {
            VerificationResult result = capturing(new ByteArrayOutputStream(), () -> verify(bprog));

            record("SampleProgram", result, Path.of("target", "sample-verdict.txt"));
            assertNoViolation(result);
        }
    }

    @Test
    void hotColdRuns() {
        try (ContextBProgram bprog = new ContextBProgram(Example.HotCold.getResourcesNames())) {
            bprog.setEventSelectionStrategy(new Recorder(1L, 30));

            List<BEvent> events = runEvents(bprog);

            assertEquals(30, events.size());
            boolean night = false;
            int nights = 0;
            for (BEvent event : events) {
                if (event.getName().equals("time 21:00")) {
                    night = true;
                    nights++;
                } else if (event.getName().equals("time 08:00")) {
                    night = false;
                } else if (night) {
                    assertFalse(event.getName().equals("vacuum"), () -> "vacuum at night: " + events);
                }
            }
            assertTrue(nights > 0, events::toString);
            assertTrue(events.stream().anyMatch(e -> isTap(e, "cold")), events::toString);
            assertTrue(events.stream().anyMatch(e -> isTap(e, "hot")), events::toString);
        }
    }

    private static boolean isTap(BEvent event, String name) {
        return event.getName().equals(name) && "r3".equals(String.valueOf(event.getData()));
    }

    @Test
    void hotColdVerifiesToCompletion() throws IOException {
        try (ContextBProgram bprog = new ContextBProgram(Example.HotCold.getResourcesNames())) {
            VerificationResult result = verify(bprog);

            record("HotCold", result, Path.of("target", "hotcold-verdict.txt"));
            assertNoViolation(result);
        }
    }

    @Test
    void ticTacToeRunsToAnEndGame() {
        try (ContextBProgram bprog = ticTacToeWithSimulatedX()) {
            assertEndsTheGame(runEvents(bprog));
        }
    }

    @Test
    void ticTacToeLauncherWithoutUiTakesTheVerificationResources() throws IOException {
        try (ContextBProgram bprog = new ContextBProgram(Example.TicTacToeWithoutUI.getResourcesNames())) {
            Example.TicTacToeWithoutUI.initializeBProg(bprog);
            Example.TicTacToeWithoutUI.addVerificationResources(bprog);

            assertEndsTheGame(runEvents(bprog));
        }
    }

    /** The game ends, and every move marks a cell of its own, given as the {i, j} that the b-threads match. */
    private static void assertEndsTheGame(List<BEvent> events) {
        Set<String> marked = new HashSet<>();
        for (BEvent event : events) {
            if (event.getName().equals("X") || event.getName().equals("O")) {
                Map<?, ?> cell = (Map<?, ?>) event.getData();
                assertEquals(Set.of("i", "j"), cell.keySet(), events::toString);
                // by value: a computed coordinate is a double, such as 2.0
                String at = ((Number) cell.get("i")).intValue() + "," + ((Number) cell.get("j")).intValue();
                assertTrue(marked.add(at), () -> "marked twice: " + events);
            }
        }
        assertTrue(!events.isEmpty() && END_OF_GAME.contains(events.get(events.size() - 1).getName()),
                events::toString);
    }

    /**
     * The default inspections stop at the first game that ends: its end blocks every event, which is a deadlock.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void ticTacToeVerifiesToCompletion() throws Exception {
        try (ContextBProgram bprog = ticTacToeWithSimulatedX()) {
            DfsBProgramVerifier verifier = new DfsBProgramVerifier();
            verifier.setMaxTraceLength(2000);

            VerificationResult result = verifier.verify(bprog);

            record("TicTacToe", result, Path.of("target", "ttt-verdict.txt"));
            assertTrue(result.isViolationFound(), "the end of a game is a deadlock");
            Violation violation = result.getViolation().orElseThrow();
            assertInstanceOf(DeadlockViolation.class, violation, violation::describe);
            List<String> events = violation.getCounterExampleTrace().getNodes().stream()
                    .flatMap(node -> node.getEvent().stream())
                    .map(BEvent::getName)
                    .collect(Collectors.toList());
            assertTrue(END_OF_GAME.contains(events.get(events.size() - 1)), events::toString);
        }
    }

    /**
     * Explores every game, past the deadlock at its end: no game lets X win or O miss a win. Both are failed
     * assertions of bl.js.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void ticTacToeFullExplorationFindsNoXWin() throws Exception {
        try (ContextBProgram bprog = ticTacToeWithSimulatedX()) {
            DfsBProgramVerifier verifier = new DfsBProgramVerifier();
            verifier.setMaxTraceLength(2000);
            verifier.addInspection(ExecutionTraceInspections.FAILED_ASSERTIONS);

            VerificationResult result = verifier.verify(bprog);

            record("TicTacToe, all games", result, Path.of("target", "ttt-full-verdict.txt"));
            assertNoViolation(result);
            assertAll(
                    () -> assertEquals(3094, result.getScannedStatesCount(), "states"),
                    () -> assertEquals(3165, result.getScannedEdgesCount(), "edges"));
        }
    }

    private static void assertNoViolation(VerificationResult result) {
        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
    }

    /** Writes the verdict to a file, prints the size of the verification, and checks that it explored. */
    private static void record(String example, VerificationResult result, Path file) throws IOException {
        List<String> verdict = new ArrayList<>();
        if (result.isViolationFound()) {
            verdict.add("Violation found: " + result.getViolation().orElseThrow().describe());
            verdict.add("Counter example trace:");
            result.getViolation().orElseThrow().getCounterExampleTrace().getNodes()
                    .forEach(node -> node.getEvent().ifPresent(event -> verdict.add(event.toString())));
        } else {
            verdict.add("No violation found");
        }
        String recorded = String.join("\n", verdict) + "\n";
        Files.writeString(file, recorded, StandardCharsets.UTF_8);
        System.out.println(example + ": states = " + result.getScannedStatesCount()
                + ", edges = " + result.getScannedEdgesCount()
                + ", time = " + result.getTimeMillies() + " ms, verdict in " + file);

        assertTrue(result.getScannedStatesCount() > 1, "more than one state was scanned");
        assertEquals(recorded, Files.readString(file, StandardCharsets.UTF_8), "the verdict was recorded");
    }
}
