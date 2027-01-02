package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTrace;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspection;
import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTraceInspections;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.DetectedSafetyViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.JsErrorViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.FailedAssertionViolation;
import il.ac.bgu.cs.bp.bpjs.model.SafetyViolationTag;
import il.ac.bgu.cs.bp.bpjs.model.StorageConsolidationResult;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import il.ac.bgu.cs.bp.bpjs.model.StringBProgram;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

class EffectsAndReadsTest {

    private static final String DAL = String.join("\n",
            "ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, occupied BOOLEAN)`)",
            "ctx.populate('room', [{id: 'r1', occupied: false}, {id: 'r2', occupied: false}])",
            "ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)",
            "ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)");

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    private static List<String> runWithDal(String... behaviour) {
        return run(program(DAL, String.join("\n", behaviour)));
    }

    /** A regular b-thread with the given body. */
    private static String bthread(String name, String... body) {
        return "bthread('" + name + "', function () {\n" + String.join("\n", body) + "\n})";
    }

    private static String violationOf(String... behaviour) {
        VerificationResult result = verify(program(DAL, String.join("\n", behaviour)));
        assertTrue(result.isViolationFound(), "a violation was expected");
        return result.getViolation().map(Violation::describe).orElseThrow();
    }

    @Test
    void bthreadSeesNewContextWhenSyncReturns() {
        assertEquals(List.of("enter", "n=1"), runWithDal(bthread("bt",
                "sync({request: Event('enter', {room: 'r1'})})",
                "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})")));
    }

    @Test
    void sleepingBThreadsAreNotResumed() {
        BProgram bprog = program(DAL,
                bthread("bt",
                        "sync({request: Event('enter', {room: 'r1'})})",
                        "sync({request: Event('enter', {room: 'r2'})})",
                        "sync({request: Event('enter', {room: 'r1'})})"),
                bthread("sleeper", "sync({waitFor: Event('never')})"));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        assertEquals(List.of("enter", "enter", "enter"), run(bprog));

        List<BThreadSyncSnapshot> sleepers = recorder.snapshots().stream()
                .flatMap(s -> s.getBThreadSnapshots().stream())
                .filter(bt -> bt.getName().equals("sleeper"))
                .collect(Collectors.toList());
        assertEquals(3, sleepers.size());
        sleepers.forEach(bt -> assertSame(sleepers.get(0), bt));
    }

    @Test
    void eventWithoutEffectKeepsTheSameImage() {
        BProgram bprog = program(DAL, bthread("bt",
                "sync({request: Event('a')})",
                "sync({request: Event('b')})",
                "sync({request: Event('c')})"));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        assertEquals(List.of("a", "b", "c"), run(bprog));

        List<Object> images = recorder.snapshots().stream()
                .map(BProgramSyncSnapshot::getDataStore)
                .map(store -> store.get(ContextBProgram.STORE_KEY))
                .collect(Collectors.toList());
        assertEquals(3, images.size());
        assertNotNull(images.get(0));
        images.forEach(image -> assertSame(images.get(0), image));
    }

    @Test
    void functionEffectGetsDbAndEvent() {
        List<String> trace = runWithDal(
                "ctx.effect('leaveAll', function (db, e) {",
                "  const rs = db.query('SELECT id FROM room WHERE occupied')",
                "  for (let i = 0; i < rs.length; i++)",
                "    db.exec('UPDATE room SET occupied = FALSE WHERE id = :id', rs[i])",
                "})",
                bthread("bt",
                        "sync({request: Event('enter', {room: 'r1'})})",
                        "sync({request: Event('enter', {room: 'r2'})})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})",
                        "sync({request: Event('leaveAll')})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})"));

        assertEquals(List.of("enter", "enter", "n=2", "leaveAll", "n=0"), trace);
    }

    @Test
    void functionEffectReadsTheEventAndRunsDefinedQueries() {
        List<String> trace = runWithDal(
                "ctx.effect('mirror', function (db, e) {",
                "  db.exec('UPDATE room SET occupied = TRUE WHERE id = :room', e.data)",
                "  const n = ctx.runQuery('Occupied').length",
                "  db.exec('INSERT INTO room VALUES (:id, FALSE)', {id: e.name + n})",
                "})",
                bthread("bt",
                        "sync({request: Event('mirror', {room: 'r2'})})",
                        "sync({request: Event('got=' + ctx.runQuery('SELECT id FROM room ORDER BY id')[0].id)})"));

        assertEquals(List.of("mirror", "got=mirror1"), trace);
    }

    @Test
    void adHocSelectWithParameters() {
        assertTrue(runWithDal(bthread("bt",
                "sync({request: Event('enter', {room: 'r1'})})",
                "sync({request: Event('got=' + ctx.runQuery('SELECT id FROM room WHERE occupied = :o', {o: true})[0].id)})"))
                .contains("got=r1"));
    }

    @Test
    void nestedEventDataIsADottedParameter() {
        assertEquals(List.of("enterFrom", "n=1"), runWithDal(
                "ctx.effect('enterFrom', 'UPDATE room SET occupied = TRUE WHERE id = :from.room')",
                bthread("bt",
                        "sync({request: Event('enterFrom', {from: {room: 'r1'}})})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})")));
    }

    @Test
    void primitiveEventDataIsTheDataParameter() {
        assertEquals(List.of("enterId", "n=1"), runWithDal(
                "ctx.effect('enterId', 'UPDATE room SET occupied = TRUE WHERE id = :data')",
                bthread("bt",
                        "sync({request: Event('enterId', 'r2')})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})")));
    }

    @Test
    void regularBThreadsSeeTheUpdatedContextWhenTheyWake() {
        List<String> trace = runWithDal(
                bthread("requester", "sync({request: Event('enter', {room: 'r2'})})"),
                bthread("watcher",
                        "sync({waitFor: Event('enter', {room: 'r2'})})",
                        "sync({request: Event('saw=' + ctx.runQuery('Occupied')[0].id), block: Event('x')})"),
                "bp.registerBThread('raw', function () {",
                "  bp.sync({waitFor: bp.EventSet('', function (e) { return e.name.startsWith('saw=') })})",
                "  bp.sync({request: bp.Event('raw=' + ctx.runQuery('Occupied').length)})",
                "})");

        assertEquals(List.of("enter", "saw=r2", "raw=1"), trace);
    }

    @Test
    void regularBThreadKeepsItsOwnStoreKeys() {
        assertEquals(List.of("enter", "mine=7"), runWithDal(bthread("bt",
                "bp.store.put('mine', 7)",
                "sync({request: Event('enter', {room: 'r1'})})",
                "sync({request: Event('mine=' + bp.store.get('mine'))})")));
    }

    /**
     * Runs and verifies a program with DAL: the run selects the given events, neither finds a violation, and two
     * verifications scan the given numbers of states and edges.
     */
    private static void assertRunsAndVerifies(List<String> trace, int states, int edges, String... behaviour) {
        String source = String.join("\n", behaviour);

        TestSupport.Outcomes outcomes = runAndVerify(DAL, source);

        outcomes.assertAgree();
        assertEquals(trace, outcomes.runEvents);
        assertTrue(outcomes.errors.isEmpty() && outcomes.failedAssertions.isEmpty());
        for (VerificationResult result : List.of(outcomes.verification, verify(program(DAL, source)))) {
            assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
            assertEquals(states, result.getScannedStatesCount(), "states");
            assertEquals(edges, result.getScannedEdgesCount(), "edges");
        }
    }

    @Test
    void aStoreWriteAndAnEffectOfTheSameStepAreBothSeenAfterTheEvent() {
        // The write of count is applied before enter is selected, and the effect of enter changes the context.
        // The states: before enter; after it, with the live copy of r1 requesting and w waiting for it; after
        // the copy's event, with w requesting; after w's event, with no b-thread. One event leads from each of
        // the first three to the next: 4 states, 3 edges.
        assertRunsAndVerifies(List.of("enter", "copy count=1 n=1", "w count=1 n=1"), 4, 3,
                "ctx.bthread('watch', 'Occupied', function (room) {",
                "  sync({request: Event('copy count=' + bp.store.get('count')",
                "      + ' n=' + ctx.runQuery('Occupied').length)})",
                "})",
                bthread("w",
                        "bp.store.put('count', 1)",
                        "sync({request: Event('enter', {room: 'r1'})})",
                        "const seen = 'w count=' + bp.store.get('count') + ' n=' + ctx.runQuery('Occupied').length",
                        "sync({waitFor: bp.EventSet('copies', function (e) { return e.name.startsWith('copy ') })})",
                        "sync({request: Event(seen)})"));
    }

    @Test
    void storeIncrementsAndEffectsOfSeveralStepsAreAllKept() {
        String[] behaviour = {
                "ctx.schema('CREATE TABLE tally(id INT PRIMARY KEY, n INT)')",
                "ctx.populate('tally', [{id: 1, n: 0}])",
                // the second step enters r2, which starts a live copy
                "ctx.effect('step', 'UPDATE tally SET n = n + 1; UPDATE room SET occupied = TRUE WHERE id = :room')",
                "function named(name) { return bp.EventSet(name, function (e) { return e.name == name }) }",
                "function seen() {",
                "  return 'count=' + bp.store.get('count') + ' n=' + ctx.runQuery('SELECT n FROM tally')[0].n",
                "}",
                "ctx.bthread('watch', 'Occupied', function (room) {",
                "  sync({request: Event('copy ' + seen())})",
                "  sync({waitFor: named('step')})",
                "  sync({request: Event('later ' + seen())})",
                "})",
                bthread("w",
                        "bp.store.put('count', 0)",
                        "for (var i = 1; i <= 3; i++) {",
                        "  bp.store.put('count', bp.store.get('count') + 1)",
                        "  sync({request: Event('step', {room: i == 2 ? 'r2' : 'none'})})",
                        "  if (i == 2) sync({waitFor: named('copy count=2 n=2')})",
                        "}",
                        "sync({waitFor: named('later count=3 n=3')})",
                        "sync({request: Event('w ' + seen())})")};
        List<String> trace = List.of(
                "step", "step", "copy count=2 n=2", "step", "later count=3 n=3", "w count=3 n=3");

        // One event can be selected in each state, and no state repeats, so there is a state more than there are
        // events: 7 states, 6 edges.
        assertRunsAndVerifies(trace, 7, 6, behaviour);

        BProgram bprog = program(DAL, String.join("\n", behaviour));
        List<BEvent> events = new ArrayList<>();
        BProgramSyncSnapshot end = TestSupport.runToLastSnapshot(bprog, events);
        assertEquals(trace, events.stream().map(BEvent::getName).collect(Collectors.toList()));
        assertEquals(3, ((Number) end.getDataStore().get("count")).intValue());
        ContextImage image = (ContextImage) end.getDataStore().get(ContextBProgram.STORE_KEY);
        Object[] tally = ContextBProgram.engineOf(bprog)
                .select(image, "SELECT n FROM tally", ParamSource.NONE).rows().get(0);
        assertEquals(3, ((Number) tally[0]).intValue());
    }

    @Test
    void anEffectKeepsTheStoreWritesOfBThreadsAndCannotUseTheStore() {
        // Each write of mine is in the store while an effect is applied: an SQL effect, which cannot name the
        // store, and a function effect, whose calls of bp.store are refused. The one b-thread requests one event
        // at a time, and no state repeats: a state before each of the four events and one after them, 4 edges.
        assertRunsAndVerifies(List.of("enter", "mine=1 n=1", "leaveAll", "mine=2 n=0"), 5, 4,
                "ctx.effect('leaveAll', function (db) {",
                "  const refused = function (call) {",
                "    try { call() } catch (e) { return String(e.message).includes('bp.store is not accessible') }",
                "    return false",
                "  }",
                "  bp.ASSERT(refused(function () { bp.store.get('mine') }), 'read')",
                "  bp.ASSERT(refused(function () { bp.store.put('mine', 99) }), 'put')",
                "  bp.ASSERT(refused(function () { bp.store.remove('mine') }), 'remove')",
                "  db.exec('UPDATE room SET occupied = FALSE')",
                "})",
                "function seen() {",
                "  return 'mine=' + bp.store.get('mine') + ' n=' + ctx.runQuery('Occupied').length",
                "}",
                bthread("w",
                        "bp.store.put('mine', 1)",
                        "sync({request: Event('enter', {room: 'r1'})})",
                        "sync({request: Event(seen())})",
                        "bp.store.put('mine', 2)",
                        "sync({request: Event('leaveAll')})",
                        "sync({request: Event(seen())})"));
    }

    /** Its first statement changes a row before the second one fails, for the lack of :room. */
    private static final String HALF_DONE = "ctx.effect('half',"
            + " \"UPDATE room SET occupied = TRUE WHERE id = 'r1';"
            + " UPDATE room SET occupied = TRUE WHERE id = :room\")";

    /**
     * The only image the engine keeps is the current one, which the state holds and reads are answered from,
     * and it still gives the initial content.
     */
    private static void assertContextUnchanged(BProgram bprog, BProgramSyncSnapshot current) {
        ContextEngine engine = ContextBProgram.engineOf(bprog);
        ContextImage image = (ContextImage) current.getDataStore().get(ContextBProgram.STORE_KEY);
        assertEquals(1, engine.imageCount());
        assertSame(image, engine.adopt(new ContextImage(image.tables().values())));
        assertThrows(IllegalStateException.class, () -> engine.byId(1));
        assertEquals(List.of(List.of("r1", false), List.of("r2", false)),
                engine.select(image, "SELECT * FROM room ORDER BY id", ParamSource.NONE).rows().stream()
                        .map(Arrays::asList)
                        .collect(Collectors.toList()));
    }

    private static void assertRunFailsLeavingContextUnchanged(String effect, String event, String... messageParts) {
        BProgram bprog = program(DAL, effect, bthread("bt", "sync({request: Event('" + event + "')})"));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        Exception error = runToError(bprog);

        assertTrue(error instanceof BPjsRuntimeException, error.toString());
        for (String part : messageParts) {
            assertTrue(error.getMessage().contains(part), error.getMessage());
        }
        assertSame(ContextBProgram.engineOf(bprog).start(),
                recorder.snapshots().get(0).getDataStore().get(ContextBProgram.STORE_KEY));
        assertContextUnchanged(bprog, recorder.snapshots().get(0));
    }

    private static void assertViolationLeavingContextUnchanged(String effect, String event, String... messageParts) {
        BProgram bprog = program(DAL, effect, bthread("bt", "sync({request: Event('" + event + "')})"));

        VerificationResult result = verify(bprog);

        assertTrue(result.isViolationFound(), "a violation was expected");
        assertTrue(result.getViolation().orElseThrow() instanceof JsErrorViolation);
        String description = result.getViolation().orElseThrow().describe();
        for (String part : messageParts) {
            assertTrue(description.contains(part), description);
        }
        assertContextUnchanged(bprog,
                result.getViolation().orElseThrow().getCounterExampleTrace().getNodes().get(0).getState());
    }

    @Test
    void missingParameterFailsAndLeavesContextUnchanged() {
        assertViolationLeavingContextUnchanged(HALF_DONE, "half", "'half'", ":room");
    }

    @Test
    void failingEffectIsReportedToTheListenerOfARun() {
        assertRunFailsLeavingContextUnchanged(HALF_DONE, "half", "Effect of event 'half' failed", ":room");
    }

    private static String storeEffect(String storeCall) {
        return "ctx.effect('store', function (db) {\n"
                + "  db.exec('UPDATE room SET occupied = TRUE')\n"
                + "  " + storeCall + "\n"
                + "})";
    }

    @Test
    void readingTheStoreInAnEffectFailsTheRun() {
        assertRunFailsLeavingContextUnchanged(storeEffect("bp.store.get('x')"), "store",
                "Effect of event 'store' failed", "bp.store is not accessible during a storage strategy's event step");
    }

    @Test
    void readingTheStoreInAnEffectIsAViolation() {
        assertViolationLeavingContextUnchanged(storeEffect("bp.store.get('x')"), "store",
                "Effect of event 'store' failed", "bp.store is not accessible during a storage strategy's event step");
    }

    @Test
    void writingTheStoreInAnEffectFailsTheRun() {
        assertRunFailsLeavingContextUnchanged(storeEffect("bp.store.put('x', 1)"), "store",
                "Effect of event 'store' failed", "bp.store is not accessible during a storage strategy's event step");
    }

    @Test
    void writingTheStoreInAnEffectIsAViolation() {
        assertViolationLeavingContextUnchanged(storeEffect("bp.store.put('x', 1)"), "store",
                "Effect of event 'store' failed", "bp.store is not accessible during a storage strategy's event step");
    }

    private static BProgram keptDb(String call) {
        return program(DAL,
                "let kept",
                "ctx.effect('keep', function (db) { kept = db })",
                bthread("bt",
                        "sync({request: Event('keep')})",
                        call));
    }

    @Test
    void aDbKeptAfterItsEffectFailsTheRun() {
        for (String call : List.of("kept.exec('DELETE FROM room')", "kept.query('SELECT * FROM room')")) {
            Exception error = runToError(keptDb(call));

            assertTrue(error instanceof BPjsRuntimeException, error.toString());
            assertTrue(error.getMessage().contains("only while its effect runs"), error.getMessage());
        }
    }

    @Test
    void aDbKeptAfterItsEffectIsAViolation() {
        VerificationResult result = verify(keptDb("kept.exec('DELETE FROM room')"));

        assertTrue(result.isViolationFound());
        String description = result.getViolation().orElseThrow().describe();
        assertTrue(description.contains("only while its effect runs"), description);
    }

    @Test
    void aDbStillKeptWhenTheStateIsCopiedIsAViolationWhenUsed() {
        VerificationResult result = verify(program(DAL,
                "let kept",
                "ctx.effect('keep', function (db) { kept = db })",
                bthread("bt",
                        "sync({request: Event('keep')})",
                        "sync({request: Event('a')})",
                        "kept.exec('DELETE FROM room')")));

        assertTrue(result.isViolationFound());
        String description = result.getViolation().orElseThrow().describe();
        assertTrue(description.contains("only while its effect runs"), description);
    }

    @Test
    void keptDbsDoNotTellStatesApart() {
        VerificationResult result = verify(program(DAL,
                "let kept",
                "ctx.effect('keep', function (db) { kept = db })",
                bthread("bt",
                        "while (true) {",
                        "  sync({request: Event('keep')})",
                        "  sync({request: Event('a')})",
                        "}")));

        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        assertTrue(result.getScannedStatesCount() < 10, "states: " + result.getScannedStatesCount());
    }

    @Test
    void namedQueriesTakeNoParameters() {
        assertEquals(List.of("threw"), runWithDal(bthread("bt",
                "try { ctx.runQuery('Occupied', {o: true}) } catch (e) {",
                "  if (String(e).includes('take no parameters')) sync({request: Event('threw')})",
                "}")));
        assertViolationLeavingContextUnchanged(
                "ctx.effect('params', function () { ctx.runQuery('Occupied', {o: true}) })", "params",
                "take no parameters");
    }

    @Test
    void anAdHocReadMayNotRepeatAColumnLabel() {
        assertEquals(List.of("threw", "threw"), runWithDal(bthread("bt",
                "const check = function (sql) {",
                "  try { ctx.runQuery(sql) } catch (e) {",
                "    if (String(e).includes(\"two result columns named 'id'\")) sync({request: Event('threw')})",
                "  }",
                "}",
                "check('SELECT a.id, b.id FROM room a, room b')",
                "check('SELECT id, id FROM room WHERE occupied')")));
        assertViolationLeavingContextUnchanged(
                "ctx.effect('twice', function (db) { db.query('SELECT id, id FROM room') })", "twice",
                "two result columns named 'id'");
    }

    @Test
    void assigningTheProtoOfARowThrowsLikeAnyAssignment() {
        assertEquals(List.of("threw", "threw", "r1"), runWithDal(bthread("bt",
                "const r = ctx.runQuery('SELECT * FROM room')[0]",
                "const check = function (value) {",
                "  try { r.__proto__ = value } catch (e) {",
                "    if (String(e).includes(\"read-only (column '__proto__')\")) sync({request: Event('threw')})",
                "  }",
                "}",
                "check({})",
                "check(null)",
                "sync({request: Event(r.id)})")));
    }

    @Test
    void removingTheReservedKeyFailsTheRun() {
        Exception error = runToError(program(DAL, bthread("bt",
                "bp.store.remove('COBP.context')",
                "sync({request: Event('x')})")));

        assertTrue(error instanceof BPjsRuntimeException, error.toString());
        assertTrue(error.getMessage().contains("COBP.context"), error.getMessage());
    }

    @Test
    void removingTheReservedKeyIsAViolation() {
        assertTrue(violationOf(bthread("bt",
                "bp.store.remove('COBP.context')",
                "sync({request: Event('x')})")).contains("COBP.context"));
    }

    private static final String RESERVED = "B-threads may not write the store key COBP.context";

    private static final String ENTER_R1 = "sync({request: Event('enter', {room: 'r1'})})";

    /** The ids of the occupied rooms in the context of a snapshot. */
    private static List<Object> occupied(BProgram bprog, BProgramSyncSnapshot snapshot) {
        ContextImage image = (ContextImage) snapshot.getDataStore().get(ContextBProgram.STORE_KEY);
        return ContextBProgram.engineOf(bprog)
                .select(image, "SELECT id FROM room WHERE occupied ORDER BY id", ParamSource.NONE).rows().stream()
                .map(row -> row[0])
                .collect(Collectors.toList());
    }

    private static List<String> names(List<BEvent> events) {
        return events.stream().map(BEvent::getName).collect(Collectors.toList());
    }

    /**
     * Two verifications of a program with DAL find the refusal of a write of the reserved key, in the step that
     * the last event of the trace starts, or in the first step if the trace is empty. The step that fails leads
     * to no state and is no edge. So a trace of one event gives 1 state, the initial one, and no edge, and an
     * empty trace gives neither. The states of the counterexample hold the initial context.
     */
    private static void assertVerificationRefuses(List<String> trace, String... behaviour) {
        for (int i = 0; i < 2; i++) {
            BProgram bprog = program(DAL, String.join("\n", behaviour));

            VerificationResult result = verify(bprog);

            assertTrue(result.isViolationFound(), "a violation was expected");
            Violation violation = result.getViolation().orElseThrow();
            assertTrue(violation.describe().contains(RESERVED), violation::describe);
            assertEquals(trace, violation.getCounterExampleTrace().getNodes().stream()
                    .flatMap(node -> node.getEvent().stream())
                    .map(BEvent::getName)
                    .collect(Collectors.toList()));
            assertEquals(trace.size(), result.getScannedStatesCount(), "states");
            assertEquals(0, result.getScannedEdgesCount(), "edges");
            violation.getCounterExampleTrace().getNodes().stream()
                    .filter(node -> node.getState() != null)
                    .forEach(node -> assertEquals(List.of(), occupied(bprog, node.getState())));
        }
    }

    /**
     * The run selects the events of the trace, and then reports the refusal. The context of the state the last
     * event was selected in, if there was one, has no occupied room, and the engine holds the given number of
     * images: the initial one and one for each effect that changed it.
     */
    private static void assertRunRefuses(List<String> trace, int images, String... behaviour) {
        BProgram bprog = program(DAL, String.join("\n", behaviour));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        List<BEvent> events = new ArrayList<>();

        Exception error = TestSupport.runToError(bprog, events);

        assertTrue(error.getMessage().contains(RESERVED), error::getMessage);
        assertEquals(trace, names(events));
        assertEquals(trace.size(), recorder.snapshots().size());
        recorder.snapshots().forEach(state -> assertEquals(List.of(), occupied(bprog, state)));
        assertEquals(images, ContextBProgram.engineOf(bprog).imageCount(), "images");
    }

    @Test
    void aWriteOfTheReservedKeyIsReportedBeforeAnotherEventIsSelected() {
        for (String write : List.of("bp.store.put('COBP.context', 1)", "bp.store.remove('COBP.context')")) {
            String writer = bthread("w",
                    "sync({request: Event('a')})",
                    write,
                    ENTER_R1);

            assertRunRefuses(List.of("a"), 1, writer);
            assertVerificationRefuses(List.of("a"), writer);
        }
    }

    @Test
    void aWriteOfTheReservedKeyBeforeTheFirstEventIsRefused() {
        String writer = bthread("w",
                "bp.store.put('COBP.context', 1)",
                ENTER_R1);

        assertRunRefuses(List.of(), 1, writer);
        assertVerificationRefuses(List.of(), writer);
    }

    /**
     * A read needs a context under the key, so after a write that took it away, by another value or by removal,
     * it fails before the b-thread reaches its next sync.
     */
    @Test
    void aReadOfTheContextAfterAWriteOfTheReservedKeyFailsAtOnce() {
        String write = "bp.store.put('COBP.context', 1)";
        String query = "ctx.runQuery('Occupied')";
        // in the first step, before any event
        assertFailsAtOnce(List.of(), bthread("w", write, query, ENTER_R1));
        // in a last step, which no event follows
        assertFailsAtOnce(List.of("enter"), bthread("w", ENTER_R1, write, query));
        assertFailsAtOnce(List.of("enter"), bthread("w", ENTER_R1, "bp.store.remove('COBP.context')", query));
        // a live copy that reads its seed, or asks about it
        for (String read : List.of("room.occupied", "ctx.isActive(room)")) {
            assertFailsAtOnce(List.of("enter"),
                    "ctx.bthread('copy', 'Occupied', function (room) {\n" + write + "\n" + read + "\n})",
                    bthread("w", ENTER_R1));
        }
    }

    /** The context is still under the key, so the read succeeds, and the write is refused at the sync. */
    @Test
    void aReadOfTheContextAfterPuttingItBackSucceedsAndTheWriteIsRefused() {
        for (String write : List.of("bp.store.put('COBP.context', bp.store.get('COBP.context'))",
                "bp.store.keys().forEach(function (k) { bp.store.put(k, bp.store.get(k)) })")) {
            // a last step, which no event follows; a failed assertion instead of the refusal would fail the test
            String writer = bthread("w", ENTER_R1, write, "bp.ASSERT(ctx.runQuery('Occupied').length == 1, 'read')");

            assertRunRefuses(List.of("enter"), 2, writer);
            assertVerificationRefuses(List.of("enter"), writer);
        }
    }

    /** The run and two verifications report the refusal in the step that the last event of the trace starts. */
    private static void assertFailsAtOnce(List<String> trace, String... behaviour) {
        List<BEvent> events = new ArrayList<>();

        Exception error = TestSupport.runToError(program(DAL, String.join("\n", behaviour)), events);

        assertTrue(error.getMessage().contains(RESERVED), error::getMessage);
        assertEquals(trace, names(events));
        assertVerificationRefuses(trace, behaviour);
    }

    /** A b-thread that waits for the entering of r1, writes the key, and ends. */
    private static String writesAfterEnterAndEnds(String write) {
        return bthread("w", "sync({waitFor: Event('enter', {room: 'r1'})})", write);
    }

    @Test
    void aWriteOfTheReservedKeyByABThreadThatThenEndsIsRefused() {
        for (String write : List.of("bp.store.put('COBP.context', 1)", "bp.store.remove('COBP.context')")) {
            String[] behaviour = {
                    writesAfterEnterAndEnds(write),
                    bthread("other", ENTER_R1, "sync({request: Event('x')})")};

            assertRunRefuses(List.of("enter"), 2, behaviour);
            assertVerificationRefuses(List.of("enter"), behaviour);
        }
    }

    @Test
    void aStoreWriteByABThreadThatThenEndsIsApplied() {
        // one event can be selected in each state and no state repeats: 4 states, 3 edges
        assertRunsAndVerifies(List.of("enter", "x", "own=1"), 4, 3,
                writesAfterEnterAndEnds("bp.store.put('own', 1)"),
                bthread("other",
                        ENTER_R1,
                        "sync({request: Event('x')})",
                        "sync({request: Event('own=' + bp.store.get('own'))})"));
    }

    @Test
    void aLiveCopyMayNotWriteTheReservedKey() {
        String[] behaviour = {
                "ctx.bthread('copy', 'Occupied', function (room) {",
                "  bp.store.put('COBP.context', 1)",
                // its effect would occupy r2
                "  sync({request: Event('enter', {room: 'r2'})})",
                "})",
                bthread("w", ENTER_R1)};

        assertRunRefuses(List.of("enter"), 2, behaviour);
        assertVerificationRefuses(List.of("enter"), behaviour);
    }

    @Test
    void clearingTheStoreInALoopIsRefused() {
        String writer = bthread("w",
                "bp.store.put('mine', 1)",
                "sync({request: Event('a')})",
                "bp.store.keys().forEach(function (k) { bp.store.remove(k) })",
                ENTER_R1);

        assertRunRefuses(List.of("a"), 1, writer);
        assertVerificationRefuses(List.of("a"), writer);
    }

    @Test
    void writingEveryStoreEntryBackToItselfIsRefused() {
        // the value of the context's key does not change, but it is written
        String writer = bthread("w",
                "bp.store.put('mine', 1)",
                "sync({request: Event('a')})",
                "bp.store.keys().forEach(function (k) { bp.store.put(k, bp.store.get(k)) })",
                ENTER_R1);

        assertRunRefuses(List.of("a"), 1, writer);
        assertVerificationRefuses(List.of("a"), writer);
    }

    @Test
    void aWriteOfTheReservedKeyThatNoEventFollowsIsRefused() {
        for (String write : List.of("bp.store.put('COBP.context', 1)", "bp.store.remove('COBP.context')",
                "bp.store.keys().forEach(function (k) { bp.store.remove(k) })",
                "bp.store.keys().forEach(function (k) { bp.store.put(k, bp.store.get(k)) })")) {
            // in the last step of the b-thread, and by one that goes on to wait
            for (String then : List.of("", "sync({waitFor: Event('never')})")) {
                String writer = bthread("w", ENTER_R1, write, then);

                assertRunRefuses(List.of("enter"), 2, writer);
                assertVerificationRefuses(List.of("enter"), writer);
            }
        }
    }

    /**
     * BPjs's own storage conflict, which the run and two verifications report in the step that the last event of
     * the trace starts. The state that holds the violation has the given occupied rooms, which are those before
     * the conflicting writes, and neither of them.
     */
    private static void assertStorageConflict(String key, List<String> trace, List<Object> occupiedRooms,
            String... behaviour) {
        TestSupport.Outcomes outcomes = runAndVerify(DAL, String.join("\n", behaviour));

        outcomes.assertAgree();
        assertEquals(trace, outcomes.runEvents);
        assertTrue(outcomes.errors.isEmpty(), outcomes.errors::toString);
        assertEquals(1, outcomes.failedAssertions.size());
        assertTrue(outcomes.failedAssertions.get(0).getMessage().contains("Storage conflict"));
        assertTrue(outcomes.failedAssertions.get(0).getMessage().contains(key));
        for (int i = 0; i < 2; i++) {
            BProgram verified = program(DAL, String.join("\n", behaviour));
            VerificationResult result = verify(verified);
            Violation violation = result.getViolation().orElseThrow();
            assertTrue(violation.describe().contains("Storage conflict"), violation::describe);
            // one state and one edge for each event, and the state that holds the violation
            assertEquals(trace.size() + 1, result.getScannedStatesCount(), "states");
            assertEquals(trace.size(), result.getScannedEdgesCount(), "edges");
            List<BProgramSyncSnapshot> states = violation.getCounterExampleTrace().getNodes().stream()
                    .map(node -> node.getState())
                    .collect(Collectors.toList());
            BProgramSyncSnapshot last = states.get(states.size() - 1);
            assertEquals(occupiedRooms, occupied(verified, last));
            assertFalse(last.getDataStore().containsKey("mine"));
        }
    }

    @Test
    void conflictingWritesOfRegularBThreadsAreBPjsStorageConflict() {
        // before the first event
        assertStorageConflict("mine", List.of(), List.of(),
                bthread("x", "bp.store.put('mine', 1)", "sync({waitFor: Event('never')})"),
                bthread("y", "bp.store.put('mine', 2)", "sync({waitFor: Event('never')})"),
                bthread("z", ENTER_R1));
        // in the step of an effect, which is kept
        for (String key : List.of("mine", "COBP.context")) {
            assertStorageConflict(key, List.of("enter"), List.of("r1"),
                    writesAfterEnterAndEnds("bp.store.put('" + key + "', 1)"),
                    bthread("y", "sync({waitFor: Event('enter', {room: 'r1'})})",
                            "bp.store.put('" + key + "', 2)"),
                    bthread("z", ENTER_R1, "sync({request: Event('x')})"));
        }
    }

    private static final String FORKING = String.join("\n",
            "bp.registerBThread('forker', function () {",
            "  bp.sync({request: bp.Event('enter', {room: 'r1'})})",
            "  const before = ctx.runQuery('Occupied')[0]",
            "  const who = bp.fork() === 1 ? 'child' : 'parent'",
            "  let n = ctx.runQuery('Occupied').length",
            "  bp.ASSERT(n === 1 && before.id === 'r1', who + ' after the fork: ' + n)",
            "  bp.sync({request: bp.Event(who + '=' + n)})",
            "  bp.sync({waitFor: bp.Event('enter', {room: 'r2'})})",
            "  n = ctx.runQuery('Occupied').length",
            "  bp.ASSERT(n === 2, who + ' after the second effect: ' + n)",
            "  bp.sync({request: bp.Event(who + '=' + n)})",
            "})",
            "bp.registerBThread('driver', function () {",
            "  const first = bp.EventSet('', function (e) { return e.name.endsWith('=1') })",
            "  bp.sync({waitFor: first})",
            "  bp.sync({waitFor: first})",
            "  bp.sync({request: bp.Event('enter', {room: 'r2'})})",
            "})");

    @Test
    void forkedBThreadsSeeTheCurrentContext() {
        List<String> trace = runWithDal(FORKING);

        assertEquals(List.of("child=1", "child=2", "enter", "enter", "parent=1", "parent=2"),
                trace.stream().sorted().collect(Collectors.toList()));
    }

    @Test
    void forkedBThreadsSeeTheCurrentContextUnderVerification() {
        VerificationResult result = verify(program(DAL, FORKING));

        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        assertTrue(result.getScannedStatesCount() > 4);
    }

    @Test
    void sqlErrorInEffectIsAViolation() {
        assertTrue(violationOf(
                "ctx.effect('bad', 'UPDATE nosuch SET x = 1')",
                bthread("bt", "sync({request: Event('bad')})")).contains("bad"));
    }

    @Test
    void failedCallInAFunctionEffectIsNoViolationIfCaught() {
        assertFalse(verify(program(DAL,
                "ctx.effect('bad', function (db) { try { db.exec('DROP TABLE room') } catch (e) { } })",
                bthread("bt", "sync({request: Event('bad')})"))).isViolationFound());
    }

    /**
     * The effect updates every room, then makes the call, whose error it catches. The error has the given text,
     * and the update is committed, both when running and when verifying.
     */
    private static void assertCaughtAndTheEffectGoesOn(String call, String messagePart) {
        String effect = "const globalDb = db\n"
                + "ctx.effect('bad', function (db) {\n"
                + "  db.exec(\"UPDATE room SET occupied = TRUE\")\n"
                + "  let message = 'nothing was thrown'\n"
                + "  try { " + call + " } catch (x) { message = String(x.message) }\n"
                + "  bp.ASSERT(message.indexOf(" + jsString(messagePart) + ") >= 0, message)\n"
                + "})";
        TestSupport.Outcomes outcomes = runAndVerify(DAL, effect, bthread("bt",
                "sync({request: Event('bad')})",
                "sync({request: Event('occupied ' + ctx.runQuery('Occupied').length)})"));

        outcomes.assertAgree();
        assertEquals(List.of("bad", "occupied 2"), outcomes.runEvents, () -> call + ": " + outcomes.verification.getViolation().orElseThrow().describe());
        assertFalse(outcomes.verification.isViolationFound(), call);
    }

    @Test
    void aWrongArgumentOfDbCanBeCaught() {
        String[][] calls = {
                {"db.exec(42)", "db.exec: the first argument must be a string, not 42"},
                {"db.query(42)", "db.query: the first argument must be a string, not 42"},
                {"db.exec('DELETE FROM room', 5)", "db.exec: the parameters must be an object, not 5"},
                {"db.query('SELECT * FROM room', 5)", "db.query: the parameters must be an object, not 5"},
                {"db.exec(Object.create(null))", "db.exec: the first argument must be a string"}};
        for (String[] call : calls) {
            assertCaughtAndTheEffectGoesOn(call[0], call[1]);
        }
    }

    /** Each is a call of db or a read of ctx that throws, in a function effect that catches the error. */
    @Test
    void anyCallOfDbOrReadOfCtxThatThrowsCanBeCaught() {
        String badString = "Object.create(String.prototype)";
        String[][] calls = {
                {"db.exec(" + badString + ")", "db.exec: the first argument must be a string"},
                {"db.query(" + badString + ")", "db.query: the first argument must be a string"},
                {"db.query('SELECT 1 AS a, 2 AS a')", "two result columns named 'a'"},
                {"ctx.runQuery(42)", "ctx.runQuery: the first argument must be a string"},
                {"ctx.runQuery('SELECT 1 AS a, 2 AS a')", "two result columns named 'a'"},
                {"ctx.runQuery(" + badString + ")", "ctx.runQuery: the first argument must be a string"},
                {"ctx.runQuery('Occupied', 5)", "ctx.runQuery"},
                {"ctx.isActive(5)", "ctx.isActive"},
                {"ctx.freeze(5)", "ctx.freeze"},
                {"globalDb.exec('DELETE FROM room')", "db is available only inside an effect function"}};
        for (String[] call : calls) {
            assertCaughtAndTheEffectGoesOn(call[0], call[1]);
        }
    }

    @Test
    void failedAssertionInAnEffectIsAFailedAssertionViolation() {
        BProgram bprog = program(DAL,
                String.join("\n",
                        "ctx.effect('check', function (db) {",
                        "  db.exec('UPDATE room SET occupied = TRUE')",
                        "  bp.ASSERT(false, 'broken rule')",
                        "})"),
                bthread("bt", "sync({request: Event('check')})"));

        VerificationResult result = verify(bprog);

        assertTrue(result.isViolationFound());
        Violation violation = result.getViolation().orElseThrow();
        assertTrue(violation instanceof DetectedSafetyViolation, violation.describe());
        SafetyViolationTag tag = ((DetectedSafetyViolation) violation).getDetectedViolation();
        assertTrue(tag instanceof FailedAssertionViolation, tag.toString());
        assertEquals("broken rule", tag.getMessage());
        assertFalse(violation.getCounterExampleTrace().getNodes().isEmpty());
        assertContextUnchanged(bprog, violation.getCounterExampleTrace().getNodes().get(0).getState());
    }

    @Test
    void failedAssertionInAnEffectIsAFailedAssertionOfARun() {
        String[] behaviour = {
                "ctx.effect('check', function (db) {",
                "  db.exec('UPDATE room SET occupied = TRUE')",
                "  bp.ASSERT(false, 'broken rule')",
                "})",
                bthread("bt", "sync({request: Event('check')})")};

        TestSupport.Outcomes outcomes = runAndVerify(DAL, String.join("\n", behaviour));

        outcomes.assertAgree();
        assertTrue(outcomes.errors.isEmpty(), outcomes.errors::toString);
        assertEquals(1, outcomes.failedAssertions.size());
        assertEquals("broken rule", outcomes.failedAssertions.get(0).getMessage());
        BProgram bprog = program(DAL, String.join("\n", behaviour));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        assertThrows(AssertionError.class, () -> run(bprog));
        assertContextUnchanged(bprog, recorder.snapshots().get(0));
    }

    @Test
    void failedAssertionInAnEffectThatCaughtItIsNoFailure() {
        TestSupport.Outcomes outcomes = runAndVerify(DAL,
                "ctx.effect('check', function (db) {\n"
                        + "  db.exec('UPDATE room SET occupied = TRUE')\n"
                        + "  try { bp.ASSERT(false, 'broken rule') } catch (e) { }\n"
                        + "})",
                bthread("bt",
                        "sync({request: Event('check')})",
                        "sync({request: Event('occupied ' + ctx.runQuery('Occupied').length)})"));

        outcomes.assertAgree();
        assertEquals(List.of("check", "occupied 2"), outcomes.runEvents);
        assertFalse(outcomes.verification.isViolationFound());
    }

    @Test
    void verificationThatIgnoresFailedAssertionsGoesOnWithoutTheEffectsChanges() {
        BProgram bprog = program(DAL,
                "ctx.effect('check', function (db) {",
                "  db.exec('UPDATE room SET occupied = TRUE')",
                "  bp.ASSERT(false, 'broken rule')",
                "})",
                bthread("bt", "sync({request: Event('check')})", "bp.ASSERT(false, 'resumed')"));
        DfsBProgramVerifier verifier = new DfsBProgramVerifier();
        ExecutionTraceInspections.DEFAULT_SET.forEach(verifier::addInspection);
        assertTrue(verifier.removeInspection(ExecutionTraceInspections.FAILED_ASSERTIONS));
        List<BProgramSyncSnapshot> states = new ArrayList<>();
        verifier.addInspection(ExecutionTraceInspection.named("recorder", trace -> {
            states.add(trace.getNodes().get(trace.getNodes().size() - 1).getState());
            return Optional.empty();
        }));

        VerificationResult result = assertDoesNotThrow(() -> verifier.verify(bprog));

        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        assertTrue(states.stream().anyMatch(state -> !state.isStateValid()), "the effect did not run");
        states.forEach(state -> assertContextUnchanged(bprog, state));
    }

    /** The interrupt handler of a later event reads the store, which the effect before it was refused. */
    @Test
    void theRefusalOfBpStoreDoesNotOutlastTheEffect() {
        assertEquals(List.of("go", "stop"), runWithDal(
                "ctx.effect('go', function (db) { db.exec('UPDATE room SET occupied = TRUE') })",
                bthread("interrupted",
                        "bp.setInterruptHandler(function () { bp.store.get('x') })",
                        "sync({waitFor: Event('never'), interrupt: Event('stop')})"),
                bthread("requester", "sync({request: Event('go')})", "sync({request: Event('stop')})")));
    }

    @Test
    void writingARowThrows() {
        assertEquals(List.of("threw", "threw", "threw", "false"), runWithDal(bthread("bt",
                "const r = ctx.runQuery('SELECT * FROM room')[0]",
                "try { r.occupied = true } catch (e) { sync({request: Event('threw')}) }",
                "try { r.extra = 1 } catch (e) { sync({request: Event('threw')}) }",
                "try { delete r.occupied } catch (e) { sync({request: Event('threw')}) }",
                "sync({request: Event(String(r.occupied))})")));
    }

    @Test
    void rowsBehaveAsPlainReadOnlyObjects() {
        assertEquals(List.of("id,occupied", "{id: r1, occupied: false}", "{\"id\":\"r1\",\"occupied\":false}",
                        "true false"),
                runWithDal(bthread("bt",
                        "const r = ctx.runQuery('SELECT * FROM room')[0]",
                        "sync({request: Event(Object.keys(r).join())})",
                        "sync({request: Event('' + r)})",
                        "sync({request: Event(JSON.stringify(r))})",
                        "sync({request: Event(r.hasOwnProperty('id') + ' ' + r.hasOwnProperty('x'))})")));
    }

    @Test
    void verificationCopiesRowsAndFunctionEffects() {
        BProgram bprog = program(DAL,
                "ctx.effect('leave', function (db, e) { db.exec('UPDATE room SET occupied = FALSE') })",
                bthread("bt",
                        "const r = ctx.runQuery('SELECT * FROM room')[0]",
                        "while (true) {",
                        "  sync({request: Event('enter', {room: r.id})})",
                        "  bp.ASSERT(ctx.runQuery('Occupied').length === 1, 'entered')",
                        "  sync({request: Event('leave')})",
                        "  bp.ASSERT(ctx.runQuery('Occupied').length === 0, 'left')",
                        "}"));

        VerificationResult result = verify(bprog);

        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        assertTrue(result.getScannedStatesCount() > 1);
    }

    @Test
    void dbIsNotAvailableInBThreads() {
        assertEquals(List.of("threw", "threw"), runWithDal(bthread("bt",
                "try { db.exec('DELETE FROM room') } catch (e) { sync({request: Event('threw')}) }",
                "try { db.query('SELECT * FROM room') } catch (e) { sync({request: Event('threw')}) }")));
    }

    @Test
    void definitionsInsideBThreadsThrow() {
        assertEquals(List.of("t1", "t2", "t3", "t4", "t5"), runWithDal(bthread("bt",
                "const check = function (call, name, event) {",
                "  try { call() } catch (e) { if (String(e).includes(name)) sync({request: Event(event)}) }",
                "}",
                "check(function () { ctx.schema('CREATE TABLE t(id INT PRIMARY KEY)') }, 'ctx.schema', 't1')",
                "check(function () { ctx.query('x', 'SELECT 1') }, 'ctx.query', 't2')",
                "check(function () { ctx.effect('e', 'SELECT 1') }, 'ctx.effect', 't3')",
                "check(function () { ctx.populate('room', []) }, 'ctx.populate', 't4')",
                "check(function () { ctx.exec('DELETE FROM room') }, 'ctx.exec', 't5')")));
    }

    @Test
    void definitionsInsideEffectsThrow() {
        assertTrue(violationOf(
                "ctx.effect('define', function () { ctx.exec('DELETE FROM room') })",
                bthread("bt", "sync({request: Event('define')})")).contains("ctx.exec"));
    }

    @Test
    void wrongArgumentTypesOfReadsAreOrdinaryErrors() {
        assertEquals(List.of("ctx.runQuery", "ctx.runQuery"),
                runWithDal(bthread("bt",
                        "const failed = []",
                        "const check = function (call, name) {",
                        "  try { call() } catch (e) { if (e.message.includes(name)) failed.push(name) }",
                        "}",
                        "check(function () { ctx.runQuery(1) }, 'ctx.runQuery')",
                        "check(function () { ctx.runQuery('Occupied', 5) }, 'ctx.runQuery')",
                        "for (let i = 0; i < failed.length; i++) sync({request: Event(failed[i])})")));
    }

    /**
     * The program catches the error of each definition call, starts and runs. Returns the caught errors'
     * messages.
     */
    private static String caughtFailure(String... definitions) {
        StringBuilder source = new StringBuilder("const errors = []\n");
        for (String definition : definitions) {
            source.append("try { ").append(definition)
                    .append(" } catch (e) { errors.push(String(e.message === undefined ? e : e.message)) }\n");
        }
        source.append(bthread("bt", "sync({request: Event(errors.length + ' caught: ' + errors.join(' | '))})"));
        TestSupport.Outcomes outcomes = runAndVerify(DAL, source.toString());

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(1, outcomes.runEvents.size());
        String event = outcomes.runEvents.get(0);
        assertTrue(event.startsWith(definitions.length + " caught: "), event);
        return event;
    }

    /** The program does not start, since it does not catch the error of the definition. */
    private static String startFailure(String... topLevel) {
        String behaviour = bthread("bt", "sync({request: Event('started')})");
        String source = String.join("\n", topLevel) + "\n" + behaviour;
        TestSupport.Outcomes outcomes = runAndVerify(DAL, source);

        outcomes.assertAgree();
        assertEquals(List.of(), outcomes.runEvents);
        assertTrue(outcomes.verification.isViolationFound());
        assertEquals(1, outcomes.errors.size());
        assertTrue(outcomes.errors.get(0) instanceof BPjsRuntimeException, outcomes.errors.get(0).toString());
        return outcomes.errors.get(0).getMessage();
    }

    @Test
    void caughtWrongArgumentsDoNotStopTheStart() {
        String message = caughtFailure(
                "ctx.schema(1)",
                "ctx.populate(1, [])",
                "ctx.exec(1)",
                "ctx.query(1, 'SELECT 1')",
                "ctx.effect(1, 'SELECT 1')",
                "ctx.effect('n', 1)");

        assertTrue(message.contains("ctx.schema: the first argument must be a string"), message);
        assertTrue(message.contains("ctx.effect: the effect of n"), message);
    }

    @Test
    void everyArgumentErrorOfADefinitionCanBeCaught() {
        String[][] calls = {
                {"ctx.schema", "ctx.schema(1)"},
                {"ctx.populate", "ctx.populate(1, [])"},
                {"ctx.populate", "ctx.populate('room', 'rows')"},
                {"ctx.exec", "ctx.exec(1)"},
                {"ctx.exec", "ctx.exec('DELETE FROM room', 5)"},
                {"ctx.query", "ctx.query(1, 'SELECT 1')"},
                {"ctx.query", "ctx.query('x', 1)"},
                {"ctx.query", "ctx.query('x', 'SELECT * FROM room', {key: 'id'})"},
                {"ctx.effect", "ctx.effect(1, 'SELECT 1')"},
                {"ctx.effect", "ctx.effect('n', 1)"},
                {"ctx.bthread", "ctx.bthread(1, 'Occupied', function () {})"},
                {"ctx.bthread", "ctx.bthread('c', 1, function () {})"},
                {"ctx.bthread", "ctx.bthread('c', 'Occupied', 1)"}};
        for (String[] call : calls) {
            String message = caughtFailure(call[1]);

            assertTrue(message.contains(call[0] + ": "), call[1] + ": " + message);
        }
    }

    /** Values that fail when turned into text the usual way. */
    private static final String[] UNPRINTABLE = {
            "Object.create(null)",
            "({toString: function () { throw new Error('no text') }})",
            "Symbol('s')"};

    @Test
    void anArgumentThatCannotBeTurnedIntoTextGivesAnErrorThatCanBeCaught() {
        String[][] calls = {
                {"ctx.schema", "ctx.schema(%s)"},
                {"ctx.populate", "ctx.populate(%s, [])"},
                {"ctx.exec", "ctx.exec(%s)"},
                {"ctx.query", "ctx.query(%s, 'SELECT id FROM room')"},
                {"ctx.effect", "ctx.effect(%s, 'SELECT 1')"},
                {"ctx.bthread", "ctx.bthread(%s, 'Occupied', function () {})"}};
        for (String value : UNPRINTABLE) {
            for (String[] call : calls) {
                String definition = String.format(call[1], value);
                String message = caughtFailure(definition);

                assertTrue(message.contains(call[0] + ": "), definition + ": " + message);
            }
        }
    }

    @Test
    void aDefinitionThatThrowsWhileReadingItsArgumentsCanBeCaught() {
        String message = caughtFailure("ctx.bthread('c', 'Occupied', function () {},"
                + " {get endWithContext() { throw new Error('no option') }})");

        assertEquals("1 caught: no option", message);
    }

    @Test
    void whatAnArgumentThrewIsWhatIsCaught() {
        String bthread = "ctx.bthread('c', 'Occupied', function () {}, {get endWithContext() { %s }})";
        String[][] thrown = {
                {"throw new Error('no option')", "no option"},
                {"throw 'plain text'", "plain text"},
                {"null.x", "Cannot read property"},
                {"throw 5", "5"}};
        for (String[] c : thrown) {
            String message = caughtFailure(String.format(bthread, c[0]));

            assertTrue(message.contains(c[1]), c[0] + ": " + message);
        }
    }

    /** The misuse is a violation when verified, and reaches the listener's error when run. */
    private static void assertMisuseIsAViolation(String misuse, String messagePart) {
        TestSupport.Outcomes outcomes = runAndVerify(DAL, bthread("bt",
                "sync({request: Event('enter', {room: 'r1'})})",
                misuse,
                "sync({request: Event('after')})"));

        outcomes.assertAgree();
        assertEquals(List.of("enter"), outcomes.runEvents);
        assertEquals(1, outcomes.errors.size());
        assertTrue(outcomes.errors.get(0).getMessage().contains(messagePart), outcomes.errors.get(0).getMessage());
        String description = outcomes.verification.getViolation().orElseThrow().describe();
        assertTrue(description.contains(messagePart), description);
    }

    @Test
    void usingDbInABThreadIsAViolation() {
        assertMisuseIsAViolation("db.exec('DELETE FROM room')", "db is available only inside an effect function");
        assertMisuseIsAViolation("db.query('SELECT * FROM room')", "db is available only inside an effect function");
    }

    @Test
    void aWrongArgumentOfAReadIsAViolation() {
        assertMisuseIsAViolation("ctx.runQuery(5)", "ctx.runQuery: the first argument must be a string");
    }

    @Test
    void aDefinitionInABThreadIsAViolationThatSaysWhereDefinitionsBelong() {
        for (String call : new String[]{"ctx.schema(5)", "ctx.populate(5)", "ctx.exec(5)", "ctx.query(5)",
                "ctx.effect(5)", "ctx.bthread(5)"}) {
            String name = call.substring(0, call.indexOf('('));

            assertMisuseIsAViolation(call, name + " can be called only from top-level program code");
        }
    }

    @Test
    void queryHasNoKeyOption() {
        BProgram bprog = program(DAL, "ctx.query('x', 'SELECT * FROM room', {key: 'id'})");

        RuntimeException e = assertThrows(RuntimeException.class, bprog::setup);

        assertTrue(e.getMessage().contains("primary keys"), e.getMessage());
        assertTrue(e.getMessage().contains("no key option"), e.getMessage());
    }

    @Test
    void aCaughtFailedPopulateDoesNotStopTheStart() {
        String message = caughtFailure("ctx.populate('room', [{id: undefined}])");

        assertTrue(message.contains("populate('room')"), message);
    }

    @Test
    void nonReadInRunQueryThrows() {
        assertEquals(List.of("threw", "n=2"), runWithDal(bthread("bt",
                "try { ctx.runQuery('DELETE FROM room') } catch (e) { sync({request: Event('threw')}) }",
                "sync({request: Event('n=' + ctx.runQuery('SELECT * FROM room').length)})")));
    }

    @Test
    void writingTheReservedKeyIsAViolation() {
        assertTrue(violationOf(bthread("bt",
                "bp.store.put('COBP.context', 1)",
                "sync({request: Event('x')})")).contains("COBP.context"));
    }

    @Test
    void readingOutsideBThreadOrEffectFails() {
        BProgram bprog = program(DAL, "ctx.runQuery('Occupied')");

        BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class, bprog::setup);

        assertTrue(e.getMessage().contains("only from a b-thread, an interrupt handler or an effect"), e.getMessage());
    }

    @Test
    void contextBProgramLoadsTheLibrariesAndItsResources() {
        try (ContextBProgram bprog = new ContextBProgram("EffectsAndReads/rooms.js")) {
            assertNotNull(bprog.getEngine());
            assertEquals(List.of("enter", "n=1"), run(bprog));
            assertThrows(UnsupportedOperationException.class,
                    () -> bprog.setStorageModificationStrategy(StorageModificationStrategy.PASSTHROUGH));
        }
    }

    private static final String GO_DAL = String.join("\n",
            "ctx.schema(`CREATE TABLE t(id INT PRIMARY KEY)`)",
            "ctx.populate('t', [{id: 1}])",
            "ctx.query('T', `SELECT * FROM t`)");

    @Test
    void anEffectThatChangesItsEventDoesNotKeepAnEndedCopyAlive() {
        TestSupport.Outcomes outcomes = runAndVerify(GO_DAL,
                "ctx.effect('go', function (db, e) { e.data.done = true; db.exec('DELETE FROM t') })",
                "ctx.bthread('copy', 'T', function (seed) {",
                "  sync({request: Event('go', {done: false})})",
                "  bp.ASSERT(false, 'the ended copy continued')",
                "})");

        outcomes.assertAgree();
        assertEquals(List.of("go"), outcomes.runEvents);
        assertFalse(outcomes.verification.isViolationFound());
    }

    @Test
    void bthreadsDoNotSeeWhatAnEffectDidToItsEvent() {
        TestSupport.Outcomes outcomes = runAndVerify(GO_DAL,
                "ctx.effect('go', function (db, e) {",
                "  e.data.done = true",
                "  e.data.nested.list.push(2)",
                "  e.data.nested.list[0] = 9",
                "  e.data.added = {}",
                "  e.data = null",
                "})",
                bthread("bt", "sync({request: Event('go', {done: false, nested: {list: [1]}})})"),
                bthread("waiter",
                        "const e = sync({waitFor: bp.EventSet('go', function (x) { return x.name == 'go' })})",
                        "bp.ASSERT(JSON.stringify(e.data) == '{\"done\":false,\"nested\":{\"list\":[1]}}',",
                        "    'changed to ' + JSON.stringify(e.data))"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound(),
                () -> outcomes.verification.getViolation().orElseThrow().describe());
    }

    @Test
    void anEffectDoesNotSeeWhatThePreviousOneDidToTheEvent() {
        TestSupport.Outcomes outcomes = runAndVerify(GO_DAL,
                "ctx.effect('go', function (db, e) { bp.ASSERT(e.data.n === 0, 'n=' + e.data.n); e.data.n++ })",
                bthread("bt",
                        "const go = Event('go', {n: 0})",
                        "sync({request: go})",
                        "sync({request: go})"));

        outcomes.assertAgree();
        assertEquals(List.of("go", "go"), outcomes.runEvents);
        assertFalse(outcomes.verification.isViolationFound());
    }

    @Test
    void aSeedInTheEventOfAnEffectIsTheSameLiveSeed() {
        assertEquals(List.of("go"), run(program(GO_DAL,
                "const given = []",
                "ctx.effect('go', function (db, e) {",
                "  bp.ASSERT(ctx.isActive(e.data.list[0].seed), 'not a live seed')",
                "  given.push(e.data.list[0].seed)",
                "})",
                "ctx.bthread('copy', 'T', function (seed) {",
                "  sync({request: Event('go', {list: [{seed: seed}]})})",
                "  bp.ASSERT(given[0] === seed, 'another object')",
                "})")));
    }

    @Test
    void theCopyOfAnEventKeepsWhatItsDataIs() {
        TestSupport.Outcomes outcomes = runAndVerify(GO_DAL,
                "ctx.effect('text', function (db, e) { bp.ASSERT(e.name == 'text' && e.data == 'a', e.name + ' ' + e.data) })",
                "ctx.effect('none', function (db, e) { bp.ASSERT(e.data === null, 'none: ' + e.data) })",
                "ctx.effect('object', function (db, e) {",
                "  bp.ASSERT(e.data.one === e.data.other, 'one object twice')",
                "  bp.ASSERT(e.data.twice === 2, 'getter')",
                "  bp.ASSERT(e.data.list.length === 3 && !(1 in e.data.list), 'sparse array')",
                "})",
                bthread("bt",
                        "sync({request: Event('text', 'a')})",
                        "sync({request: Event('none')})",
                        "const data = {n: 1, get twice() { return 2 * this.n }, list: [1, , 3]}",
                        "data.one = data.other = {}",
                        "const e = bp.Event('object', data)",
                        "sync({request: e})"));

        assertTrue(outcomes.errors.isEmpty(), outcomes.errors::toString);
        assertTrue(outcomes.failedAssertions.isEmpty(), () -> outcomes.failedAssertions.get(0).getMessage());
        assertEquals(List.of("text", "none", "object"), outcomes.runEvents);
    }

    /** By v, descending, the ids are 2, 3, 1; by identity they are 1, 2, 3. */
    private static final String ITEMS = String.join("\n",
            "ctx.schema(`CREATE TABLE item(id INT PRIMARY KEY, v INT); CREATE TABLE log(id INT PRIMARY KEY)`)",
            "ctx.populate('item', [{id: 1, v: 10}, {id: 2, v: 30}, {id: 3, v: 20}])",
            "ctx.query('Descending', `SELECT * FROM item ORDER BY v DESC`)",
            "ctx.query('ByValue', `SELECT v, id FROM item`)",
            "const ids = function (query) {",
            "  const rows = ctx.runQuery(query), result = []",
            "  for (let i = 0; i < rows.length; i++) result.push(rows[i].id)",
            "  return result.join()",
            "}",
            "const expect = function (query, expected) {",
            "  bp.ASSERT(ids(query) == expected, query + ': ' + ids(query) + ', not ' + expected)",
            "}");

    @Test
    void aNamedQueryComesInItsOwnOrderEverywhere() {
        TestSupport.Outcomes outcomes = runAndVerify(ITEMS,
                // each changes the order, so verification explores both ways to the same final order
                "ctx.effect('first', function (db) {",
                "  db.exec('UPDATE item SET v = 40 WHERE id = 1')",
                "  bp.ASSERT(ids('Descending').indexOf('1,') == 0, 'first effect: ' + ids('Descending'))",
                "})",
                "ctx.effect('last', `UPDATE item SET v = 0 WHERE id = 2`)",
                "ctx.effect('look', function () { expect('Descending', '1,3,2') })",
                bthread("a", "expect('Descending', '2,3,1')", "sync({request: Event('first')})"),
                bthread("b", "sync({request: Event('last')})"),
                bthread("looker",
                        "const seen = {first: false, last: false}",
                        "for (var i = 0; i < 2; i++) {",
                        "  var e = sync({waitFor: [Event('first'), Event('last')]})",
                        "  seen[e.name] = true",
                        "}",
                        "expect('Descending', '1,3,2')",
                        "sync({request: Event('look')})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound(),
                () -> outcomes.verification.getViolation().orElseThrow().describe());
        assertTrue(outcomes.verifiedPaths.contains(List.of("first", "last", "look")), outcomes.verifiedPaths::toString);
        assertTrue(outcomes.verifiedPaths.contains(List.of("last", "first", "look")), outcomes.verifiedPaths::toString);
    }

    @Test
    void aNamedQueryWithoutOrderByComesInTheOrderOfAllItsColumns() {
        TestSupport.Outcomes outcomes = runAndVerify(ITEMS,
                "ctx.effect('look', function () { expect('ByValue', '1,3,2') })",
                bthread("bt", "expect('ByValue', '1,3,2')", "sync({request: Event('look')})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound(),
                () -> outcomes.verification.getViolation().orElseThrow().describe());
    }

    @Test
    void aNamedQueryKeepsItsOrderWhenItsImageIsLoadedAgain() {
        BProgram bprog = program(ITEMS,
                "ctx.effect('raise', `UPDATE item SET v = 40 WHERE id = 1`)",
                bthread("bt", "sync({request: Event('idle')})"));
        run(bprog);
        ContextEngine engine = ContextBProgram.engineOf(bprog);
        ContextImage initial = engine.start();

        ContextImage raised = engine.applyEffect(initial, "raise", ParamSource.NONE, null);
        engine.select(initial, "SELECT * FROM item", ParamSource.NONE);

        assertEquals(List.of(1L, 2L, 3L), engine.results(raised, "Descending").rowsInQueryOrder().stream()
                .map(row -> row[0]).collect(Collectors.toList()));
    }

    @Test
    void aDuplicateIdentityReadInAnEffectCanBeCaught() {
        TestSupport.Outcomes outcomes = runAndVerify(
                "ctx.schema(`CREATE TABLE person(id INT PRIMARY KEY); CREATE TABLE visit(n INT PRIMARY KEY, person INT)`)",
                "ctx.populate('person', [{id: 1}])",
                "ctx.populate('visit', [{n: 1, person: 1}])",
                "ctx.query('Visitors', `SELECT p.id FROM person p JOIN visit v ON v.person = p.id`)",
                "ctx.effect('visit', function (db) {",
                "  db.exec('INSERT INTO visit VALUES (2, 1)')",
                "  let message = 'nothing was thrown'",
                "  try { ctx.runQuery('Visitors') } catch (e) { message = String(e.message) }",
                "  bp.ASSERT(message.indexOf('same identity') >= 0, message)",
                "  db.exec('DELETE FROM visit WHERE n = 2')",
                "})",
                bthread("bt", "sync({request: Event('visit')})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(List.of("visit"), outcomes.runEvents);
    }

    /** Statements using state that is not part of the context: a read and a change of each form. */
    private static final String[][] OUTSIDE_STATE = {
            {"session variable", "SELECT id, SET(@x, 1) FROM room",
                    "UPDATE room SET occupied = @x IS NULL"},
            {"_ROWID_", "SELECT id, _rowid_ FROM room", "DELETE FROM room WHERE _ROWID_ = 1"},
            {"_ROWID_", "SELECT id, r.\"_RowId_\" FROM room r", "DELETE FROM room WHERE `_rowid_` = 1"},
            {"FINAL TABLE", "SELECT * FROM FINAL /* c */ TABLE(UPDATE room SET occupied = TRUE)",
                    "INSERT INTO room SELECT id || 'x', occupied FROM FINAL TABLE (DELETE FROM room)"},
            {"NEW TABLE", "SELECT * FROM new table(UPDATE room SET occupied = TRUE)",
                    "INSERT INTO room SELECT id || 'x', occupied FROM NEW TABLE (DELETE FROM room)"},
            {"OLD TABLE", "SELECT * FROM OLD\nTABLE (DELETE FROM room)",
                    "INSERT INTO room SELECT id || 'x', occupied FROM OLD TABLE (DELETE FROM room)"}};

    @Test
    void aReadOfStateOutsideTheContextIsRejected() {
        for (String[] form : OUTSIDE_STATE) {
            assertMisuseIsAViolation("ctx.runQuery(" + jsString(form[1]) + ")", form[0]);
        }
    }

    @Test
    void anEffectUsingStateOutsideTheContextIsRejected() {
        for (String[] form : OUTSIDE_STATE) {
            String statement = jsString(form[2]);
            String sqlEffect = startFailure("ctx.effect('bad', " + statement + ")");
            assertTrue(sqlEffect.contains(form[0]), sqlEffect);

            for (String call : new String[]{"db.exec(" + statement + ")", "db.query(" + jsString(form[1]) + ")"}) {
                String violation = violationOf("ctx.effect('bad', function (db) { " + call + " })",
                        bthread("bt", "sync({request: Event('bad')})"));
                assertTrue(violation.contains(form[0]), violation);
            }
        }
    }

    @Test
    void aDefinitionUsingStateOutsideTheContextCanBeCaught() {
        for (String[] form : OUTSIDE_STATE) {
            for (String definition : new String[]{
                    "ctx.query('bad', " + jsString(form[1]) + ")",
                    "ctx.exec(" + jsString(form[2]) + ")",
                    "ctx.schema(" + jsString("CREATE VIEW v AS " + form[1]) + ")"}) {
                String message = caughtFailure(definition);

                assertTrue(message.contains(form[0]), definition + ": " + message);
            }
        }
    }

    @Test
    void theSameTextInALiteralOrACommentIsAccepted() {
        String text = "'@x _ROWID_ FINAL TABLE( NEW TABLE( OLD TABLE('";
        assertEquals(List.of("set", "n=2"), run(program(DAL,
                "ctx.schema(`CREATE TABLE note(id VARCHAR DEFAULT " + text + " PRIMARY KEY) -- @x _ROWID_`)",
                "ctx.exec(`INSERT INTO note VALUES (" + text + ") /* OLD TABLE( */`)",
                "ctx.query('Notes', `SELECT * FROM note WHERE id = " + text + " // _ROWID_`)",
                "ctx.effect('set', `INSERT INTO note VALUES ('b' || " + text + ")`)",
                bthread("bt",
                        "sync({request: Event('set')})",
                        "const n = ctx.runQuery(`SELECT id FROM note WHERE id <> " + text + " || 'z'`).length",
                        "sync({request: Event('n=' + n)})"))));
    }

    private static String jsString(String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'";
    }

    @Test
    void parametersAreReadFromJavaMaps() {
        BProgram bprog = program(DAL,
                "ctx.effect('set', `UPDATE room SET occupied = TRUE WHERE id = :room OR id = :other.room`)",
                "ctx.effect('again', function (db, e) {",
                "  db.exec('UPDATE room SET occupied = FALSE WHERE id = :room OR id = :other.room', e.data)",
                "})",
                bthread("bt",
                        "sync({waitFor: Event('never')})"));
        bprog.enqueueExternalEvent(new BEvent("set", Map.of("room", "r1", "other", Map.of("room", "r2"))));
        bprog.enqueueExternalEvent(new BEvent("again", Map.of("room", "r1", "other", Map.of("room", "r2"))));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        assertEquals(List.of("set", "again"), run(bprog));

        ContextEngine engine = ContextBProgram.engineOf(bprog);
        List<Long> occupied = recorder.snapshots().stream()
                .map(s -> (ContextImage) s.getDataStore().get(ContextBProgram.STORE_KEY))
                .map(image -> (long) engine.select(image, "SELECT * FROM room WHERE occupied", ParamSource.NONE)
                        .rows().size())
                .collect(Collectors.toList());
        assertEquals(List.of(0L, 2L), occupied.subList(0, 2));
    }

    @Test
    void aMissingKeyOfAJavaMapIsAMissingParameter() {
        BProgram bprog = program(DAL, "ctx.effect('set', `UPDATE room SET occupied = TRUE WHERE id = :room`)",
                bthread("bt", "sync({waitFor: Event('never')})"));
        bprog.enqueueExternalEvent(new BEvent("set", Map.of("n", 5)));

        Exception error = runToError(bprog);

        assertTrue(error.getMessage().contains("No value was given for the parameter :room"), error.getMessage());
    }

    @Test
    void anUnknownQueryNameSaysWhichQueriesThereAre() {
        String defined = "ctx.query('All', 'SELECT * FROM room')";
        for (String read : new String[]{"ctx.runQuery('Typo')", "ctx.runQuery('Typo', {a: 1})"}) {
            String message = violationOf(defined, bthread("bt", read));

            assertTrue(message.contains("There is no query 'Typo'. The queries are: Occupied, All"), message);
        }
        assertEquals(List.of("look"), runWithDal(defined,
                "ctx.effect('look', function () {",
                "  let message = 'nothing was thrown'",
                "  try { ctx.runQuery('Typo') } catch (e) { message = String(e.message) }",
                "  bp.ASSERT(message.indexOf('no query') >= 0, message)",
                "})",
                bthread("bt", "sync({request: Event('look')})")));
    }

    @Test
    void installRefusesABProgramWithAStorageStrategyOfItsOwn() {
        BProgram bprog = new StringBProgram("");
        StorageModificationStrategy own = new StorageModificationStrategy() {
            @Override
            public StorageConsolidationResult.Success incomingModifications(
                    StorageConsolidationResult.Success modifications, BProgramSyncSnapshot bpss,
                    Set<BThreadSyncSnapshot> nextRoundBThreads) {
                return modifications;
            }

            @Override
            public StorageConsolidationResult resolve(StorageConsolidationResult.Conflict conflict,
                    BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
                return conflict;
            }
        };
        bprog.setStorageModificationStrategy(own);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ContextBProgram.install(bprog, true));

        assertTrue(e.getMessage().contains("StorageModificationStrategy"), e.getMessage());
        assertSame(own, bprog.getStorageModificationStrategy());
    }

    @Test
    void aBoundQueryNamingATableWithAnIgnorableCharacterIsReRun() {
        // H2 reads the soft hyphen as part of the name, so this is a second table, not "item"
        assertEquals(List.of("add", "added 1"), run(program(
                "ctx.schema(`CREATE TABLE it\u00adem(id INT PRIMARY KEY)`)",
                "ctx.query('Items', `SELECT * FROM it\u00adem`)",
                "ctx.effect('add', `INSERT INTO it\u00adem VALUES (1)`)",
                "ctx.bthread('item', 'Items', function (item) { sync({request: Event('added ' + item.id)}) })",
                bthread("bt", "sync({request: Event('add')})"))));
    }

    private static final String NUMBERS = String.join("\n",
            "ctx.schema(`CREATE TABLE t(id INT PRIMARY KEY, n INT)`)",
            "ctx.populate('t', [{id: 1, n: 1}])");

    /** The use of the parameters is a violation, which says that the value is undefined. */
    private static void assertUndefinedIsRefused(String effect, String request) {
        TestSupport.Outcomes outcomes = runAndVerify(NUMBERS, effect, bthread("bt", request));

        outcomes.assertAgree();
        assertTrue(outcomes.verification.isViolationFound(), "no violation for " + effect + " " + request);
        assertTrue(outcomes.errors.get(0).getMessage().contains("undefined value"),
                outcomes.errors.get(0).getMessage());
    }

    @Test
    void anUndefinedParameterOfAnSqlEffectIsAnError() {
        assertUndefinedIsRefused("ctx.effect('set', `UPDATE t SET n = :n`)",
                "sync({request: Event('set', {n: undefined})})");
        assertUndefinedIsRefused("ctx.effect('set', `UPDATE t SET n = :a.n`)",
                "sync({request: Event('set', {a: {n: undefined}})})");
    }

    @Test
    void anUndefinedParameterOfAReadIsAnError() {
        assertUndefinedIsRefused("", "ctx.runQuery('SELECT * FROM t WHERE n = :n', {n: undefined})");
    }

    @Test
    void anUndefinedParameterOfDbExecIsAnError() {
        assertUndefinedIsRefused("ctx.effect('set', function (db) { db.exec('UPDATE t SET n = :n', {n: undefined}) })",
                "sync({request: Event('set')})");
    }

    @Test
    void anUndefinedParameterOfCtxExecCanBeCaught() {
        String message = caughtFailure("ctx.exec('DELETE FROM room WHERE id = :n', {n: undefined})");

        assertTrue(message.contains("undefined value"), message);
    }

    @Test
    void anInheritedPropertyIsAParameter() {
        TestSupport.Outcomes outcomes = runAndVerify(NUMBERS,
                "ctx.effect('set', `UPDATE t SET n = :n + :a.m`)",
                bthread("bt",
                        "const inherited = Object.create({n: 9, get m() { return 1 }})",
                        "sync({request: Event('set', {n: inherited.n, a: inherited})})",
                        "const data = Object.create({n: 9, a: Object.create({m: 1})})",
                        "sync({request: Event('set', data)})",
                        "bp.ASSERT(ctx.runQuery('SELECT * FROM t WHERE n = :n + 1', data).length == 1, 'read')"));

        outcomes.assertAgree();
        assertEquals(List.of("set", "set"), outcomes.runEvents);
        assertFalse(outcomes.verification.isViolationFound(),
                () -> outcomes.verification.getViolation().orElseThrow().describe());
    }

    @Test
    void stateOutsideTheContextIsRejectedAfterALiteralOrAQuotedName() {
        String[] reads = {
                "SELECT id FROM room WHERE id = 'a' AND _ROWID_ > 0",
                "SELECT 'x' AS x, _ROWID_ AS r FROM room",
                "SELECT \"id\", _ROWID_ AS r FROM room"};
        for (String read : reads) {
            assertMisuseIsAViolation("ctx.runQuery(" + jsString(read) + ")", "_ROWID_");
        }
        String effect = startFailure("ctx.effect('bad', "
                + jsString("DELETE FROM room WHERE id = 'a' AND _ROWID_ = 1") + ")");
        assertTrue(effect.contains("_ROWID_"), effect);
        String view = caughtFailure("ctx.schema("
                + jsString("CREATE VIEW v AS SELECT 'q' AS q, _ROWID_ AS r FROM room") + ")");
        assertTrue(view.contains("_ROWID_"), view);
    }

    @Test
    void aDeltaTableWrittenWithANoBreakSpaceIsRejected() {
        assertMisuseIsAViolation("ctx.runQuery('SELECT id FROM FINAL\u00a0TABLE(UPDATE room SET occupied = TRUE)')",
                "FINAL TABLE");
    }

    /** An event with a member of its own. */
    public static final class RoomEvent extends BEvent {
        private static final long serialVersionUID = 1L;

        RoomEvent() {
            super("set");
        }

        public String getRoom() {
            return "r1";
        }
    }

    @Test
    void aFunctionEffectSeesTheMembersOfAnEventSubclass() {
        BProgram bprog = program(DAL,
                "ctx.effect('set', function (db, e) {",
                "  db.exec('UPDATE room SET occupied = TRUE WHERE id = :id', {id: String(e.getRoom())})",
                "})",
                bthread("bt", "sync({waitFor: bp.EventSet('set', function (e) { return e.name == 'set' })})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})"));
        bprog.enqueueExternalEvent(new RoomEvent());

        assertEquals(List.of("set", "n=1"), run(bprog));
    }

    @Test
    void aJavaStringIsAParameterOfDbExec() {
        BProgram bprog = program(DAL,
                "ctx.effect('r2', function (db, e) {",
                "  db.exec('UPDATE room SET occupied = TRUE WHERE id = :n', {n: e.name})",
                "})",
                bthread("bt", "sync({request: Event('r2')})",
                        "sync({request: Event(String(ctx.runQuery('Occupied')[0].id))})"));

        assertEquals(List.of("r2", "r2"), run(bprog));
    }

    @Test
    void aJavaStringIsAParameterOfRunQuery() {
        assertEquals(List.of("r1", "got r1"), runWithDal(bthread("bt",
                "const e = sync({request: Event('r1')})",
                "const rs = ctx.runQuery('SELECT id FROM room WHERE id = :n', {n: e.name})",
                "sync({request: Event('got ' + rs[0].id)})")));
    }

    @Test
    void aDeltaTableWrittenWithADotlessIIsRejected() {
        assertMisuseIsAViolation("ctx.runQuery('SELECT id FROM F\u0131NAL TABLE(UPDATE room SET occupied = TRUE)')",
                "FINAL TABLE");
        assertMisuseIsAViolation("ctx.runQuery('SELECT _ROW\u0131D_ FROM room')", "_ROWID_");
    }

    @Test
    void keywordsInEitherOfH2sFoldingsAreRejectedInAProgram() {
        assertMisuseIsAViolation("ctx.runQuery('SELECT _ROW\u0130D_ FROM room')", "_ROWID_");
        assertMisuseIsAViolation("ctx.runQuery('SELECT * FROM \uFB01nal TABLE(UPDATE room SET occupied = TRUE)')",
                "FINAL TABLE");
    }

    /** The query reads the table although it spells the name as only H2's folding of case matches. */
    @Test
    void aBoundQueryThatSpellsItsTableWithADotlessIIsReRun() {
        assertEquals(List.of("drop", "n=0"), run(program(
                "ctx.schema(`CREATE TABLE piece(id INT PRIMARY KEY)`)",
                "ctx.populate('piece', [{id: 1}])",
                "ctx.query('Pieces', `SELECT * FROM p\u0131ece`)",
                "ctx.effect('drop', `DELETE FROM piece`)",
                "ctx.bthread('piece', 'Pieces', function (p) { sync({request: Event('alive'), block: Event('alive')}) })",
                bthread("bt", "sync({request: Event('drop')})",
                        "sync({request: Event('n=' + ctx.runQuery('Pieces').length)})"))));
    }

    /** A double has only 53 bits, so the value would be another one if it went through a double. */
    @Test
    void aBigIntParameterKeepsEveryDigit() {
        assertEquals(List.of("set", "ok"), run(program(
                "ctx.schema(`CREATE TABLE big(id INT PRIMARY KEY, n NUMERIC(30))`)",
                "ctx.populate('big', [{id: 1, n: 12345678901234567891n}])",
                "ctx.exec(`INSERT INTO big VALUES (2, :n)`, {n: 12345678901234567892n})",
                "ctx.effect('set', `INSERT INTO big VALUES (3, :n)`)",
                bthread("bt",
                        "sync({request: Event('set', {n: 12345678901234567893n})})",
                        "const rows = ctx.runQuery(`SELECT CAST(n AS VARCHAR) AS n FROM big ORDER BY id`)",
                        "const all = rows[0].n + ' ' + rows[1].n + ' ' + rows[2].n",
                        "sync({request: Event(all == '12345678901234567891 12345678901234567892 12345678901234567893'"
                                + " ? 'ok' : all)})"))));
    }

    @Test
    void installingTwiceIsRejected() {
        BProgram bprog = program(DAL);

        assertThrows(IllegalStateException.class, () -> ContextBProgram.install(bprog, true));
    }

    @Test
    void anInterruptHandlerRunsAfterTheEffectAndReadsTheContextAfterIt() {
        // The handler queues an external event that says what the effect had done, and what a read gave.
        TestSupport.Outcomes outcomes = runAndVerify(DAL,
                "const applied = new java.util.concurrent.atomic.AtomicBoolean()",
                "ctx.effect('go', function (db) {",
                "  db.exec('UPDATE room SET occupied = TRUE')",
                "  applied.set(true)",
                "})",
                bthread("interrupted",
                        "bp.setInterruptHandler(function () {",
                        "  const seen = 'n=' + ctx.runQuery('Occupied').length",
                        "  bp.enqueueExternalEvent(bp.Event('handler: applied=' + applied.get() + ' ' + seen))",
                        "})",
                        "sync({waitFor: Event('never'), interrupt: Event('go')})"),
                bthread("requester", "sync({request: Event('go')})", "sync({waitFor: Event('never')})"));

        outcomes.assertAgree();
        assertFalse(outcomes.verification.isViolationFound());
        assertEquals(List.of("go", "handler: applied=true n=2"), outcomes.runEvents);
    }

    private static final String UNCHANGING = String.join("\n",
            "ctx.effect('vacate', `UPDATE room SET occupied = FALSE WHERE id = :room`)",
            "bthread('bt', function () {",
            "  sync({request: Event('vacate', {room: 'nosuch'})})",
            "  sync({request: Event('after')})",
            "})");

    @Test
    void anEffectThatChangesNothingStoresNothing() {
        BProgram bprog = program(DAL, UNCHANGING);
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        assertEquals(List.of("vacate", "after"), run(bprog));

        BProgramSyncSnapshot before = recorder.snapshots().get(0);
        assertSame(before.getDataStore().get(ContextBProgram.STORE_KEY),
                recorder.snapshots().get(1).getDataStore().get(ContextBProgram.STORE_KEY));
        BEvent vacate = before.getBThreadSnapshots().iterator().next().getSyncStatement().getRequest()
                .iterator().next();
        assertTrue(bprog.getStorageModificationStrategy()
                .eventSelected(vacate, before).getUpdates().isEmpty());
    }

    @Test
    void anEffectThatChangesNothingKeepsTheImageUnderVerification() {
        List<Object> images = new ArrayList<>();
        DfsBProgramVerifier verifier = new DfsBProgramVerifier();
        verifier.addInspection(ExecutionTraceInspection.named("images", trace -> {
            trace.getNodes().forEach(node -> images.add(node.getState().getDataStore().get(ContextBProgram.STORE_KEY)));
            return Optional.empty();
        }));

        VerificationResult result = assertDoesNotThrow(() -> verifier.verify(program(DAL, UNCHANGING)));

        assertFalse(result.isViolationFound());
        assertEquals(3, result.getScannedStatesCount(), "states");
        assertNotNull(images.get(0));
        images.forEach(image -> assertSame(images.get(0), image));
    }
}
