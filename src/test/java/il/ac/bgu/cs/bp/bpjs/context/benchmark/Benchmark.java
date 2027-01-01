package il.ac.bgu.cs.bp.bpjs.context.benchmark;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.context.ContextBProgram;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.BProgramRunnerListenerAdapter;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.SafetyViolationTag;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Times the benchmark cases and prints one line per case: {@code case;mode;states;edges;millis}. In a
 * {@code run} line there are no states, and edges is the number of selected events. Lines that start with
 * {@code #} give the single runs.
 * <p>
 * Without arguments, every case runs in a JVM of its own. With {@code case mode} the case runs in this JVM,
 * and with {@code case mode once} it runs a single time. A single run that exceeds ten minutes halts the JVM.
 * <p>
 * This is not a test; see docs/benchmarks.md.
 */
public final class Benchmark {

    private static final long TIME_LIMIT_MILLIS = 10 * 60 * 1000;
    /** A case whose first run takes longer than this is not repeated. */
    private static final long SINGLE_RUN_MILLIS = 2 * 60 * 1000;
    private static final long MAX_TRACE_LENGTH = 2000;
    private static final long SEED = 1;
    private static final int REPETITIONS = 3;

    private static final List<String[]> CASES = List.of(
            new String[]{"ttt-verify", "verify"},
            new String[]{"hotcold-verify", "verify"},
            new String[]{"ring-10", "verify"},
            new String[]{"ring-10", "run"},
            new String[]{"ring-100", "verify"},
            new String[]{"ring-100", "run"},
            new String[]{"ring-1000", "verify"},
            new String[]{"ring-1000", "run"});

    /** The states the running verification has reached, for the report of one that does not finish. */
    private static volatile long statesReached;

    private Benchmark() {
    }

    /** What one run of a case did. */
    private static final class Outcome {
        final String states;
        final long edges;
        final String verdict;
        long millis;

        Outcome(String states, long edges, String verdict) {
            this.states = states;
            this.edges = edges;
            this.verdict = verdict;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            for (String[] benchmarkCase : CASES) {
                runInOwnJvm(benchmarkCase[0], benchmarkCase[1]);
            }
        } else {
            measure(args[0], args[1], args.length > 2 && args[2].equals("once"));
        }
    }

    private static void runInOwnJvm(String name, String mode) throws IOException, InterruptedException {
        ProcessBuilder command = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classPath(), Benchmark.class.getName(), name, mode);
        command.redirectErrorStream(true);
        Process process = command.start();
        boolean reported = false;
        try (BufferedReader output = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line = output.readLine(); line != null; line = output.readLine()) {
                reported |= line.startsWith(name + ";" + mode + ";");
                System.out.println(line);
            }
        } finally {
            process.destroy();
        }
        int exit = process.waitFor();
        if (!reported) {
            System.out.println(name + ";" + mode + ";ERROR;;exit " + exit);
        }
    }

    /** The class path of this program, which under exec:java is not the JVM's own. */
    private static String classPath() {
        ClassLoader loader = Benchmark.class.getClassLoader();
        if (loader instanceof URLClassLoader) {
            return Arrays.stream(((URLClassLoader) loader).getURLs())
                    .map(Benchmark::file)
                    .collect(Collectors.joining(File.pathSeparator));
        }
        return System.getProperty("java.class.path");
    }

    private static String file(URL url) {
        try {
            return new File(url.toURI()).getPath();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void measure(String name, String mode, boolean once) throws Exception {
        Outcome first = timed(name, mode, once ? "single run" : "warm-up");
        if (once || first.millis > SINGLE_RUN_MILLIS) {
            report(name, mode, first, first.millis);
            System.out.println("# " + name + ";" + mode + " ran once");
            return;
        }
        List<Long> times = new ArrayList<>();
        Outcome last = first;
        for (int i = 1; i <= REPETITIONS; i++) {
            last = timed(name, mode, "run " + i);
            times.add(last.millis);
        }
        times.sort(null);
        report(name, mode, last, times.get(REPETITIONS / 2));
    }

    private static void report(String name, String mode, Outcome outcome, long millis) {
        System.out.println(name + ";" + mode + ";" + outcome.states + ";" + outcome.edges + ";" + millis);
    }

    private static Outcome timed(String name, String mode, String label) throws Exception {
        statesReached = 0;
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(TIME_LIMIT_MILLIS);
            } catch (InterruptedException finished) {
                return;
            }
            System.out.println("# " + name + ";" + mode + " " + label + " reached " + statesReached + " states");
            System.out.println(name + ";" + mode + ";TIMEOUT;;" + TIME_LIMIT_MILLIS);
            System.out.flush();
            Runtime.getRuntime().halt(2);
        });
        watchdog.setDaemon(true);
        watchdog.start();

        long start = System.nanoTime();
        Outcome outcome;
        try {
            try (ContextBProgram bprog = program(name)) {
                outcome = mode.equals("verify") ? verify(bprog, name) : run(bprog, rooms(name));
            }
            outcome.millis = (System.nanoTime() - start) / 1_000_000;
        } finally {
            watchdog.interrupt();
        }
        System.out.println("# " + name + ";" + mode + " " + label + ": " + outcome.millis + " ms, states "
                + outcome.states + ", edges " + outcome.edges + ", " + outcome.verdict);
        return outcome;
    }

    private static ContextBProgram program(String name) {
        if (name.equals("ttt-verify")) {
            ContextBProgram bprog = new ContextBProgram("TicTacToe/dal.js", "TicTacToe/bl.js",
                    "TicTacToe/verification.js");
            bprog.setEventSelectionStrategy(new PrioritizedBSyncEventSelectionStrategy());
            return bprog;
        }
        if (name.equals("hotcold-verify")) {
            return new ContextBProgram("HotCold/dal.js", "HotCold/bl.js");
        }
        ContextBProgram bprog = new ContextBProgram("Benchmark/ring.js");
        bprog.putInGlobalScope("ROOMS", rooms(name));
        return bprog;
    }

    private static int rooms(String name) {
        return Integer.parseInt(name.substring("ring-".length()));
    }

    private static Outcome verify(BProgram bprog, String name) throws Exception {
        DfsBProgramVerifier verifier = new DfsBProgramVerifier();
        verifier.setMaxTraceLength(MAX_TRACE_LENGTH);
        if (name.equals("ttt-verify")) {
            // the end of a game is a deadlock, so the default inspections would stop at the first one
            verifier.addInspection(ExecutionTraceInspections.FAILED_ASSERTIONS);
        }
        verifier.setIterationCountGap(1);
        verifier.setProgressListener(new DfsBProgramVerifier.ProgressListener() {
            @Override
            public void iterationCount(long count, long statesHit, DfsBProgramVerifier vfr) {
                statesReached = statesHit;
            }

            @Override
            public boolean violationFound(Violation violation, DfsBProgramVerifier vfr) {
                return false;
            }
        });
        VerificationResult result = verifier.verify(bprog);
        if (result.isViolationFound()) {
            Violation violation = result.getViolation().orElseThrow();
            violation.getCounterExampleTrace().getNodes()
                    .forEach(node -> node.getEvent().ifPresent(event -> System.out.println("# trace " + event)));
            throw new IllegalStateException(name + " found a violation: " + violation.describe());
        }
        if (name.startsWith("ring-") && result.getScannedStatesCount() != rooms(name)) {
            throw new IllegalStateException(name + " has " + result.getScannedStatesCount() + " states");
        }
        return new Outcome(String.valueOf(result.getScannedStatesCount()), result.getScannedEdgesCount(),
                "no violation");
    }

    /** Runs a ring for ten events per room. */
    private static Outcome run(BProgram bprog, int rooms) {
        int events = 10 * rooms;
        bprog.setEventSelectionStrategy(new SimpleEventSelectionStrategy(SEED) {
            private int selected;

            @Override
            public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectable) {
                if (selected == events) {
                    return Optional.empty();
                }
                selected++;
                return super.select(bpss, selectable);
            }
        });
        int[] count = new int[1];
        List<String> failures = new ArrayList<>();
        BProgramRunner runner = new BProgramRunner(bprog);
        runner.addListener(new BProgramRunnerListenerAdapter() {
            @Override
            public void eventSelected(BProgram bp, BEvent event) {
                count[0]++;
            }

            @Override
            public void assertionFailed(BProgram bp, SafetyViolationTag assertion) {
                failures.add(assertion.getMessage());
            }

            @Override
            public void error(BProgram bp, Exception error) {
                failures.add(error.toString());
            }
        });
        runner.run();
        if (!failures.isEmpty() || count[0] != events) {
            throw new IllegalStateException("The run selected " + count[0] + " events, with failures " + failures);
        }
        return new Outcome("-", count[0], "completed");
    }
}
