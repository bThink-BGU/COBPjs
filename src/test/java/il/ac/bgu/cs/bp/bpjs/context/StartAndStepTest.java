package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTrace;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.DetectedSafetyViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.JsErrorViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.BProgramRunnerListenerAdapter;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.FailedAssertionViolation;
import il.ac.bgu.cs.bp.bpjs.model.SafetyViolationTag;
import il.ac.bgu.cs.bp.bpjs.model.StorageConflictViolation;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Scriptable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.runAndVerify;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.runToError;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The start of a contextual b-program, and the event step that applies an effect and updates the live copies. */
public class StartAndStepTest {

    /** What JavaScript code recorded; static, as verification copies the global scope with the states. */
    private static final List<String> LOG = new CopyOnWriteArrayList<>();

    public static void log(String entry) {
        LOG.add(entry);
    }

    private static final String DAL = String.join("\n",
            "const record = function (s) { Packages.il.ac.bgu.cs.bp.bpjs.context.StartAndStepTest.log(String(s)) }",
            "ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, occupied BOOLEAN)`)",
            "ctx.populate('room', [{id: 'r1', occupied: true}, {id: 'r2', occupied: false}])",
            "ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)",
            "ctx.effect('move', `UPDATE room SET occupied = NOT occupied`)");

    private static final String MOVER =
            "bthread('env', function () { sync({request: Event('move')}); record('env resumed') })";

    @BeforeEach
    void clearLog() {
        LOG.clear();
    }

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    private static String cbt(String... body) {
        return "ctx.bthread('c', 'Occupied', function (room) {\n" + String.join("\n", body) + "\n})";
    }

    private static String bthread(String name, String... body) {
        return "bthread('" + name + "', function () {\n" + String.join("\n", body) + "\n})";
    }

    private static List<String> occupied(BProgram bprog, Object image) {
        return ContextBProgram.engineOf(bprog)
                .select((ContextImage) image, "SELECT id FROM room WHERE occupied", ParamSource.NONE)
                .rows().stream()
                .map(row -> (String) row[0])
                .collect(Collectors.toList());
    }

    // --- start

    @Test
    void theImageAndTheLiveCopiesArePresentBeforeAnyBThreadRuns() {
        BProgram bprog = program(DAL, bthread("first", "record('first ran')"), cbt("record('copy ran')"));
        List<String> added = new ArrayList<>();
        bprog.setAddBThreadCallback((bp, bt) -> added.add(bt.getName()));

        BProgramSyncSnapshot setUp = bprog.setup();

        assertEquals(List.of(), LOG);
        assertEquals(List.of("r1"), occupied(bprog, setUp.getDataStore().get(ContextBProgram.STORE_KEY)));
        assertEquals(List.of("first", "Live copy: c [r1]"), added);
    }

    @Test
    void aStartThatFailsNamesItsCauseAndRunsNoBThread() {
        String[][] failing = {
                {"ctx.query('Bad', 'SELECT nope FROM room')", "Column \"nope\" not found"},
                {"ctx.query('Bad', 'SELECT occupied FROM room'); ctx.bthread('b', 'Bad', function () {})",
                        "Query 'Bad' selects columns of table 'room' but not its primary key column 'id'"}};
        for (String[] failure : failing) {
            String[] sources = {DAL, failure[0], bthread("env", "record('ran')")};

            Exception error = runToError(program(sources));
            assertTrue(error.getMessage().contains(failure[1]), error.getMessage());

            VerificationResult result = verify(program(sources));
            String found = result.getViolation().map(Violation::describe).orElseThrow();
            assertTrue(found.contains(failure[1]), found);
        }
        assertEquals(List.of(), LOG);
    }

    @Test
    void aSecondStartIsRefused() {
        for (String call : new String[]{"ctx_proxy.start()", "ctx_proxy.startAfterSources()"}) {
            // from top-level code, which runs before the start
            String early = runToError(program(DAL, call, bthread("env", "record('ran')"))).getMessage();
            assertTrue(early.contains("The context was already started"), early);
            // and from a b-thread, which runs after it
            String late = runToError(program(DAL, bthread("env", call))).getMessage();
            assertTrue(late.contains("The context was already started"), late);
        }
        assertEquals(List.of(), LOG);
    }

    @Test
    void sourcesAppendedAfterTheInstallationCanDefine() {
        BProgram bprog = program(DAL);
        bprog.appendSource("ctx.query('All', 'SELECT * FROM room');"
                + "ctx.bthread('late', 'All', function (r) { sync({request: Event('late ' + r.id)}) })");

        assertEquals(List.of("late r1", "late r2"), run(bprog).stream().sorted().collect(Collectors.toList()));
    }

    @Test
    void aBProgramThatWasOnlySetUpTriggersNoEvent() throws Exception {
        BProgram bprog = program(DAL, MOVER);
        BProgramSyncSnapshot setUp = bprog.setup();

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> bprog
                .getStorageModificationStrategy().eventSelected(new BEvent("move"), setUp));

        assertTrue(error.getMessage().contains("setup().start"), error.getMessage());
    }

    // --- the step

    @Test
    void oneEventAppliesTheEffectEndsACopyAndStartsOne() {
        TestSupport.Outcomes outcomes = runAndVerify(DAL,
                cbt("const id = room.id",
                        "bp.setInterruptHandler(function () {",
                        "  bp.store.put('ended', room.id + ' ' + ctx.isActive(room) + ' saw ' + ctx.runQuery('Occupied')[0].id)",
                        "})",
                        "const e = sync({waitFor: Event('move')})",
                        "bp.ASSERT(id == 'r1', 'woken ' + id)"),
                cbt("if (room.id != 'r2') return",
                        "sync({request: Event('started saw ' + ctx.runQuery('Occupied')[0].id)})")
                        .replace("'c'", "'started'"),
                bthread("env",
                        "sync({request: Event('move')})",
                        "sync({waitFor: bp.all})",
                        "sync({request: Event('ended ' + bp.store.get('ended'))})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(List.of("move", "started saw r2", "ended r1 false saw r2"), outcomes.runEvents);
    }

    @Test
    void theOrderOfAStep() {
        BProgram bprog = program(DAL,
                "ctx.effect('go', function (db) { db.exec('UPDATE room SET occupied = NOT occupied');"
                        + " record('effect') })",
                cbt("const id = room.id",
                        "bp.setInterruptHandler(function () { record('handler of copy ' + id) })",
                        "record('copy ' + id + ' started')",
                        "sync({waitFor: Event('never')})"),
                bthread("interrupted",
                        "bp.setInterruptHandler(function () { record('ordinary handler') })",
                        "sync({waitFor: Event('never'), interrupt: Event('go')})"),
                bthread("env", "sync({request: Event('go')})", "record('env resumed')"));
        BProgramRunner runner = new BProgramRunner(bprog);
        runner.addListener(new BProgramRunnerListenerAdapter() {
            @Override
            public void eventSelected(BProgram bp, BEvent event) {
                log("selected " + event.getName());
            }

            @Override
            public void bthreadRemoved(BProgram bp, BThreadSyncSnapshot bt) {
                log("removed " + bt.getName());
            }
        });

        runner.run();

        List<String> log = new ArrayList<>(LOG);
        assertEquals(List.of("copy r1 started", "selected go", "effect"), log.subList(0, 3), log.toString());
        // the b-threads that end: each is reported and then handled, in no particular order between them
        assertEquals(List.of("handler of copy r1", "ordinary handler", "removed Live copy: c [r1]",
                "removed interrupted"), log.subList(3, 7).stream().sorted().collect(Collectors.toList()),
                log.toString());
        // then b-threads resume, and then the new live copy starts
        assertEquals(List.of("env resumed", "copy r2 started"), log.subList(7, log.size()), log.toString());
    }

    private static final String HANDLER_USES_STORE = cbt(
            "bp.setInterruptHandler(function () {",
            "  bp.store.put('h', bp.store.get('mine') + ' ' + ctx.runQuery('Occupied')[0].id)",
            "})",
            "sync({waitFor: Event('never')})");

    @Test
    void theHandlerOfAnEndedLiveCopyUsesTheStore() {
        TestSupport.Outcomes outcomes = runAndVerify(DAL, HANDLER_USES_STORE,
                cbt("sync({waitFor: Event('never')})").replace("'c'", "'other'"),
                bthread("env",
                        "bp.store.put('mine', 7)",
                        "sync({request: Event('move')})",
                        // what the handler wrote is merged at the next synchronization
                        "sync({request: Event('before h=' + bp.store.get('h'))})",
                        "sync({request: Event('after h=' + bp.store.get('h'))})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(List.of("move", "before h=null", "after h=7 r2"), outcomes.runEvents);
    }

    @Test
    void theHandlerOfAnEndedLiveCopyCannotWriteTheReservedKey() {
        for (String write : new String[]{"bp.store.put('COBP.context', 1)", "bp.store.remove('COBP.context')"}) {
            TestSupport.Outcomes outcomes = runAndVerify(DAL,
                    cbt("bp.setInterruptHandler(function () { " + write + "; record('wrote') })",
                            "sync({waitFor: Event('never')})"),
                    bthread("env", "sync({request: Event('move')})", "record('resumed')",
                            "sync({request: Event('next')})"));

            // refused at the synchronization that follows the event: the b-threads have resumed, and no further
            // event is selected
            assertEquals(List.of("move"), outcomes.runEvents);
            assertEquals(1, outcomes.errors.size(), outcomes.errors.toString());
            assertTrue(outcomes.errors.get(0).getMessage().contains("B-threads may not write the store key"),
                    outcomes.errors.get(0).getMessage());
            String found = outcomes.verification.getViolation().map(Violation::describe).orElseThrow();
            assertTrue(found.contains("B-threads may not write the store key"), found);
            assertTrue(LOG.contains("wrote") && LOG.contains("resumed"), LOG.toString());
            LOG.clear();
        }
    }

    @Test
    void theHandlerOfAnInterruptUsesTheStoreAndReadsTheContext() {
        // a live copy that the event interrupts while its result stays, so that its seed can be frozen
        TestSupport.Outcomes outcomes = runAndVerify(DAL,
                "ctx.query('All', 'SELECT * FROM room')",
                "ctx.bthread('interrupted', 'All', function (room) {",
                "  if (room.id != 'r2') return",
                "  bp.setInterruptHandler(function () {",
                "    bp.store.put('h', bp.store.get('mine') + ' ' + ctx.runQuery('Occupied')[0].id",
                "        + ' ' + ctx.freeze(room).occupied)",
                "  })",
                "  sync({waitFor: Event('never'), interrupt: Event('move')})",
                "})",
                bthread("env",
                        "bp.store.put('mine', 7)",
                        "sync({request: Event('move')})",
                        "sync({request: Event('before h=' + bp.store.get('h'))})",
                        "sync({request: Event('after h=' + bp.store.get('h'))})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(List.of("move", "before h=null", "after h=7 r2 true"), outcomes.runEvents);
    }

    @Test
    void aJavaScriptErrorInTheHandlerOfAnEndedLiveCopyIsReported() {
        // a TypeError, and a read of a column of the copy's seed, whose result left
        String[][] failing = {
                {"var o = null; o.x()", "TypeError: Cannot call method \"x\" of null"},
                {"room.occupied", "The result [r1] of query 'Occupied' is no longer in the context"}};
        for (String[] failure : failing) {
            String[] sources = {DAL,
                    cbt("const id = room.id",
                            "bp.setInterruptHandler(function () { " + failure[0] + "; record('after the error') })",
                            "record('copy ' + id)",
                            "sync({waitFor: Event('never')})"),
                    bthread("env", "sync({request: Event('move')})", "sync({request: Event('next')})")};

            List<BEvent> events = new ArrayList<>();
            Exception error = runToError(program(sources), events);

            assertTrue(error instanceof BPjsRuntimeException, error.toString());
            assertTrue(error.getMessage().startsWith("JavaScript Error: "), error.getMessage());
            assertTrue(error.getMessage().contains(failure[1]), error.getMessage());
            // the step goes on, and so does the run
            assertEquals(List.of("move", "next"),
                    events.stream().map(BEvent::getName).collect(Collectors.toList()));
            assertEquals(List.of("copy r1", "copy r2"), LOG);

            VerificationResult result = verify(program(sources));

            Violation violation = result.getViolation().orElseThrow();
            assertTrue(violation instanceof JsErrorViolation, violation.describe());
            assertTrue(violation.describe().contains(failure[1]), violation.describe());
            LOG.clear();
        }
    }

    /** A program whose event move runs the statement in an interrupt handler, of either kind. */
    private static String[] handler(boolean ofEndedCopy, String statement) {
        String handler = "bp.setInterruptHandler(function () { record('before it'); " + statement
                + "; record('after it') })";
        return new String[]{DAL,
                ofEndedCopy
                        ? cbt(handler, "sync({waitFor: Event('never')})")
                        : bthread("interrupted", handler, "sync({waitFor: Event('never'), interrupt: Event('move')})"),
                bthread("env", "sync({request: Event('move')})", "sync({request: Event('next')})")};
    }

    @Test
    void anErrorInAnInterruptHandlerIsReportedAndTheRunGoesOn() {
        String[][] reported = {
                {"var o = null; o.x()", "TypeError: Cannot call method \"x\" of null"},
                {"throw 'thrown'", "thrown"},
                {"throw new Error('made')", "made"},
                {"java.lang.Integer.parseInt('x')", "java.lang.NumberFormatException: For input string: \"x\""},
                {"bp.sync({request: bp.Event('x')})", "Calling bp.sync outside of a b-thread is forbidden"},
                {"bp.fork()", "Calling bp.fork outside of a b-thread is forbidden"},
                {"ctx.runQuery('Nope')", "There is no query 'Nope'"}};
        for (String[] failure : reported) {
            for (boolean ofEndedCopy : new boolean[]{true, false}) {
                String[] sources = handler(ofEndedCopy, failure[0]);
                List<BEvent> events = new ArrayList<>();

                Exception error = runToError(program(sources), events);

                assertTrue(error instanceof BPjsRuntimeException, error.toString());
                assertTrue(error.getMessage().contains(failure[1]), error.getMessage());
                // the step goes on, and so does the run
                assertEquals(List.of("move", "next"),
                        events.stream().map(BEvent::getName).collect(Collectors.toList()), failure[0]);
                // the handler ran, and ended at the statement
                assertEquals(List.of("before it"), LOG, failure[0]);
                LOG.clear();

                Violation violation = verify(program(sources)).getViolation().orElseThrow();

                assertTrue(violation instanceof JsErrorViolation, violation.describe());
                assertTrue(violation.describe().contains(failure[1]), violation.describe());
                // unlike the run, verification stops at the event whose handler failed
                assertEquals(List.of("move"), violation.getCounterExampleTrace().getNodes().stream()
                        .flatMap(node -> node.getEvent().stream())
                        .map(BEvent::getName)
                        .collect(Collectors.toList()), failure[0]);
                assertTrue(LOG.contains("before it") && !LOG.contains("after it"), LOG.toString());
                LOG.clear();
            }
        }
    }

    @Test
    void aFailedAssertionInAnInterruptHandlerStopsTheRunAndIsAViolation() {
        for (boolean ofEndedCopy : new boolean[]{true, false}) {
            String bthreadName = ofEndedCopy ? "Live copy: c [r1]" : "interrupted";

            TestSupport.Outcomes outcomes = runAndVerify(handler(ofEndedCopy, "bp.ASSERT(false, 'lost')"));

            outcomes.assertAgree();
            assertEquals(List.of("move"), outcomes.runEvents);
            assertEquals(List.of(), outcomes.errors);
            assertEquals(1, outcomes.failedAssertions.size());
            assertFailedAssertion("lost", bthreadName, outcomes.failedAssertions.get(0));
            Violation violation = outcomes.verification.getViolation().orElseThrow();
            assertTrue(violation instanceof DetectedSafetyViolation, violation.describe());
            assertFailedAssertion("lost", bthreadName, ((DetectedSafetyViolation) violation).getDetectedViolation());
            // the handler ran, and ended at the assertion
            assertTrue(LOG.contains("before it") && !LOG.contains("after it"), LOG.toString());
            LOG.clear();
        }
    }

    private static void assertFailedAssertion(String message, String bthreadName, SafetyViolationTag tag) {
        assertTrue(tag instanceof FailedAssertionViolation, tag.toString());
        assertEquals(message, tag.getMessage());
        assertEquals(bthreadName, ((FailedAssertionViolation) tag).getBThreadName());
    }

    @Test
    void aSourceAppendedWhileTheProgramIsSetUpCannotDefine() {
        BProgram bprog = new StringBProgram(DAL) {
            @Override
            protected void setupProgramScope(Scriptable scope) {
                super.setupProgramScope(scope);
                appendSource("ctx.query('Late', 'SELECT * FROM room')");
            }
        };
        try (ContextEngine engine = ContextBProgram.install(bprog, true)) {
            Exception error = runToError(bprog);

            assertTrue(error.getMessage().contains("ctx.query can be called only from top-level program code, before"
                    + " the program starts"), error.getMessage());
        }
    }

    @Test
    void aStartThatEndsInAStorageConflictIsAStart() throws Exception {
        String writer = "bp.store.put('k', '%s'); sync({waitFor: Event('move')})";
        BProgram bprog = program(DAL, MOVER,
                bthread("one", String.format(writer, "one")), bthread("two", String.format(writer, "two")));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot started = bprog.setup().start(executor, bprog.getStorageModificationStrategy());
            assertTrue(started.getViolationTag() instanceof StorageConflictViolation, "a conflict was expected");

            assertDoesNotThrow(() -> started.triggerEvent(new BEvent("move"), executor, List.of(),
                    bprog.getStorageModificationStrategy()));
        } finally {
            executor.shutdown();
        }
    }

    private static final String[] FAILING_ASSERTION = {DAL,
            "ctx.effect('boom', function (db) {",
            "  db.exec('UPDATE room SET occupied = NOT occupied')",
            "  bp.ASSERT(false, 'broken')",
            "})",
            cbt("bp.setInterruptHandler(function () { record('handler') })",
                    "sync({waitFor: Event('never')})",
                    "record('resumed')"),
            bthread("env", "sync({request: Event('boom')})", "record('env resumed')")};

    @Test
    void aFailedAssertionInAnEffectIsAFailedAssertionThatEndsNoLiveCopyInARun() {
        BProgram bprog = program(FAILING_ASSERTION);
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        List<SafetyViolationTag> failed = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        BProgramRunner runner = new BProgramRunner(bprog);
        runner.addListener(new BProgramRunnerListenerAdapter() {
            @Override
            public void assertionFailed(BProgram bp, SafetyViolationTag tag) {
                failed.add(tag);
            }

            @Override
            public void error(BProgram bp, Exception ex) {
                errors.add(ex);
            }

            @Override
            public void bthreadRemoved(BProgram bp, BThreadSyncSnapshot bt) {
                removed.add(bt.getName());
            }
        });

        runner.run();

        assertEquals(List.of(), errors);
        assertEquals(1, failed.size(), failed.toString());
        assertFailedAssertion("broken", "---event_step", failed.get(0));
        assertEquals(List.of(), removed);
        // the run stops at the assertion: nothing is resumed, no live copy ends and no handler runs
        assertEquals(List.of(), LOG);
        assertUnchanged(bprog, recorder.snapshots().get(0));
    }

    @Test
    void aFailedAssertionInAnEffectIsAViolationThatEndsNoLiveCopyInVerification() {
        BProgram bprog = program(FAILING_ASSERTION);

        VerificationResult result = verify(bprog);

        Violation violation = result.getViolation().orElseThrow();
        assertTrue(violation instanceof DetectedSafetyViolation, violation.describe());
        assertFailedAssertion("broken", "---event_step", ((DetectedSafetyViolation) violation).getDetectedViolation());
        assertEquals(List.of(), LOG);
        List<ExecutionTrace.Entry> nodes = violation.getCounterExampleTrace().getNodes();
        assertFalse(nodes.isEmpty());
        assertUnchanged(bprog, nodes.get(0).getState());
        assertUnchanged(bprog, nodes.get(nodes.size() - 1).getState());
    }

    private static void assertUnchanged(BProgram bprog, BProgramSyncSnapshot snapshot) {
        Object image = snapshot.getDataStore().get(ContextBProgram.STORE_KEY);
        assertNotNull(image);
        assertSame(image, ContextBProgram.engineOf(bprog).start());
        assertEquals(List.of("r1"), occupied(bprog, image));
    }

    @Test
    void aJavaScriptErrorOfAnEffectThatWouldEndACopyIsAnError() {
        BProgram bprog = program(DAL,
                "ctx.effect('boom', function (db) { db.exec('UPDATE room SET occupied = FALSE'); null.x() })",
                cbt("bp.setInterruptHandler(function () { record('handler') })", "sync({waitFor: Event('never')})"),
                bthread("env", "sync({request: Event('boom')})"));

        Exception error = runToError(bprog);

        assertTrue(error instanceof BPjsRuntimeException, error.toString());
        assertTrue(error.getMessage().contains("Effect of event 'boom' failed"), error.getMessage());
        assertEquals(List.of(), LOG);
    }
}
