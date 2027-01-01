package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ways to run a contextual program. */
class EntryPointsTest {

    private static final String DAL = "TestCases/minimal_dal.js";
    private static final String BL = "TestCases/minimal_bl.js";
    private static final List<String> TRACE = List.of("enter", "welcome r1");

    @Test
    void resourceProgramRuns() {
        try (ContextBProgram bprog = new ContextBProgram(DAL, BL)) {
            assertEquals(TRACE, run(bprog));
        }
    }

    @Test
    void installOnPlainProgramRuns() throws IOException {
        BProgram bprog = new StringBProgram(source(DAL) + "\n" + source(BL));
        ContextEngine engine = ContextBProgram.install(bprog, true);
        try {
            assertEquals(TRACE, run(bprog));
        } finally {
            engine.close();
        }
    }

    @Test
    void debuggableProgramNeedsTheLibrarySources() {
        try (DebuggableContextBProgram bprog = new DebuggableContextBProgram("base.js", "context.js", DAL, BL)) {
            assertEquals(TRACE, run(bprog));
        }
    }

    @Test
    void debuggableProgramCanAskForPortableSnapshots() {
        try (DebuggableContextBProgram bprog = new DebuggableContextBProgram("base.js", "context.js", DAL, BL)) {
            bprog.setPortableSnapshots(true);

            assertTrue(bprog.getEngine().isPortableSnapshots());
        }
    }

    @Test
    void otherStorageStrategyIsRejected() {
        try (ContextBProgram bprog = new ContextBProgram(DAL, BL)) {
            assertThrows(UnsupportedOperationException.class,
                    () -> bprog.setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH));
        }
        try (DebuggableContextBProgram bprog = new DebuggableContextBProgram("base.js", "context.js", DAL, BL)) {
            assertThrows(UnsupportedOperationException.class,
                    () -> bprog.setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH));
        }
    }

    @Test
    void theStrategyOfAnotherContextualProgramIsRejected() {
        try (ContextBProgram other = new ContextBProgram(DAL, BL);
             ContextBProgram bprog = new ContextBProgram(DAL, BL);
             DebuggableContextBProgram debuggable = new DebuggableContextBProgram("base.js", "context.js", DAL, BL)) {
            StorageModificationStrategy foreign = other.getStorageModificationStrategy();

            for (Executable setting : List.<Executable>of(() -> bprog.setStorageModificationStrategy(foreign),
                    () -> debuggable.setStorageModificationStrategy(foreign))) {
                IllegalStateException e = assertThrows(IllegalStateException.class, setting);
                assertTrue(e.getMessage().contains("another b-program"), e.getMessage());
            }

            // its own strategy may be set again
            bprog.setStorageModificationStrategy(bprog.getStorageModificationStrategy());
            debuggable.setStorageModificationStrategy(debuggable.getStorageModificationStrategy());
            assertEquals(TRACE, run(bprog));
            assertEquals(TRACE, run(debuggable));
        }
    }

    @Test
    void closeReleasesTheDatabase() {
        ContextBProgram bprog = new ContextBProgram(DAL, BL);
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        run(bprog);
        ContextImage image = (ContextImage) recorder.snapshots().get(0).getDataStore()
                .get(ContextBProgram.STORE_KEY);

        bprog.close();

        assertThrows(IllegalStateException.class,
                () -> bprog.getEngine().select(image, "SELECT 1", ParamSource.NONE));
        assertDoesNotThrow(bprog::close);
    }

    @Test
    void closeReleasesTheDatabaseOfADebuggableProgram() {
        DebuggableContextBProgram bprog = new DebuggableContextBProgram("base.js", "context.js", DAL, BL);
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        run(bprog);
        ContextImage image = (ContextImage) recorder.snapshots().get(0).getDataStore()
                .get(ContextBProgram.STORE_KEY);

        bprog.close();

        assertThrows(IllegalStateException.class,
                () -> bprog.getEngine().select(image, "SELECT 1", ParamSource.NONE));
        assertDoesNotThrow(bprog::close);
    }

    @Test
    void cliRunnerRunsAFile(@TempDir Path dir) throws Exception {
        String printed = runCli(dir, source(DAL) + "\n" + source(BL));

        Matcher events = Pattern.compile("Event \\[BEvent name:(.*?)(?: data:.*)?]").matcher(printed);
        assertEquals(TRACE, events.results().map(event -> event.group(1)).collect(Collectors.toList()),
                printed);
    }

    @Test
    void cliRunnerReportsAViolation(@TempDir Path dir) throws Exception {
        String assertion = String.join("\n",
                "bthread('monitor', function () {",
                "    sync({waitFor: bp.EventSet('', function (e) { return e.name == 'enter' })})",
                "    bp.ASSERT(ctx.runQuery('Occupied').length == 0, 'the room was taken')",
                "})");

        String printed = runCli(dir, source(DAL) + "\n" + source(BL) + "\n" + assertion, "--verify");

        List<String> lines = printed.lines().collect(Collectors.toList());
        int found = lines.indexOf("Found Violation:");
        assertTrue(found >= 0, printed);
        assertTrue(lines.get(found + 1).contains("the room was taken"), printed);
        assertEquals("Counter example trace:", lines.get(found + 2), printed);
        assertTrue(lines.get(found + 3).startsWith("[BEvent name:enter "), printed);
        assertFalse(lines.contains("No violations found"), printed);
    }

    @Test
    void cliRunnerReportsNoViolation(@TempDir Path dir) throws Exception {
        String printed = runCli(dir, source(DAL) + "\n" + source(BL), "--verify");

        List<String> lines = printed.lines().collect(Collectors.toList());
        assertTrue(lines.contains("No violations found"), printed);
        assertFalse(lines.contains("Found Violation:"), printed);
    }

    @Test
    void cliRunnerUsageListsItsOptions() {
        List<String> listed = CliRunner.usage().lines()
                .map(String::trim)
                .filter(line -> line.startsWith("-"))
                .map(line -> line.split("\\s+")[0])
                .collect(Collectors.toList());

        List<String> parsed = Arrays.stream(CliRunner.Option.values())
                .map(CliRunner.Option::usageName)
                .collect(Collectors.toList());
        assertEquals(Set.copyOf(parsed), Set.copyOf(listed));
        assertEquals(parsed.size(), listed.size(), "one line each");
    }

    /** What CliRunner prints for a file with the given program. */
    private static String runCli(Path dir, String program, String... switches) throws Exception {
        List<String> args = new ArrayList<>(List.of(switches));
        args.add(Files.writeString(dir.resolve("program.js"), program).toString());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
        try {
            CliRunner.main(args.toArray(new String[0]));
        } finally {
            System.setOut(original);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static String source(String resource) throws IOException {
        try (InputStream in = EntryPointsTest.class.getResourceAsStream("/" + resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
