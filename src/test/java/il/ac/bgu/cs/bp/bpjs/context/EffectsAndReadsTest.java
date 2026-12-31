package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.DetectedSafetyViolation;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.FailedAssertionViolation;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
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

    @Test
    void missingParameterFailsAndLeavesContextUnchanged() {
        assertTrue(violationOf(bthread("bt", "sync({request: Event('enter', {})})")).contains("room"));
    }

    @Test
    void sqlErrorInEffectIsAViolation() {
        assertTrue(violationOf(
                "ctx.effect('bad', 'UPDATE nosuch SET x = 1')",
                bthread("bt", "sync({request: Event('bad')})")).contains("bad"));
    }

    @Test
    void failedCallInAFunctionEffectIsAViolationEvenIfCaught() {
        assertTrue(violationOf(
                "ctx.effect('bad', function (db) { try { db.exec('DROP TABLE room') } catch (e) { } })",
                bthread("bt", "sync({request: Event('bad')})")).contains("bad"));
    }

    @Test
    void failedAssertionInAnEffectIsAnAssertionViolation() {
        VerificationResult result = verify(program(DAL,
                "ctx.effect('check', function () { bp.ASSERT(false, 'broken rule') })",
                bthread("bt", "sync({request: Event('check')})")));

        assertTrue(result.isViolationFound());
        Violation violation = result.getViolation().orElseThrow();
        assertTrue(violation instanceof DetectedSafetyViolation, violation.describe());
        assertTrue(((DetectedSafetyViolation) violation).getDetectedViolation() instanceof FailedAssertionViolation);
        assertTrue(violation.describe().contains("broken rule"), violation.describe());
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
    void wrongArgumentTypesNameTheCall() {
        assertEquals(List.of("ctx.schema", "ctx.populate", "ctx.exec", "ctx.query", "ctx.effect",
                        "ctx.effect", "ctx.runQuery", "ctx.runQuery"),
                runWithDal(
                        "const failed = []",
                        "const check = function (call, name) {",
                        "  try { call() } catch (e) { if (e.message.includes(name)) failed.push(name) }",
                        "}",
                        "check(function () { ctx.schema(1) }, 'ctx.schema')",
                        "check(function () { ctx.populate(1, []) }, 'ctx.populate')",
                        "check(function () { ctx.exec(1) }, 'ctx.exec')",
                        "check(function () { ctx.query(1, 'SELECT 1') }, 'ctx.query')",
                        "check(function () { ctx.effect(1, 'SELECT 1') }, 'ctx.effect')",
                        "check(function () { ctx.effect('n', 1) }, 'ctx.effect')",
                        bthread("bt",
                                "check(function () { ctx.runQuery(1) }, 'ctx.runQuery')",
                                "check(function () { ctx.runQuery('Occupied', 5) }, 'ctx.runQuery')",
                                "for (let i = 0; i < failed.length; i++) sync({request: Event(failed[i])})")));
    }

    @Test
    void queryHasNoKeyOption() {
        BProgram bprog = program(DAL, "ctx.query('x', 'SELECT * FROM room', {key: 'id'})");

        RuntimeException e = assertThrows(RuntimeException.class, bprog::setup);

        assertTrue(e.getMessage().contains("primary keys"), e.getMessage());
        assertTrue(e.getMessage().contains("no key option"), e.getMessage());
    }

    @Test
    void aFailedPopulateStopsTheStartEvenIfCaught() {
        BProgram bprog = program(DAL, "try { ctx.populate('room', [{id: undefined}]) } catch (e) { }");

        VerificationResult result = verify(bprog);

        assertTrue(result.isViolationFound());
        String description = result.getViolation().orElseThrow().describe();
        assertTrue(description.contains("populate('room')"), description);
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

        assertTrue(e.getMessage().contains("b-thread or an effect"), e.getMessage());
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

    @Test
    void installingTwiceIsRejected() {
        BProgram bprog = program(DAL);

        assertThrows(IllegalStateException.class, () -> ContextBProgram.install(bprog, true));
    }
}
