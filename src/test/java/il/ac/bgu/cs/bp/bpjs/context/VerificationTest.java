package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.ExecutionTrace;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification of contextual programs. The portable variants copy and compare images by value, so that
 * they fail if images are told apart by reference.
 */
class VerificationTest {

    private static final String LAMP = String.join("\n",
            "ctx.schema('CREATE TABLE lamp(id INT PRIMARY KEY, is_on BOOLEAN)')",
            "ctx.populate('lamp', [{id: 1, is_on: false}])",
            "ctx.effect('on', 'UPDATE lamp SET is_on = TRUE')",
            "ctx.effect('off', 'UPDATE lamp SET is_on = FALSE')",
            "ctx.effect('flip', 'UPDATE lamp SET is_on = NOT is_on')");

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    private static BProgram portable(boolean portable, String... sources) {
        BProgram bprog = program(sources);
        ContextBProgram.engineOf(bprog).setPortableSnapshots(portable);
        return bprog;
    }

    private static VerificationResult verifyWithoutViolation(BProgram bprog) {
        VerificationResult result = verify(bprog);
        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        return result;
    }

    private static void assertStateSpace(long states, long edges, BProgram bprog) {
        VerificationResult result = verifyWithoutViolation(bprog);
        assertAll(
                () -> assertEquals(states, result.getScannedStatesCount(), "states"),
                () -> assertEquals(edges, result.getScannedEdgesCount(), "edges"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void branchesDoNotLeak(boolean portable) {
        VerificationResult result = verifyWithoutViolation(portable(portable,
                "ctx.schema('CREATE TABLE t(id INT PRIMARY KEY, v VARCHAR)')",
                "ctx.populate('t', [{id: 1, v: 'none'}])",
                "ctx.effect('setA', \"UPDATE t SET v = 'a'\")",
                "ctx.effect('setB', \"UPDATE t SET v = 'b'\")",
                "bthread('bt', function () {",
                // ==, since e.name is a Java string, which is never === a JS one
                "  const e = sync({request: [Event('setA'), Event('setB')]})",
                "  const v = ctx.runQuery('SELECT v FROM t')[0].v",
                "  bp.ASSERT(v === (e.name == 'setA' ? 'a' : 'b'), 'saw ' + v + ' after ' + e.name)",
                "})"));

        assertEquals(2, result.getScannedEdgesCount(), "both branches were explored");
    }

    @Test
    void globalVariablesDoNotLeakBetweenBranches() {
        VerificationResult result = verifyWithoutViolation(program(
                "var n = 0",
                "ctx.schema('CREATE TABLE item(id INT PRIMARY KEY)')",
                "ctx.query('Items', 'SELECT * FROM item')",
                "ctx.effect('add1', 'INSERT INTO item VALUES (1)')",
                "ctx.effect('add2', 'INSERT INTO item VALUES (2)')",
                "ctx.bthread('count', 'Items', function (item) {",
                "  n++",
                "  bp.ASSERT(n === 1, 'n=' + n)",
                "})",
                "bthread('adder', function () { sync({request: [Event('add1'), Event('add2')]}) })"));

        assertEquals(2, result.getScannedEdgesCount(), "both branches were explored");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stateAndEdgeCountsOfAToggle(boolean portable) {
        assertStateSpace(2, 2, portable(portable, LAMP,
                "bthread('toggle', function () {",
                "  while (true) {",
                "    sync({request: Event('on')})",
                "    sync({request: Event('off')})",
                "  }",
                "})"));
    }

    /** The b-thread is in the same state after each event, so only the context tells the two states apart. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statesThatDifferOnlyInTheContextAreDifferent(boolean portable) {
        assertStateSpace(2, 2, portable(portable, LAMP,
                "bthread('flipper', function () {",
                "  while (true) sync({request: Event('flip')})",
                "})"));
    }

    /** The two paths to the last state build its image in different orders. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameContextByDifferentPathsIsOneState(boolean portable) {
        assertStateSpace(4, 4, portable(portable,
                "ctx.schema('CREATE TABLE c(id INT PRIMARY KEY, a BOOLEAN, b BOOLEAN)')",
                "ctx.populate('c', [{id: 1, a: false, b: false}])",
                "ctx.effect('setA', 'UPDATE c SET a = TRUE')",
                "ctx.effect('setB', 'UPDATE c SET b = TRUE')",
                "bthread('A', function () { sync({request: Event('setA')}) })",
                "bthread('B', function () { sync({request: Event('setB')}) })"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void liveCopiesTakePartInTheStateSpace(boolean portable) {
        assertStateSpace(6, 7, portable(portable,
                "ctx.schema('CREATE TABLE room(id VARCHAR PRIMARY KEY, kind VARCHAR, occupied BOOLEAN)')",
                "ctx.populate('room', [{id: 'r1', kind: 'office', occupied: true},",
                "                      {id: 'r2', kind: 'kitchen', occupied: false}])",
                "ctx.query('Occupied', 'SELECT * FROM room WHERE occupied')",
                "ctx.effect('enter', 'UPDATE room SET occupied = TRUE WHERE id = :room')",
                "ctx.bthread('light', 'Occupied', function (room) {",
                "  sync({request: Event('on ' + room.id)})",
                "  sync({waitFor: Event('never')})",
                "})",
                "bthread('env', function () { sync({request: Event('enter', {room: 'r2'})}) })"));
    }

    @Test
    void effectErrorIsReportedWithItsTrace() {
        VerificationResult result = verify(program(LAMP,
                "ctx.effect('bad', 'INSERT INTO lamp VALUES (1, TRUE)')",
                "bthread('bt', function () {",
                "  sync({request: Event('a')})",
                "  sync({request: Event('bad')})",
                "})"));

        assertTrue(result.isViolationFound(), "a violation was expected");
        Violation violation = result.getViolation().orElseThrow();
        assertTrue(violation.describe().contains("Effect of event 'bad' failed"), violation::describe);
        List<String> events = violation.getCounterExampleTrace().getNodes().stream()
                .flatMap(node -> node.getEvent().stream())
                .map(BEvent::getName)
                .collect(Collectors.toList());
        assertEquals(List.of("a", "bad"), events);
    }

    /** An SQL effect whose second statement's parameter is read by a getter that reads the database. */
    private static final String READ_DURING_SQL_EFFECT = String.join("\n",
            "ctx.schema('CREATE TABLE t(id INT PRIMARY KEY, v VARCHAR, w VARCHAR)')",
            "ctx.populate('t', [{id: 1, v: 'old', w: 'old'}])",
            "ctx.effect('write', \"UPDATE t SET v = 'new'; UPDATE t SET w = :second\")",
            "bthread('bt', function () {",
            // not enumerable, since BPjs itself calls enumerable getters when it compares sync statements
            "  sync({request: Event('write', Object.defineProperty({}, 'second', {get: function () {",
            "    ctx.runQuery('SELECT v FROM t')",
            "    return 'new'",
            "  }}))})",
            "})");

    @Test
    void sqlEffectCannotReadTheDatabaseWhenRun() {
        BProgram bprog = program(READ_DURING_SQL_EFFECT);
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        Exception error = TestSupport.runToError(bprog);

        assertTrue(error.getMessage().contains("cannot be read while an SQL effect is applied"),
                error::getMessage);
        ContextEngine engine = ContextBProgram.engineOf(bprog);
        ContextImage image = (ContextImage) recorder.snapshots().get(0).getDataStore()
                .get(ContextBProgram.STORE_KEY);
        Object[] row = engine.select(image, "SELECT v, w FROM t", ParamSource.NONE).rows().get(0);
        assertEquals(List.of("old", "old"), List.of(row));
    }

    @Test
    void sqlEffectCannotReadTheDatabaseWhenVerified() {
        VerificationResult result = verify(program(READ_DURING_SQL_EFFECT));

        assertTrue(result.isViolationFound(), "a violation was expected");
        String description = result.getViolation().orElseThrow().describe();
        assertTrue(description.contains("cannot be read while an SQL effect is applied"), description);
    }

    /**
     * A table with one row, a query of it, and a two-column effect. The query's results are cached on the
     * initial image; after touch, the image has none until something reads the query, as long as no contextual
     * b-thread is bound to it.
     */
    private static final String WRITABLE = String.join("\n",
            "ctx.schema('CREATE TABLE t(id INT PRIMARY KEY, v VARCHAR, w VARCHAR)')",
            "ctx.populate('t', [{id: 1, v: 'old', w: 'old'}])",
            "ctx.query('Q', 'SELECT * FROM t')",
            "ctx.effect('touch', \"UPDATE t SET w = 'touched'\")",
            "ctx.effect('write', \"UPDATE t SET v = 'new'; UPDATE t SET w = :second\")",
            // event data whose parameter :second is computed by JS code while the effect is applied
            "function computed(get) { return Object.defineProperty({}, 'second', {get: get}) }");

    /**
     * Runs and verifies a program whose last event is write, which must fail with the SQL effect's refusal and
     * leave the context it was applied to with the given w.
     */
    private static void assertReadRefused(String w, String... behaviour) {
        String source = String.join("\n", behaviour);
        String refusal = "cannot be read while an SQL effect is applied; use a function effect";

        BProgram run = program(WRITABLE, source);
        TestSupport.SnapshotRecorder recorder = run.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());
        Exception error = TestSupport.runToError(run);
        assertTrue(error.getMessage().contains(refusal), error::getMessage);
        assertFalse(error.getMessage().contains("db object"), error::getMessage);
        assertRow(run, recorder.snapshots().get(recorder.snapshots().size() - 1), "old", w);

        BProgram verified = program(WRITABLE, source);
        VerificationResult result = verify(verified);
        assertTrue(result.isViolationFound(), "a violation was expected");
        Violation violation = result.getViolation().orElseThrow();
        assertTrue(violation.describe().contains(refusal), violation::describe);
        // the trace ends with the failed event, which led to no state
        List<ExecutionTrace.Entry> trace = violation.getCounterExampleTrace().getNodes();
        assertRow(verified, trace.get(trace.size() - 2).getState(), "old", w);
    }

    private static void assertRow(BProgram bprog, BProgramSyncSnapshot snapshot, String v, String w) {
        ContextImage image = (ContextImage) snapshot.getDataStore().get(ContextBProgram.STORE_KEY);
        Object[] row = ContextBProgram.engineOf(bprog)
                .select(image, "SELECT v, w FROM t", ParamSource.NONE).rows().get(0);
        assertEquals(List.of(v, w), List.of(row));
    }

    /** A b-thread that requests touch, does what is given, and requests write with a getter that reads. */
    private static String writeAfterTouch(String between, String read) {
        return String.join("\n",
                "bthread('bt', function () {",
                "  sync({request: Event('touch')})",
                between,
                "  sync({request: Event('write', computed(function () { ctx.runQuery('" + read + "'); return 'x' }))})",
                "})");
    }

    /** Nothing read the image the effect is applied to, so it has no result of Q. */
    @ParameterizedTest
    @ValueSource(strings = {"Q", "SELECT v FROM t"})
    void sqlEffectCannotReadWhatIsNotCached(String read) {
        assertReadRefused("touched", writeAfterTouch("", read));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Q", "SELECT v FROM t"})
    void sqlEffectCannotReadWhatWasReadBefore(String read) {
        assertReadRefused("touched", writeAfterTouch("  ctx.runQuery('" + read + "')", read));
    }

    @Test
    void sqlEffectCannotReadWhatIsCachedFromTheStart() {
        assertReadRefused("old",
                "bthread('bt', function () {",
                "  sync({request: Event('write', computed(function () { ctx.runQuery('Q'); return 'x' }))})",
                "})");
    }

    @Test
    void sqlEffectFailsEvenIfTheRefusalIsCaught() {
        assertReadRefused("old",
                "bthread('bt', function () {",
                "  sync({request: Event('write', computed(function () {",
                "    try { ctx.runQuery('Q') } catch (e) {}",
                "    return 'x'",
                "  }))})",
                "})");
    }

    /**
     * Both branches apply the effect to the same image, on which only one of them read the query. They are
     * explored in a random order.
     */
    @Test
    void theVerdictDoesNotDependOnWhatAnotherBranchRead() {
        int violations = 0;
        for (int i = 0; i < 30; i++) {
            VerificationResult result = verify(program(WRITABLE, writeAfterTouch(String.join("\n",
                    "  const e = sync({request: [Event('read'), Event('skip')]})",
                    "  if (e.name == 'read') ctx.runQuery('Q')"), "Q")));
            if (result.isViolationFound()) {
                violations++;
            }
            TestSupport.closeEngines();
        }

        assertEquals(30, violations, "verifications that found a violation");
    }

    @Test
    void sqlEffectCanReadSeeds() {
        String source = String.join("\n",
                "ctx.bthread('writer', 'Q', function (row) {",
                "  sync({request: Event('write', computed(function () {",
                "    return [row.v, ctx.isActive(row), ctx.freeze(row).v, JSON.parse(JSON.stringify(row)).w].join(' ')",
                "  }))})",
                "  const w = ctx.runQuery('Q')[0].w",
                "  bp.ASSERT(w == 'old true old old', w)",
                "  sync({request: Event('written')})",
                "})");

        assertEquals(List.of("write", "written"), run(program(WRITABLE, source)));
        verifyWithoutViolation(program(WRITABLE, source));
    }

    // --- two programs

    private static BProgram counter() {
        return program(
                "ctx.schema('CREATE TABLE counter(id INT PRIMARY KEY, n INT)')",
                "ctx.populate('counter', [{id: 1, n: 0}])",
                "ctx.effect('inc', 'UPDATE counter SET n = n + 1')",
                "bthread('bt', function () {",
                "  for (let i = 1; i <= 3; i++) {",
                "    sync({request: Event('inc')})",
                "    let n = ctx.runQuery('SELECT n FROM counter')[0].n",
                "    bp.ASSERT(n === i, 'n=' + n + ' i=' + i)",
                "  }",
                "})");
    }

    private static BProgram names() {
        return program(
                "ctx.schema('CREATE TABLE name(id VARCHAR PRIMARY KEY)')",
                "ctx.query('Names', 'SELECT * FROM name')",
                "ctx.effect('add', 'INSERT INTO name VALUES (:id)')",
                "ctx.bthread('greet', 'Names', function (name) { sync({request: Event('hi ' + name.id)}) })",
                "bthread('env', function () {",
                "  sync({request: Event('add', {id: 'a'})})",
                "  sync({request: Event('add', {id: 'b'})})",
                "})");
    }

    @Test
    void twoProgramsAtOnceDoNotMix() throws Exception {
        assertStateSpace(4, 3, counter());
        // A state is where env is (at add a, at add b, done) and which live copies still wait for their hi:
        //   0: add a, none      1: add b, a      2: add b, none      3: done, a and b
        //   4: done, b          5: done, a       6: done, none
        // Edges: 0-1, 1-2 (hi a), 1-3 (add b), 2-4, 3-4 (hi a), 3-5 (hi b), 4-6, 5-6.
        assertStateSpace(7, 8, names());

        List<String> countedAlone = run(counter());
        assertEquals(List.of("inc", "inc", "inc"), countedAlone);

        // one step of each in turn
        BProgram first = counter();
        BProgram second = names();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot a = first.setup().start(executor, first.getStorageModificationStrategy());
            BProgramSyncSnapshot b = second.setup().start(executor, second.getStorageModificationStrategy());
            List<String> counted = new ArrayList<>();
            List<String> named = new ArrayList<>();
            boolean progressed = true;
            while (progressed) {
                progressed = false;
                List<BEvent> nextA = List.copyOf(first.getEventSelectionStrategy().selectableEvents(a));
                if (!nextA.isEmpty()) {
                    counted.add(nextA.get(0).getName());
                    a = a.triggerEvent(nextA.get(0), executor, List.of(), first.getStorageModificationStrategy());
                    progressed = true;
                }
                List<BEvent> nextB = second.getEventSelectionStrategy().selectableEvents(b).stream()
                        .sorted((x, y) -> x.getName().compareTo(y.getName()))
                        .collect(Collectors.toList());
                if (!nextB.isEmpty()) {
                    named.add(nextB.get(0).getName());
                    b = b.triggerEvent(nextB.get(0), executor, List.of(), second.getStorageModificationStrategy());
                    progressed = true;
                }
            }
            assertTrue(a.isStateValid() && b.isStateValid());
            assertEquals(List.of("inc", "inc", "inc"), counted);
            assertEquals(List.of("add", "add", "hi a", "hi b"), named);
        } finally {
            executor.shutdown();
        }
    }
}
