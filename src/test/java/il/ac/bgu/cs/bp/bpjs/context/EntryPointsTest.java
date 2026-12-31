package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    void debugableProgramNeedsTheLibrarySources() {
        BProgram bprog = new DebugableContextBProgram("base.js", "context.js", DAL, BL);
        try {
            assertEquals(TRACE, run(bprog));
        } finally {
            ContextBProgram.engineOf(bprog).close();
        }
    }

    @Test
    void otherStorageStrategyIsRejected() {
        try (ContextBProgram bprog = new ContextBProgram(DAL, BL)) {
            assertThrows(UnsupportedOperationException.class,
                    () -> bprog.setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH));
        }
        BProgram debugable = new DebugableContextBProgram("base.js", "context.js", DAL, BL);
        try {
            assertThrows(UnsupportedOperationException.class,
                    () -> debugable.setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH));
        } finally {
            ContextBProgram.engineOf(debugable).close();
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
    void cliRunnerRunsAFile(@TempDir Path dir) throws Exception {
        Path program = Files.writeString(dir.resolve("program.js"), source(DAL) + "\n" + source(BL));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
        try {
            CliRunner.main(new String[]{program.toString()});
        } finally {
            System.setOut(original);
        }

        String printed = output.toString(StandardCharsets.UTF_8);
        Matcher events = Pattern.compile("Event \\[BEvent name:(.*?)(?: data:.*)?]").matcher(printed);
        assertEquals(TRACE, events.results().map(event -> event.group(1)).collect(Collectors.toList()),
                printed);
    }

    private static String source(String resource) throws IOException {
        try (InputStream in = EntryPointsTest.class.getResourceAsStream("/" + resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
