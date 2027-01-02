package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.BPjs;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.bprogramio.BProgramIO;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.StorageConsolidationResult;
import il.ac.bgu.cs.bp.bpjs.model.SyncStatement;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionResult;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Context;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveCopiesTest {

    private static final String DAL = String.join("\n",
            "function named(name) { return bp.EventSet(name, function (e) { return e.name == name }) }",
            "ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, kind VARCHAR, occupied BOOLEAN)`)",
            "ctx.populate('room', [{id: 'r1', kind: 'office', occupied: true},",
            "                      {id: 'r2', kind: 'kitchen', occupied: false}])",
            "ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)",
            "ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)",
            "ctx.effect('leave', `UPDATE room SET occupied = FALSE WHERE id = :room`)",
            "ctx.effect('rename', `UPDATE room SET kind = :kind WHERE id = :room`)");

    private static final String ALL_ROOMS = "ctx.query('Room.All', 'SELECT * FROM room')";

    private static final String LEAVE_R1 = "sync({request: Event('leave', {room: 'r1'})})";
    private static final String RENAME_R1 = "sync({request: Event('rename', {room: 'r1', kind: 'lab'})})";

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    private static String bthread(String name, String... body) {
        return "bthread('" + name + "', function () {\n" + String.join("\n", body) + "\n})";
    }

    private static String cbt(String name, String query, String... body) {
        return "ctx.bthread('" + name + "', '" + query + "', function (room) {\n"
                + String.join("\n", body) + "\n})";
    }

    private static String keptAliveCbt(String name, String query, String... body) {
        return "ctx.bthread('" + name + "', '" + query + "', function (room) {\n"
                + String.join("\n", body) + "\n}, {endWithContext: false})";
    }

    private static BProgram withDal(String... behaviour) {
        return program(DAL, String.join("\n", behaviour));
    }

    private static List<String> runWithDal(String... behaviour) {
        return run(withDal(behaviour));
    }

    private static void assertVerifies(BProgram bprog) {
        VerificationResult result = verify(bprog);
        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
    }

    /** Keeps the names of the live copies at each selection. */
    private static final class NameRecorder extends SimpleEventSelectionStrategy {
        private final List<String> events = new ArrayList<>();
        private final List<List<String>> names = new ArrayList<>();

        @Override
        public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectableEvents) {
            Optional<EventSelectionResult> selected = super.select(bpss, selectableEvents);
            selected.ifPresent(result -> {
                events.add(result.getEvent().getName());
                names.add(bpss.getBThreadSnapshots().stream()
                        .map(BThreadSyncSnapshot::getName)
                        .filter(name -> name.startsWith("Live copy: "))
                        .sorted()
                        .collect(Collectors.toList()));
            });
            return selected;
        }

        /** The live copies at the sync where the event was first selected. */
        List<String> liveCopiesAt(String event) {
            return names.get(events.indexOf(event));
        }
    }

    /**
     * Keeps each snapshot and its serialized form at the time of the selection. In a run, b-threads go on to
     * change the variables that their earlier snapshots refer to; a copy read back does not change.
     */
    private static final class SerializingRecorder extends SimpleEventSelectionStrategy {
        private final BProgram bprog;
        private final List<byte[]> serialized = new ArrayList<>();
        private final List<BProgramSyncSnapshot> originals = new ArrayList<>();

        SerializingRecorder(BProgram bprog) {
            this.bprog = bprog;
        }

        @Override
        public Optional<EventSelectionResult> select(BProgramSyncSnapshot bpss, Set<BEvent> selectableEvents) {
            try {
                serialized.add(new BProgramIO(bprog).serialize(bpss));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            originals.add(bpss);
            return super.select(bpss, selectableEvents);
        }
    }

    // --- starting and ending

    @Test
    void liveCopyForEachInitialResult() {
        assertEquals(List.of("on r1"), runWithDal(
                cbt("light", "Occupied", "sync({request: Event('on ' + room.id)})")));
    }

    @Test
    void liveCopyForResultAddedByEffect() {
        assertEquals(List.of("on r1", "enter", "on r2"), runWithDal(
                cbt("light", "Occupied", "sync({request: Event('on ' + room.id)})"),
                bthread("env",
                        "sync({waitFor: Event('on r1')})",
                        "sync({request: Event('enter', {room: 'r2'})})")));
    }

    @Test
    void aNewLiveCopyReadsTheContextAfterTheEffectThatAddedIt() {
        String[] behaviour = {
                cbt("light", "Occupied",
                        "const read = [room.id, room.kind, room.occupied, ctx.runQuery('Occupied').length,",
                        "    ctx.isActive(room)].join(' ')",
                        "if (room.id === 'r2') {",
                        "    bp.ASSERT(read === 'r2 kitchen true 2 true', read)",
                        "    sync({request: Event(read)})",
                        "}"),
                bthread("env", "sync({request: Event('enter', {room: 'r2'})})")};

        assertEquals(List.of("enter", "r2 kitchen true 2 true"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void liveCopyIsNamedAfterCbtAndIdentity() {
        assertEquals(List.of("Live copy: light [r1]"), runWithDal(
                cbt("light", "Occupied", "sync({request: Event(bp.thread.name)})")));
    }

    @Test
    void identityValuesAreEscapedInTheNameOfALiveCopy() {
        BProgram bprog = program(
                "ctx.schema(`CREATE TABLE pair(a VARCHAR, b VARCHAR, PRIMARY KEY(a, b))`)",
                "ctx.populate('pair', [{a: 'a,b', b: 'c'}, {a: 'a', b: 'b,c'}, {a: 'x\\\\y', b: 'z'}])",
                "ctx.query('Pairs', 'SELECT * FROM pair')",
                "ctx.effect('drop', 'DELETE FROM pair WHERE a = :a')",
                cbt("p", "Pairs", "sync({waitFor: Event('never')})"),
                bthread("env",
                        "sync({request: Event('drop', {a: 'a,b'})})",
                        "sync({request: Event('end')})"));
        NameRecorder recorder = bprog.setEventSelectionStrategy(new NameRecorder());

        assertEquals(List.of("drop", "end"), run(bprog));

        String commaFirst = "Live copy: p [a\\,b,c]";
        String commaSecond = "Live copy: p [a,b\\,c]";
        String backslash = "Live copy: p [x\\\\y,z]";
        assertEquals(Arrays.asList(commaSecond, commaFirst, backslash).stream().sorted().collect(Collectors.toList()),
                recorder.liveCopiesAt("drop"));
        assertEquals(Arrays.asList(commaSecond, backslash).stream().sorted().collect(Collectors.toList()),
                recorder.liveCopiesAt("end"));
    }

    @Test
    void aNullIdentityValueIsNotNamedLikeAString() {
        assertEquals("Live copy: c [\\N,null]", ContextStorageStrategy.liveCopyName("c", Arrays.asList(null, "null")));
        assertNotEquals(ContextStorageStrategy.liveCopyName("c", Collections.singletonList(null)),
                ContextStorageStrategy.liveCopyName("c", List.of("\\N")));
    }

    @Test
    void liveCopyEndsWithItsContext() {
        String[] behaviour = {
                cbt("guard", "Occupied",
                        "sync({request: Event('leave', {room: room.id})})",
                        "sync({request: Event('resumed ' + room.id)})"),
                bthread("monitor",
                        "sync({waitFor: Event('resumed r1')})",
                        "bp.ASSERT(false, 'a departed live copy was resumed')")};

        assertEquals(List.of("leave"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void aRegularBThreadNamedAfterNoResultSurvivesContextChanges() {
        assertEquals(List.of("leave", "still here"), runWithDal(
                cbt("guard", "Occupied", "sync({waitFor: Event('never')})"),
                bthread("regular",
                        "sync({waitFor: named('leave')})",
                        "sync({request: Event('still here')})"),
                bthread("env", LEAVE_R1)));
    }

    // --- ending through the interrupt set

    @Test
    void aLiveCopyThatSyncsWithBpSyncEndsWithItsContext() {
        String[] behaviour = {
                cbt("guard", "Occupied",
                        "bp.setInterruptHandler(function () { bthread('report', function () {",
                        "    sync({request: Event('ended')}) }) })",
                        "bp.sync({waitFor: named('leave')})",
                        "bp.sync({request: bp.Event('resumed')})"),
                bthread("env", LEAVE_R1)};

        assertEquals(List.of("leave", "ended"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void aLiveCopyWithItsOwnInterruptIsEndedByItsEventsAndByItsContext() {
        String[] behaviour = {
                cbt("guard", "Occupied",
                        "bp.setInterruptHandler(function () {",
                        "    const report = 'ended ' + room.id",
                        "    bthread(report, function () { sync({request: Event(report)}) })",
                        "})",
                        "bp.sync({waitFor: Event('never'), interrupt: Event('stop ' + room.id)})"),
                bthread("env",
                        "sync({request: Event('stop r1')})",
                        "sync({waitFor: Event('ended r1')})",
                        "sync({request: Event('enter', {room: 'r2'})})",
                        "sync({request: Event('leave', {room: 'r2'})})")};

        assertEquals(List.of("stop r1", "ended r1", "enter", "leave", "ended r2"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void aLiveCopyEndsAlsoInASnapshotThatWasSerializedAndReadBack() throws Exception {
        BProgram bprog = withDal(
                cbt("guard", "Occupied", "sync({waitFor: Event('never'), interrupt: Event('stop')})"),
                bthread("env", LEAVE_R1, "sync({waitFor: Event('never')})"));
        SerializingRecorder recorder = bprog.setEventSelectionStrategy(new SerializingRecorder(bprog));
        run(bprog);

        BProgramIO io = new BProgramIO(bprog);
        BProgramSyncSnapshot read = io.deserialize(recorder.serialized.get(0));
        BProgramSyncSnapshot readAgain = io.deserialize(recorder.serialized.get(0));
        assertEquals(read, readAgain);
        assertEquals(read.hashCode(), readAgain.hashCode());
        assertTrue(bthreadNames(read).contains("Live copy: guard [r1]"), bthreadNames(read).toString());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot next = read.triggerEvent(requestOf(read), executor, List.of(),
                    bprog.getStorageModificationStrategy());
            assertEquals(List.of("env"), bthreadNames(next));
        } finally {
            executor.shutdown();
        }
    }

    private static List<String> bthreadNames(BProgramSyncSnapshot snapshot) {
        return snapshot.getBThreadSnapshots().stream()
                .map(BThreadSyncSnapshot::getName)
                .sorted()
                .collect(Collectors.toList());
    }

    @Test
    void aStepWhoseEffectThrowsEndsNoLiveCopy() throws Exception {
        BProgram bprog = withDal(
                "ctx.effect('boom', function (db) { db.exec('UPDATE room SET occupied = FALSE'); null.x() })",
                cbt("guard", "Occupied", "sync({waitFor: Event('never')})"),
                bthread("env", "sync({waitFor: Event('never')})"));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Context ignored = BPjs.enterRhinoContext()) {
            BProgramSyncSnapshot started = bprog.setup().start(executor, bprog.getStorageModificationStrategy());
            SyncStatement guard = started.getBThreadSnapshots().stream()
                    .filter(bt -> bt.getName().equals("Live copy: guard [r1]"))
                    .findAny().orElseThrow().getSyncStatement();
            BEvent leave = new BEvent("leave", Map.of("room", "r1"));
            BEvent boom = new BEvent("boom");

            bprog.getStorageModificationStrategy().eventSelected(leave, started);
            assertTrue(guard.getInterrupt().contains(leave));
            assertThrows(BPjsRuntimeException.class,
                    () -> bprog.getStorageModificationStrategy().eventSelected(boom, started));

            assertFalse(guard.getInterrupt().contains(leave));
            assertFalse(guard.getInterrupt().contains(boom));
            BProgramSyncSnapshot next = started.triggerEvent(new BEvent("other"), executor, List.of(),
                    bprog.getStorageModificationStrategy());
            assertEquals(List.of("Live copy: guard [r1]", "env"), bthreadNames(next));
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void aLiveCopyEndsThoughItsEffectChangedAnObjectThatItsSyncHolds() {
        // in the requested event, in the sync data and in bp.thread.data: BPjs hashes all three with the b-thread
        String[] syncs = {
                "sync({request: Event('report', stats)})",
                "sync({waitFor: Event('after')}, stats)",
                "bp.thread.data.stats = stats\nsync({waitFor: Event('after')})"};
        for (String sync : syncs) {
            List<String> trace = runWithDal(
                    "const stats = {n: 0}",
                    "ctx.effect('count', function (db) {",
                    "    stats.n++",
                    "    db.exec('UPDATE room SET occupied = FALSE')",
                    "})",
                    cbt("guard", "Occupied", sync, "sync({request: Event('resumed')})"),
                    bthread("env",
                            "const report = named('report')",
                            "sync({request: Event('count'), block: report})",
                            "sync({request: Event('after'), block: report})",
                            "sync({request: Event('end'), block: report})"));

            assertEquals(List.of("count", "after", "end"), trace, sync);
        }
    }

    @Test
    void theEndingOfAStepIsForgottenAtTheNextSynchronization() throws Exception {
        BProgram bprog = withDal(
                cbt("guard", "Occupied", "sync({waitFor: Event('never')})"),
                bthread("env", "sync({waitFor: Event('never')})"));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Context ignored = BPjs.enterRhinoContext()) {
            BProgramSyncSnapshot started = bprog.setup().start(executor, bprog.getStorageModificationStrategy());
            SyncStatement guard = started.getBThreadSnapshots().stream()
                    .filter(bt -> bt.getName().equals("Live copy: guard [r1]"))
                    .findAny().orElseThrow().getSyncStatement();
            BEvent leave = new BEvent("leave", Map.of("room", "r1"));

            bprog.getStorageModificationStrategy().eventSelected(leave, started);
            assertTrue(guard.getInterrupt().contains(leave));
            bprog.getStorageModificationStrategy().incomingModifications(
                    new StorageConsolidationResult.Success(Map.of()), started, new HashSet<>());

            assertFalse(guard.getInterrupt().contains(leave));
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void aLiveCopyEndsAlsoAfterAStartThatEndedInAStorageConflict() throws Exception {
        String writer = "bp.store.put('k', '%s'); sync({waitFor: Event('never')})";
        BProgram bprog = withDal(
                cbt("guard", "Occupied", "sync({waitFor: Event('never')})"),
                bthread("one", String.format(writer, "one")), bthread("two", String.format(writer, "two")));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot started = bprog.setup().start(executor, bprog.getStorageModificationStrategy());
            assertFalse(started.isStateValid(), "a conflict was expected");

            BProgramSyncSnapshot next = started.triggerEvent(
                    new BEvent("leave", Map.of("room", "r1")), executor, List.of(),
                    bprog.getStorageModificationStrategy());

            assertEquals(List.of("one", "two"), bthreadNames(next));
        } finally {
            executor.shutdown();
        }
    }

    // --- interrupt handlers

    @Test
    void interruptHandlerRunsWhenContextEnds() {
        BProgram bprog = withDal(
                cbt("light", "Occupied",
                        "bp.setInterruptHandler(function () { flag.set(true) })",
                        "sync({waitFor: Event('never')})"),
                bthread("env", LEAVE_R1));
        AtomicBoolean flag = new AtomicBoolean();
        bprog.putInGlobalScope("flag", flag);

        run(bprog);

        assertTrue(flag.get());
    }

    @Test
    void interruptHandlerReadsTheContextAfterTheEffect() {
        BProgram bprog = withDal(
                cbt("light", "Occupied",
                        "bp.setInterruptHandler(function () {",
                        "    seen.add('occupied ' + ctx.runQuery('Occupied').length)",
                        "    seen.add('rooms ' + ctx.runQuery('SELECT * FROM room WHERE NOT occupied').length)",
                        "    seen.add(room.id + ' ' + ctx.isActive(room))",
                        "    try { room.kind } catch (e) { seen.add(e.message) }",
                        "})",
                        "sync({waitFor: Event('never')})"),
                bthread("env", LEAVE_R1));
        List<String> seen = new CopyOnWriteArrayList<>();
        bprog.putInGlobalScope("seen", seen);

        run(bprog);

        assertEquals(List.of("occupied 0", "rooms 2", "r1 false",
                "The result [r1] of query 'Occupied' is no longer in the context"), seen);
    }

    @Test
    void interruptHandlerReadsTheContextWhenVerified() {
        String[] behaviour = {
                cbt("light", "Occupied",
                        "bp.setInterruptHandler(function () {",
                        "    const read = room.id + ' ' + ctx.isActive(room) + ' ' + ctx.runQuery('Occupied').length",
                        "    bthread('report', function () { sync({request: Event(read)}) })",
                        "})",
                        "sync({waitFor: Event('never')})"),
                bthread("env", LEAVE_R1),
                bthread("monitor",
                        "sync({waitFor: named('leave')})",
                        "const e = sync({waitFor: bp.all})",
                        "bp.ASSERT(e.name == 'r1 false 0', e.name)")};

        assertEquals(List.of("leave", "r1 false 0"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void anInterruptedBThreadReadsTheContextAfterTheEffectInItsHandler() {
        BProgram bprog = withDal(
                bthread("victim",
                        "bp.setInterruptHandler(function () {",
                        "    seen.add('occupied ' + ctx.runQuery('Occupied').length)",
                        "})",
                        "sync({waitFor: Event('never'), interrupt: named('leave')})"),
                bthread("env", LEAVE_R1));
        List<String> seen = new CopyOnWriteArrayList<>();
        bprog.putInGlobalScope("seen", seen);

        run(bprog);

        assertEquals(List.of("occupied 0"), seen);
    }

    // --- when results come and go

    @Test
    void finishedLiveCopyIsNotRestartedWhileResultStays() {
        assertEquals(List.of("on r1", "rename"), runWithDal(
                cbt("light", "Occupied", "sync({request: Event('on ' + room.id)})"),
                bthread("env", "sync({waitFor: Event('on r1')})", RENAME_R1)));
    }

    @Test
    void resultThatLeavesAndReturnsGetsANewLiveCopy() {
        assertEquals(List.of("on r1", "leave", "enter", "on r1"), runWithDal(
                cbt("light", "Occupied", "sync({request: Event('on ' + room.id)})"),
                bthread("env",
                        "sync({waitFor: Event('on r1')})",
                        LEAVE_R1,
                        "sync({request: Event('enter', {room: 'r1'})})")));
    }

    /** The event after trigger is expected: a b-thread blocking 'end' holds it back until it speaks. */
    private static String nextAfter(String trigger, String expected) {
        return bthread("monitor",
                "sync({waitFor: named('" + trigger + "')})",
                "var next = sync({waitFor: bp.all})",
                "bp.ASSERT(next.name == '" + expected + "', 'after " + trigger + ": ' + next.name)");
    }

    @Test
    void keepAliveCopySurvivesAndSeesOnlyItsKey() {
        String[] behaviour = {
                keptAliveCbt("light", "Occupied",
                        "sync({waitFor: named('leave'), block: Event('end')})",
                        "var t = ''",
                        "try { room.kind } catch (e) { t = 'threw' }",
                        "bp.ASSERT(!ctx.isActive(room) && t == 'threw', 'departed: ' + t)",
                        "sync({request: Event(room.id + ' ' + ctx.isActive(room) + ' ' + t), block: Event('end')})"),
                bthread("env", LEAVE_R1, "sync({request: Event('end')})"),
                nextAfter("leave", "r1 false threw")};

        assertEquals(List.of("leave", "r1 false threw", "end"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void secondCopyStartsNextToAKeptAliveOne() {
        String[] behaviour = {
                keptAliveCbt("light", "Occupied",
                        "sync({request: Event('on ' + room.id), block: Event('end')})",
                        "sync({waitFor: Event('never')})"),
                bthread("env",
                        "sync({waitFor: Event('on r1')})",
                        LEAVE_R1,
                        "sync({request: Event('enter', {room: 'r1'})})",
                        "sync({request: Event('end')})"),
                nextAfter("enter", "on r1")};
        BProgram bprog = withDal(behaviour);
        NameRecorder recorder = bprog.setEventSelectionStrategy(new NameRecorder());

        assertEquals(List.of("on r1", "leave", "enter", "on r1", "end"), run(bprog));

        List<String> copies = recorder.liveCopiesAt("end");
        assertTrue(copies.size() == 1 || copies.size() == 2, copies.toString());
        copies.forEach(name -> assertEquals("Live copy: light [r1]", name));
        assertVerifies(withDal(behaviour));
    }

    // --- forks

    /** Forks into a copy, a child and a child of the child, which all end up in the same code. */
    private static final String THREE_WAYS = String.join("\n",
            "var who = 'copy'",
            "if (bp.fork() === 1) {",
            "    who = 'child'",
            "    if (bp.fork() === 1) who = 'grandchild'",
            "}",
            "bp.setInterruptHandler(function () {",
            "    const me = who",
            "    bthread('report ' + me, function () { sync({request: Event(me + ' ended')}) })",
            "})",
            "sync({waitFor: named('leave')})",
            "sync({request: Event(who + ' resumed'), block: Event('end')})");

    /** Two ways: a copy and its fork, which both survive the leave and speak before 'end'. */
    private static final String TWO_WAYS = String.join("\n",
            "var who = 'copy'",
            "if (bp.fork() === 1) who = 'child'",
            "sync({waitFor: named('leave'), block: Event('end')})",
            "sync({request: Event(who + ' resumed'), block: Event('end')})");

    private static final String BOTH_RESUMED_BEFORE_END = bthread("monitor",
            "var resumed = 0",
            "var next",
            "while (true) {",
            "    next = sync({waitFor: bp.all})",
            "    if (next.name.endsWith(' resumed')) resumed++",
            "    if (next.name == 'end') bp.ASSERT(resumed == 2, 'resumed: ' + resumed)",
            "}");

    private static final String NONE_RESUMED = bthread("monitor",
            "sync({waitFor: bp.EventSet('', function (e) { return e.name.endsWith(' resumed') })})",
            "bp.ASSERT(false, 'a removed b-thread was resumed')");

    private static List<String> sorted(List<String> trace) {
        return trace.stream().sorted().collect(Collectors.toList());
    }

    @Test
    void forksOfALiveCopyAndTheirForksEndWithIt() {
        String[] behaviour = {cbt("light", "Occupied", THREE_WAYS), bthread("env", LEAVE_R1), NONE_RESUMED};

        List<String> trace = runWithDal(behaviour);

        assertEquals("leave", trace.get(0));
        assertEquals(List.of("child ended", "copy ended", "grandchild ended"), sorted(trace.subList(1, trace.size())));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void forksMadeAfterTheFirstSyncOfALiveCopyEndWithIt() {
        String[] behaviour = {
                cbt("light", "Occupied", "sync({waitFor: Event('tick')})", THREE_WAYS),
                bthread("env", "sync({request: Event('tick')})", LEAVE_R1),
                NONE_RESUMED};

        List<String> trace = runWithDal(behaviour);

        assertEquals(List.of("tick", "leave"), trace.subList(0, 2));
        assertEquals(List.of("child ended", "copy ended", "grandchild ended"), sorted(trace.subList(2, trace.size())));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void forksOfAKeptAliveCopySurviveWithIt() {
        String[] behaviour = {
                keptAliveCbt("light", "Occupied", TWO_WAYS),
                bthread("env", LEAVE_R1, "sync({request: Event('end')})"),
                BOTH_RESUMED_BEFORE_END};

        List<String> trace = runWithDal(behaviour);

        assertEquals(List.of("child resumed", "copy resumed", "end", "leave"), sorted(trace));
        assertEquals("end", trace.get(3));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void forksOfARegularBThreadSurviveContextChanges() {
        String[] behaviour = {
                cbt("light", "Occupied", "sync({waitFor: Event('never')})"),
                bthread("regular", TWO_WAYS),
                bthread("env", LEAVE_R1, "sync({request: Event('end')})"),
                BOTH_RESUMED_BEFORE_END};

        List<String> trace = runWithDal(behaviour);

        assertEquals(List.of("child resumed", "copy resumed", "end", "leave"), sorted(trace));
        assertEquals("end", trace.get(3));
        assertVerifies(withDal(behaviour));
    }

    // --- names

    @Test
    void contextualBThreadsWithSimilarNamesDoNotEndEachOther() {
        String[] behaviour = {
                "ctx.schema('CREATE TABLE one(id VARCHAR PRIMARY KEY); CREATE TABLE two(id VARCHAR PRIMARY KEY)')",
                "ctx.populate('one', [{id: 'b [c'}])",
                "ctx.populate('two', [{id: 'c'}])",
                "ctx.query('One', 'SELECT * FROM one')",
                "ctx.query('Two', 'SELECT * FROM two')",
                "ctx.effect('drop', 'DELETE FROM one')",
                cbt("a", "One",
                        "sync({waitFor: named('drop')})",
                        "sync({request: Event('first resumed')})"),
                cbt("a [b", "Two",
                        "sync({waitFor: named('drop'), block: Event('end')})",
                        "sync({request: Event('second alive'), block: Event('end')})"),
                bthread("env",
                        "sync({request: Event('drop', {})})",
                        "sync({request: Event('end')})"),
                nextAfter("drop", "second alive")};

        assertEquals(List.of("drop", "second alive", "end"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    @Test
    void liveCopyNamesEscapeWhatSeparatesTheirParts() {
        assertEquals("Live copy: a [b \\[c]", ContextStorageStrategy.liveCopyName("a", List.of("b [c")));
        assertEquals("Live copy: a \\[b [c]", ContextStorageStrategy.liveCopyName("a [b", List.of("c")));
        assertEquals("Live copy: a\\\\b] [1,2]", ContextStorageStrategy.liveCopyName("a\\b]", List.of(1L, 2L)));
        assertEquals("Live copy: light [r1]", ContextStorageStrategy.liveCopyName("light", List.of("r1")));
    }
    @Test
    void joinQuerySpawnsPerPairAndEndsWhenEitherSideLeaves() {
        BProgram bprog = withDal(
                "ctx.schema('CREATE TABLE guest(id VARCHAR PRIMARY KEY, room VARCHAR)')",
                "ctx.populate('guest', [{id: 'g1', room: 'r1'}, {id: 'g2', room: 'r1'}])",
                "ctx.query('GuestInOccupied', `SELECT g.id AS guest, r.id AS room FROM guest g",
                "    JOIN room r ON g.room = r.id WHERE r.occupied`)",
                "ctx.effect('checkout', 'DELETE FROM guest WHERE id = :id')",
                "ctx.bthread('visit', 'GuestInOccupied', function (v) {",
                "    sync({request: Event('hello ' + v.guest + '@' + v.room)})",
                "    sync({waitFor: Event('never')})",
                "})",
                bthread("env",
                        "const hello = bp.EventSet('hellos', function (e) { return e.name.startsWith('hello') })",
                        "sync({waitFor: hello})",
                        "sync({waitFor: hello})",
                        "sync({request: Event('checkout', {id: 'g1'})})",
                        LEAVE_R1,
                        "sync({request: Event('end')})"));
        NameRecorder recorder = bprog.setEventSelectionStrategy(new NameRecorder());

        List<String> trace = run(bprog);

        assertEquals(List.of("hello g1@r1", "hello g2@r1"),
                trace.subList(0, 2).stream().sorted().collect(Collectors.toList()));
        assertEquals(List.of("checkout", "leave", "end"), trace.subList(2, trace.size()));
        assertEquals(List.of("Live copy: visit [g2,r1]"), recorder.liveCopiesAt("leave"));
        assertEquals(List.of(), recorder.liveCopiesAt("end"));
    }

    @Test
    void removingAFinishedLiveCopyIsNotAnError() {
        assertEquals(List.of("leave"), runWithDal(
                cbt("light", "Occupied"),
                bthread("env", LEAVE_R1)));
    }

    @Test
    void onlyTheNetChangeOfAnEffectCounts() {
        BProgram bprog = withDal(
                "ctx.effect('blink', `UPDATE room SET occupied = FALSE WHERE id = :room;",
                "    UPDATE room SET occupied = TRUE WHERE id = :room`)",
                cbt("light", "Occupied",
                        "sync({waitFor: named('blink')})",
                        "sync({request: Event('still ' + room.id)})"),
                bthread("env", "sync({request: Event('blink', {room: 'r1'})})"));
        TestSupport.SnapshotRecorder recorder = bprog.setEventSelectionStrategy(new TestSupport.SnapshotRecorder());

        assertEquals(List.of("blink", "still r1"), run(bprog));

        assertSame(recorder.snapshots().get(0).getDataStore().get(ContextBProgram.STORE_KEY),
                recorder.snapshots().get(1).getDataStore().get(ContextBProgram.STORE_KEY));
    }

    @Test
    void duplicateIdentityAfterAnEffectIsAViolation() {
        VerificationResult result = verify(withDal(
                "ctx.schema('CREATE TABLE tag(room VARCHAR, label VARCHAR, PRIMARY KEY(room, label))')",
                "ctx.query('Tagged', 'SELECT r.id AS id FROM room r JOIN tag t ON t.room = r.id')",
                "ctx.effect('tag', 'INSERT INTO tag VALUES (:room, :label)')",
                cbt("tagged", "Tagged", "sync({waitFor: Event('never')})"),
                bthread("env",
                        "sync({request: Event('tag', {room: 'r1', label: 'a'})})",
                        "sync({request: Event('tag', {room: 'r1', label: 'b'})})")));

        assertTrue(result.isViolationFound());
        String description = result.getViolation().map(Violation::describe).orElseThrow();
        assertTrue(description.contains("Tagged"), description);
    }

    // --- seeds

    @Test
    void seedShowsCurrentValues() {
        assertEquals(List.of("rename", "kind=lab"), runWithDal(
                cbt("light", "Occupied",
                        "sync({waitFor: named('rename')})",
                        "sync({request: Event('kind=' + room.kind)})"),
                bthread("env", RENAME_R1)));
    }

    @Test
    void seedOfAnUnfilteredQueryFollowsItsRow() {
        assertEquals(List.of("before=false", "enter", "after=true"), runWithDal(
                ALL_ROOMS,
                cbt("watch", "Room.All",
                        "if (room.id !== 'r2') return",
                        "sync({request: Event('before=' + room.occupied)})",
                        "sync({waitFor: named('enter')})",
                        "sync({request: Event('after=' + room.occupied)})"),
                bthread("env",
                        "sync({waitFor: Event('before=false')})",
                        "sync({request: Event('enter', {room: 'r2'})})")));
    }

    @Test
    void frozenCopyKeepsItsValues() {
        String[] behaviour = {
                cbt("light", "Occupied",
                        "const old = ctx.freeze(room)",
                        "sync({waitFor: named('rename')})",
                        "bp.ASSERT(old.kind == 'office' && room.kind == 'lab', old.kind + '>' + room.kind)",
                        "sync({waitFor: Event('tick')})",
                        "bp.ASSERT(old.kind == 'office' && room.kind == 'lab', 'later ' + old.kind)",
                        "sync({request: Event(old.kind + '>' + room.kind + ' ' + (ctx.freeze(old) === old))})"),
                bthread("env", RENAME_R1, "sync({request: Event('tick')})")};

        assertEquals(List.of("rename", "tick", "office>lab true"), runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }
    @Test
    void frozenCopyIsReadOnly() {
        assertEquals(List.of("threw"), runWithDal(
                cbt("light", "Occupied",
                        "const old = ctx.freeze(room)",
                        "try { old.kind = 'x' } catch (e) { sync({request: Event('threw')}) }")));
    }

    @Test
    void freezingADepartedSeedThrows() {
        assertEquals(List.of("leave", "threw"), runWithDal(
                keptAliveCbt("light", "Occupied",
                        "sync({waitFor: named('leave')})",
                        "try { ctx.freeze(room) } catch (e) {",
                        "    if (String(e).includes('no longer in the context')) sync({request: Event('threw')})",
                        "}"),
                bthread("env", LEAVE_R1)));
    }

    @Test
    void freezeAndIsActiveNameThemselvesWhenGivenSomethingElse() {
        assertEquals(List.of("freeze", "isActive"), runWithDal(bthread("bt",
                "try { ctx.freeze({id: 'r1'}) } catch (e) {",
                "    if (String(e).includes('ctx.freeze')) sync({request: Event('freeze')})",
                "}",
                "try { ctx.isActive(ctx.runQuery('Occupied')[0]) } catch (e) {",
                "    if (String(e).includes('ctx.isActive')) sync({request: Event('isActive')})",
                "}")));
    }

    @Test
    void writingASeedThrows() {
        assertEquals(List.of("threw"), runWithDal(
                cbt("light", "Occupied",
                        "try { room.kind = 'x' } catch (e) { sync({request: Event('threw')}) }")));
    }

    @Test
    void seedCanBeEventData() {
        assertEquals(List.of("pick", "matched"), runWithDal(
                cbt("picker", "Occupied", "sync({request: Event('pick', room)})"),
                cbt("matcher", "Occupied",
                        "sync({waitFor: Event('pick', room)})",
                        "sync({request: Event('matched')})")));
    }

    @Test
    void seedsAndRowsCanBePrinted() {
        assertEquals(List.of("Occupied[r1]|{id: r1}"), runWithDal(
                cbt("light", "Occupied",
                        "sync({request: Event(String(room) + '|'",
                        "    + String(ctx.runQuery('SELECT id FROM room WHERE id = :id', room)[0]))})")));
    }

    @Test
    void aSeedBehavesAsAnObjectOfItsColumns() {
        assertEquals(List.of("id,kind,occupied", "{\"id\":\"r1\",\"kind\":\"office\",\"occupied\":true}",
                        "true false undefined"),
                runWithDal(cbt("light", "Occupied",
                        "sync({request: Event(Object.keys(room).join())})",
                        "sync({request: Event(JSON.stringify(room))})",
                        "sync({request: Event(room.hasOwnProperty('kind') + ' ' + ('x' in room) + ' ' + room.x)})")));
    }

    @Test
    void aSeedInEventDataGivesItsKeyToASqlEffect() {
        assertEquals(List.of("leave", "n=0"), runWithDal(
                "ctx.effect('leave2', 'UPDATE room SET occupied = FALSE WHERE id = :id')",
                cbt("light", "Occupied", "sync({request: Event('leave', {room: room.id})})"),
                bthread("env",
                        "sync({waitFor: named('leave')})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})")));
        assertEquals(List.of("leave2", "n=0"), runWithDal(
                "ctx.effect('leave2', 'UPDATE room SET occupied = FALSE WHERE id = :id')",
                cbt("light", "Occupied", "sync({request: Event('leave2', room)})"),
                bthread("env",
                        "sync({waitFor: bp.all})",
                        "sync({request: Event('n=' + ctx.runQuery('Occupied').length)})")));
    }

    /** Runs and verifies a program whose effects assert what they read; 'end' shows that they passed. */
    private static void assertEffectPasses(List<String> events, String... behaviour) {
        assertEquals(events, runWithDal(behaviour));
        assertVerifies(withDal(behaviour));
    }

    /** Kept alive, so that it requests 'end' also after an effect that takes its result away. */
    private static String requestThenEnd(String event) {
        return keptAliveCbt("light", "Occupied",
                "sync({request: " + event + "})",
                "sync({request: Event('end')})");
    }

    @Test
    void aFunctionEffectSeesTheValuesASeedHadBeforeIt() {
        assertEffectPasses(List.of("check", "end"),
                "ctx.effect('check', function (db, e) {",
                "    bp.ASSERT(e.data.kind == 'office', 'before ' + e.data.kind)",
                "    db.exec(\"UPDATE room SET kind = 'lab' WHERE id = :id\", e.data)",
                "    bp.ASSERT(e.data.kind == 'office', 'seed after ' + e.data.kind)",
                "    const sql = 'SELECT kind FROM room WHERE id = :id'",
                "    bp.ASSERT(db.query(sql, e.data)[0].kind == 'lab', 'db.query')",
                "    bp.ASSERT(ctx.runQuery(sql, e.data)[0].kind == 'lab', 'ctx.runQuery')",
                "})",
                requestThenEnd("Event('check', room)"));
    }

    @Test
    void aFunctionEffectReadsASeedNestedInTheEventData() {
        assertEffectPasses(List.of("check", "end"),
                "ctx.effect('check', function (db, e) {",
                "    bp.ASSERT(e.data.piece.kind == 'office', 'nested')",
                "})",
                requestThenEnd("Event('check', {piece: room})"));
    }

    @Test
    void isActiveAndFreezeWorkInAFunctionEffect() {
        assertEffectPasses(List.of("check", "end"),
                "ctx.effect('check', function (db, e) {",
                "    bp.ASSERT(ctx.isActive(e.data), 'active before')",
                "    const frozen = ctx.freeze(e.data)",
                "    db.exec(\"UPDATE room SET kind = 'lab', occupied = FALSE WHERE id = :id\", e.data)",
                "    bp.ASSERT(ctx.isActive(e.data), 'active after')",
                "    bp.ASSERT(frozen.kind == 'office' && ctx.freeze(e.data).kind == 'office', 'frozen')",
                "})",
                requestThenEnd("Event('check', room)"));
    }

    @Test
    void jsonOfASeedInAnEffectShowsAllItsColumns() {
        assertEffectPasses(List.of("check", "end"),
                "ctx.effect('check', function (db, e) {",
                "    const json = JSON.stringify(e.data)",
                "    bp.ASSERT(json == '{\"id\":\"r1\",\"kind\":\"office\",\"occupied\":true}', json)",
                "})",
                requestThenEnd("Event('check', room)"));
    }

    /** Copies r1's kind to r2 and then says what r2 has. */
    private static String[] copyingKind(String effect, String event) {
        return new String[]{
                effect,
                cbt("light", "Occupied",
                        "sync({request: " + event + "})",
                        "sync({request: Event(ctx.runQuery(\"SELECT kind FROM room WHERE id = 'r2'\")[0].kind)})")};
    }

    @Test
    void aSqlEffectTakesANonKeyColumnOfASeedAsAParameter() {
        assertEffectPasses(List.of("copy", "office"), copyingKind(
                "ctx.effect('copy', \"UPDATE room SET kind = :kind WHERE id = 'r2'\")",
                "Event('copy', room)"));
    }

    @Test
    void aSqlEffectTakesAColumnOfANestedSeedAsAParameter() {
        assertEffectPasses(List.of("promote", "office"), copyingKind(
                "ctx.effect('promote', \"UPDATE room SET kind = :worker.kind WHERE id = 'r2'\")",
                "Event('promote', {worker: room})"));
    }

    @Test
    void dbCallsOfAFunctionEffectTakeColumnsOfASeedAsParameters() {
        assertEffectPasses(List.of("copy", "office"), copyingKind(
                "ctx.effect('copy', function (db, e) {"
                        + " db.exec(\"UPDATE room SET kind = :kind WHERE id = 'r2'\", e.data) })",
                "Event('copy', room)"));
    }

    /** A live copy kept after its result left, which then passes its seed to the event's effect. */
    private static String[] departedSeedIn(String effect) {
        return new String[]{
                effect,
                keptAliveCbt("light", "Occupied",
                        "sync({waitFor: named('leave')})",
                        "sync({request: Event('use', room)})",
                        "sync({request: Event('end')})"),
                bthread("env", LEAVE_R1)};
    }

    private static void assertDepartedSeedFailsTheEffect(String effect) {
        String[] behaviour = departedSeedIn(effect);
        String expected = "The result [r1] of query 'Occupied' is no longer in the context";

        Exception error = TestSupport.runToError(withDal(behaviour));
        assertTrue(error.getMessage().contains("Effect of event 'use' failed"), error.getMessage());
        assertTrue(error.getMessage().contains(expected), error.getMessage());

        VerificationResult result = verify(withDal(behaviour));
        assertTrue(result.isViolationFound());
        String description = result.getViolation().orElseThrow().describe();
        assertTrue(description.contains(expected), description);
    }

    @Test
    void aDepartedSeedFailsAFunctionEffectThatReadsItsColumns() {
        assertDepartedSeedFailsTheEffect("ctx.effect('use', function (db, e) { e.data.kind })");
    }

    @Test
    void aDepartedSeedFailsASqlEffectThatReadsItsColumns() {
        assertDepartedSeedFailsTheEffect("ctx.effect('use', \"UPDATE room SET kind = :kind WHERE id = 'r2'\")");
    }

    @Test
    void aDepartedSeedIsNotActiveInAnEffect() {
        assertEffectPasses(List.of("leave", "use", "end"), departedSeedIn(
                "ctx.effect('use', function (db, e) { bp.ASSERT(!ctx.isActive(e.data) && e.data.id == 'r1', 'departed') })"));
    }
    @Test
    void seedsOfDifferentQueriesTellStatesApart() throws Exception {
        BProgram bprog = withDal(
                ALL_ROOMS,
                cbt("first", "Occupied", "sync({request: Event('pick', room)})"),
                bthread("holder",
                        // no nested function here, so that each snapshot of a run has its own variables
                        "var held = null",
                        "while (true) {",
                        "    held = sync({waitFor: named('pick')}).data",
                        "}"),
                cbt("third", "Room.All",
                        "if (room.id !== 'r1') return",
                        "sync({waitFor: Event('go')})",
                        "sync({request: Event('pick', room)})"),
                bthread("env",
                        "sync({waitFor: bp.all})",
                        "sync({request: Event('go')})",
                        "sync({waitFor: bp.all})",
                        "sync({request: Event('end')})"));
        SerializingRecorder recorder = bprog.setEventSelectionStrategy(new SerializingRecorder(bprog));

        assertEquals(List.of("pick", "go", "pick", "end"), run(bprog));

        BProgramIO io = new BProgramIO(bprog);
        assertNotEquals(holderIn(io.deserialize(recorder.serialized.get(1))),
                holderIn(io.deserialize(recorder.serialized.get(3))));
    }

    private static BThreadSyncSnapshot holderIn(BProgramSyncSnapshot snapshot) {
        return snapshot.getBThreadSnapshots().stream()
                .filter(bt -> bt.getName().equals("holder"))
                .findAny().orElseThrow();
    }

    @Test
    void equalSeedsGiveEqualStatesUnderVerification() {
        VerificationResult result = verify(withDal(
                ALL_ROOMS,
                cbt("watch", "Room.All",
                        "if (room.id !== 'r1') return",
                        "var e",
                        "while (true) {",
                        "    e = sync({waitFor: bp.EventSet('', function (e) { return e.name == 'rename' })})",
                        "    bp.ASSERT(room.kind === e.data.kind, 'kind ' + room.kind)",
                        "    sync({request: Event('pick', room)})",
                        "}"),
                bthread("env",
                        "let last",
                        "const picks = bp.EventSet('', function (e) { return e.name == 'pick' })",
                        "while (true) {",
                        "    sync({request: Event('rename', {room: 'r1', kind: 'lab'})})",
                        "    last = sync({waitFor: picks}).data",
                        "    bp.ASSERT(last.kind === 'lab' && ctx.isActive(last), 'lab')",
                        "    sync({request: Event('rename', {room: 'r1', kind: 'office'})})",
                        "    last = sync({waitFor: picks}).data",
                        "    bp.ASSERT(last.kind === 'office', 'office')",
                        "}")));

        assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
        // One event can be selected in each state. The states are:
        // 0: at the start: watch waits for a rename, env requests 'lab', and neither holds an event or a seed
        // 1: after rename lab: watch requests pick, env waits for it, and still holds no seed
        // 2: after pick: watch waits, holding the lab rename; env requests 'office', holding the seed
        // 3: after rename office: watch requests pick; env waits for it
        // 4: after pick: watch waits, holding the office rename; env requests 'lab'
        // 5: after rename lab: as state 1, but env holds the seed
        // The pick after state 5 leads back to state 2, since equal seeds make equal states.
        assertEquals(6, result.getScannedStatesCount(), "states");
        assertEquals(6, result.getScannedEdgesCount(), "edges");
    }

    @Test
    void aSeedStaysLiveAfterItsStateIsSerializedAndReadBack() throws Exception {
        BProgram bprog = withDal(
                cbt("light", "Occupied",
                        "sync({waitFor: named('rename')})",
                        "sync({request: Event('kind=' + room.kind, room)})"),
                bthread("env", RENAME_R1));
        SerializingRecorder recorder = bprog.setEventSelectionStrategy(new SerializingRecorder(bprog));
        run(bprog);
        List<byte[]> serialized = recorder.serialized;
        List<BProgramSyncSnapshot> originals = recorder.originals;

        BProgramIO io = new BProgramIO(bprog);
        BProgramSyncSnapshot first = io.deserialize(serialized.get(0));
        BProgramSyncSnapshot second = io.deserialize(serialized.get(1));
        BProgramSyncSnapshot secondAgain = io.deserialize(serialized.get(1));
        assertEquals(second, secondAgain);
        assertEquals(second.hashCode(), secondAgain.hashCode());
        BEvent original = requestOf(originals.get(1));
        BEvent copy = requestOf(second);
        assertEquals("kind=lab", copy.getName());
        assertEquals(original, copy);
        assertEquals(original.hashCode(), copy.hashCode());
        assertEquals("Occupied[r1]", copy.getData().toString());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            BProgramSyncSnapshot resumed = first.triggerEvent(requestOf(first), executor, List.of(),
                    bprog.getStorageModificationStrategy());
            assertEquals("kind=lab", requestOf(resumed).getName());
            assertEquals(original, requestOf(resumed));
        } finally {
            executor.shutdown();
        }
    }

    private static BEvent requestOf(BProgramSyncSnapshot snapshot) {
        return snapshot.getStatements().stream()
                .flatMap(statement -> statement.getRequest().stream())
                .findAny().orElseThrow();
    }

    // --- definitions

    @Test
    void cbtInsideBThreadThrows() {
        assertEquals(List.of("threw"), runWithDal(bthread("bt",
                "try { ctx.bthread('late', 'Occupied', function () {}) } catch (e) {",
                "    if (String(e).includes('ctx.bthread')) sync({request: Event('threw')})",
                "}")));
    }
}
