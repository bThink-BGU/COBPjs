package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.bprogramio.BProgramIO;
import il.ac.bgu.cs.bp.bpjs.bprogramio.BProgramSyncSnapshotCloner;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.FailedAssertionViolation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Copying snapshots in memory, writing them out in full, and reading them back. */
class SerializationTest {

    private static final String DAL = String.join("\n",
            "function named(name) { return bp.EventSet(name, function (e) { return e.name == name }) }",
            "ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, kind VARCHAR, occupied BOOLEAN)`)",
            "ctx.populate('room', [{id: 'r1', kind: 'office', occupied: true},",
            "                      {id: 'r2', kind: 'kitchen', occupied: false},",
            "                      {id: 'r3', kind: 'hall', occupied: false}])",
            "ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)",
            "ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)",
            "ctx.effect('rename', `UPDATE room SET kind = :kind WHERE id = :room`)");

    private static final String LIGHT = String.join("\n",
            "ctx.bthread('light', 'Occupied', function (room) {",
            "  sync({request: Event('on ' + room.id)})",
            "  sync({request: Event('kind=' + room.kind)})",
            "})",
            "bthread('env', function () { sync({request: Event('rename', {room: 'r1', kind: 'lab'})}) })");

    /** Keeps a frozen copy of its seed, and after a rename reports both, and what queries answer. */
    private static final String FREEZING = String.join("\n",
            "ctx.bthread('watch', 'Occupied', function (room) {",
            "  const old = ctx.freeze(room)",
            "  sync({waitFor: named('rename')})",
            "  const labs = ctx.runQuery(\"SELECT * FROM room WHERE kind = 'lab'\").length",
            "  sync({request: Event(old.kind + '>' + room.kind + ' ' + labs + '/'",
            "                       + ctx.runQuery('Occupied').length)})",
            "})",
            "bthread('env', function () { sync({request: Event('rename', {room: 'r1', kind: 'lab'})}) })");

    private static final String ENTERER =
            "bthread('enterer', function () { sync({request: Event('enter', {room: 'r2'})}) })";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void close() {
        executor.shutdown();
        TestSupport.closeEngines();
    }

    private static ContextEngine engine(BProgram bprog) {
        return ContextBProgram.engineOf(bprog);
    }

    private BProgramSyncSnapshot start(BProgram bprog) throws InterruptedException {
        return bprog.setup().start(executor, bprog.getStorageModificationStrategy());
    }

    private static List<String> selectable(BProgramSyncSnapshot snapshot) {
        return snapshot.getBProgram().getEventSelectionStrategy().selectableEvents(snapshot).stream()
                .map(BEvent::getName)
                .sorted()
                .collect(Collectors.toList());
    }

    /** Triggers the selectable event of the given name. The snapshot cannot be used again. */
    private BProgramSyncSnapshot trigger(BProgramSyncSnapshot snapshot, String name) throws InterruptedException {
        BProgram bprog = snapshot.getBProgram();
        BEvent event = bprog.getEventSelectionStrategy().selectableEvents(snapshot).stream()
                .filter(e -> e.getName().equals(name))
                .findAny()
                .orElseThrow(() -> new AssertionError(name + " is not among " + selectable(snapshot)));
        return snapshot.triggerEvent(event, executor, List.of(), bprog.getStorageModificationStrategy());
    }

    private static Object image(BProgramSyncSnapshot snapshot) {
        return snapshot.getDataStore().get(ContextBProgram.STORE_KEY);
    }

    private static BProgramSyncSnapshot readBack(BProgram reader, byte[] bytes)
            throws IOException, ClassNotFoundException {
        return new BProgramIO(reader).deserialize(bytes);
    }

    private static BProgramSyncSnapshot roundTrip(BProgramSyncSnapshot snapshot)
            throws IOException, ClassNotFoundException {
        BProgramIO io = new BProgramIO(snapshot.getBProgram());
        return io.deserialize(io.serialize(snapshot));
    }

    @Test
    void copyKeepsTheSameImageObject() throws Exception {
        BProgramSyncSnapshot snapshot = start(program(DAL, LIGHT));

        BProgramSyncSnapshot clone = BProgramSyncSnapshotCloner.clone(snapshot);

        assertSame(image(snapshot), image(clone));
        assertEquals(snapshot, clone);
    }

    @Test
    void copyContinuesIdentically() throws Exception {
        BProgramSyncSnapshot original = start(program(DAL, LIGHT));
        BProgramSyncSnapshot copy = BProgramSyncSnapshotCloner.clone(original);

        for (String event : List.of("rename", "on r1")) {
            assertEquals(selectable(original), selectable(copy));
            original = trigger(original, event);
            copy = trigger(copy, event);
        }

        assertEquals(List.of("kind=lab"), selectable(original));
        assertEquals(List.of("kind=lab"), selectable(copy));
    }

    @Test
    void portableRoundTripContinuesIdentically() throws Exception {
        BProgram bprog = program(DAL, LIGHT);
        engine(bprog).setPortableSnapshots(true);
        BProgramSyncSnapshot original = start(bprog);

        BProgramSyncSnapshot copy = roundTrip(original);

        assertNotSame(image(original), image(copy));
        assertEquals(image(original), image(copy));
        assertEquals(original, copy);
        for (String event : List.of("rename", "on r1")) {
            assertEquals(selectable(original), selectable(copy));
            original = trigger(original, event);
            copy = trigger(copy, event);
        }
        assertEquals(List.of("kind=lab"), selectable(original));
        assertEquals(List.of("kind=lab"), selectable(copy));
    }

    @Test
    void seedStaysLiveAndFrozenStaysFrozenAfterRoundTrip() throws Exception {
        BProgram bprog = program(DAL, FREEZING);
        BProgramSyncSnapshot snapshot = start(bprog);

        BProgramSyncSnapshot clone = BProgramSyncSnapshotCloner.clone(snapshot);
        BProgramIO copyMode = BProgramIO.forCopying(bprog);
        BProgramSyncSnapshot copied = copyMode.deserialize(copyMode.serialize(snapshot));
        engine(bprog).setPortableSnapshots(true);
        BProgramSyncSnapshot portable = roundTrip(snapshot);
        engine(bprog).setPortableSnapshots(false);

        for (BProgramSyncSnapshot continuation : List.of(clone, copied, portable)) {
            assertEquals(List.of("office>lab 1/1"), selectable(trigger(continuation, "rename")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherBProgramReadsAPortableSnapshot(boolean readerIsPortable) throws Exception {
        BProgram writer = program(DAL, FREEZING, ENTERER);
        engine(writer).setPortableSnapshots(true);
        // past an effect, so that the image is not the reader's initial one
        BProgramSyncSnapshot snapshot = start(writer);
        snapshot = trigger(snapshot, "enter");
        byte[] bytes = new BProgramIO(writer).serialize(snapshot);
        engine(writer).close();

        BProgram reader = program(DAL, FREEZING, ENTERER);
        // started like any b-program: setup() alone leaves its b-threads queued in BPjs
        start(reader);
        engine(reader).setPortableSnapshots(readerIsPortable);
        BProgramSyncSnapshot read = readBack(reader, bytes);
        // copied before anything else used the image
        BProgramSyncSnapshot copy = BProgramSyncSnapshotCloner.clone(read);
        assertEquals(read, copy);

        // the effect applies to the image that was read, the seeds are live and the frozen rows are not
        for (BProgramSyncSnapshot continuation : List.of(read, copy)) {
            BProgramSyncSnapshot renamed = trigger(continuation, "rename");
            assertEquals(List.of("kitchen>kitchen 1/2", "office>lab 1/2"), selectable(renamed));
        }
    }

    @Test
    void aFailedAssertionInAnEffectOfAReadBackSnapshotIsAFailedAssertion() throws Exception {
        BProgram bprog = program(DAL,
                "ctx.effect('check', function (db) { db.exec('UPDATE room SET occupied = TRUE');"
                        + " bp.ASSERT(false, 'broken rule') })",
                "bthread('env', function () { sync({request: Event('check')}) })");
        engine(bprog).setPortableSnapshots(true);
        BProgramSyncSnapshot read = roundTrip(start(bprog));

        BProgramSyncSnapshot after = trigger(read, "check");

        assertTrue(after.getViolationTag() instanceof FailedAssertionViolation, String.valueOf(after.getViolationTag()));
        assertEquals("broken rule", after.getViolationTag().getMessage());
        assertEquals(image(read), image(after));
    }

    /** A regular b-thread that writes the store after an effect, and a live copy for every room entered. */
    private static final String STORING = String.join("\n",
            "ctx.bthread('watch', 'Occupied', function (room) {",
            "  sync({waitFor: named('go')})",
            "  bp.ASSERT(bp.store.get('count') == 1, 'copy: count ' + bp.store.get('count'))",
            "  sync({request: Event('copy ' + room.id + ' count=' + bp.store.get('count'))})",
            "})",
            "bthread('w', function () {",
            "  sync({request: Event('enter', {room: 'r2'})})",
            "  bp.store.put('count', 1)",
            "  sync({request: Event('go')})",
            "  bp.ASSERT(bp.store.get('count') == 1, 'w: count ' + bp.store.get('count'))",
            "  sync({request: Event('count=' + bp.store.get('count') + ' n=' + ctx.runQuery('Occupied').length)})",
            "})");

    private static final List<String> AFTER_ENTER =
            List.of("go", "copy r1 count=1", "copy r2 count=1", "count=1 n=2");

    /** Continues a snapshot taken after enter, and checks the store value and the context at the end. */
    private void assertContinues(BProgramSyncSnapshot snapshot) throws InterruptedException {
        for (String event : AFTER_ENTER) {
            snapshot = trigger(snapshot, event);
        }
        assertTrue(snapshot.isStateValid());
        assertTrue(snapshot.noBThreadsLeft());
        assertEquals(1, ((Number) snapshot.getDataStore().get("count")).intValue());
        ContextImage image = (ContextImage) image(snapshot);
        assertEquals(List.of(List.of("r1"), List.of("r2")),
                engine(snapshot.getBProgram())
                        .select(image, "SELECT id FROM room WHERE occupied ORDER BY id", ParamSource.NONE)
                        .rows().stream()
                        .map(List::of)
                        .collect(Collectors.toList()));
    }

    /** The snapshot after enter: its context is changed, and its store holds the write that followed. */
    private BProgramSyncSnapshot afterEnter(BProgram bprog) throws InterruptedException {
        BProgramSyncSnapshot before = start(bprog);
        Object initial = image(before);
        assertFalse(before.getDataStore().containsKey("count"));
        BProgramSyncSnapshot snapshot = trigger(before, "enter");
        assertNotEquals(initial, image(snapshot));
        assertEquals(1, ((Number) snapshot.getDataStore().get("count")).intValue());
        return snapshot;
    }

    @Test
    void aSnapshotAfterAnEffectAndAStoreWriteContinuesAsTheOriginalDoes() throws Exception {
        BProgram bprog = program(DAL, STORING);
        BProgramSyncSnapshot snapshot = afterEnter(bprog);

        BProgramSyncSnapshot clone = BProgramSyncSnapshotCloner.clone(snapshot);
        BProgramIO copyMode = BProgramIO.forCopying(bprog);
        BProgramSyncSnapshot copied = copyMode.deserialize(copyMode.serialize(snapshot));
        engine(bprog).setPortableSnapshots(true);
        BProgramSyncSnapshot portable = roundTrip(snapshot);
        engine(bprog).setPortableSnapshots(false);

        for (BProgramSyncSnapshot continuation : List.of(clone, copied, portable)) {
            assertEquals(snapshot, continuation);
        }
        for (BProgramSyncSnapshot continuation : List.of(snapshot, clone, copied, portable)) {
            assertContinues(continuation);
        }
    }

    @Test
    void anotherBProgramContinuesASnapshotAfterAnEffectAndAStoreWrite() throws Exception {
        BProgram writer = program(DAL, STORING);
        engine(writer).setPortableSnapshots(true);
        byte[] bytes = new BProgramIO(writer).serialize(afterEnter(writer));
        engine(writer).close();
        BProgram reader = program(DAL, STORING);
        start(reader);

        assertContinues(readBack(reader, bytes));
    }

    /** A live copy with an interrupt set of its own, which ends when its room is left. */
    private static final String LEAVING = String.join("\n",
            "ctx.effect('leave', `UPDATE room SET occupied = FALSE WHERE id = :room`)",
            "ctx.bthread('guard', 'Occupied', function (room) {",
            "  bp.sync({waitFor: named('never'), interrupt: named('stop')})",
            "})",
            "bthread('env', function () {",
            "  sync({request: Event('leave', {room: 'r1'})})",
            "  sync({request: Event('end')})",
            "})");

    private static List<String> bthreadNames(BProgramSyncSnapshot snapshot) {
        return snapshot.getBThreadSnapshots().stream()
                .map(BThreadSyncSnapshot::getName)
                .sorted()
                .collect(Collectors.toList());
    }

    @Test
    void anotherBProgramContinuesASnapshotInWhichALiveCopyThenEnds() throws Exception {
        BProgram writer = program(DAL, LEAVING);
        engine(writer).setPortableSnapshots(true);
        byte[] bytes = new BProgramIO(writer).serialize(start(writer));
        engine(writer).close();
        BProgram reader = program(DAL, LEAVING);
        start(reader);
        BProgramSyncSnapshot read = readBack(reader, bytes);
        assertEquals(List.of("Live copy: guard [r1]", "env"), bthreadNames(read));

        BProgramSyncSnapshot left = trigger(read, "leave");

        assertEquals(List.of("env"), bthreadNames(left));
    }

    @Test
    void aProgramWithStoreWritesAndEffectsVerifies() {
        // The states: before enter; before go; and after go, one for each set of the three events requested
        // there that were already selected, 8 in all: 10 states. The edges: enter, go, and the 12 of the cube
        // of three independent events: 14.
        for (int i = 0; i < 2; i++) {
            VerificationResult result = TestSupport.verify(program(DAL, STORING));

            assertFalse(result.isViolationFound(), () -> result.getViolation().orElseThrow().describe());
            assertEquals(10, result.getScannedStatesCount(), "states");
            assertEquals(14, result.getScannedEdgesCount(), "edges");
        }
    }

    @Test
    void anotherBProgramCannotReadAStubbedSnapshot() throws Exception {
        BProgram writer = program(DAL, LIGHT);
        byte[] bytes = new BProgramIO(writer).serialize(start(writer));
        // the reader has an image of its own, which differs, where the writer had the snapshot's
        BProgram reader = program(DAL, "ctx.exec(\"UPDATE room SET kind = 'attic'\")", LIGHT);
        start(reader);

        BPjsRuntimeException error =
                assertThrows(BPjsRuntimeException.class, () -> readBack(reader, bytes));

        assertTrue(error.getMessage().contains("setPortableSnapshots"), error::getMessage);
    }

    @Test
    void continuingASnapshotBeforeStartingTheReaderSaysWhatToDo() throws Exception {
        BProgram writer = program(DAL, LIGHT);
        engine(writer).setPortableSnapshots(true);
        byte[] bytes = new BProgramIO(writer).serialize(start(writer));
        BProgram reader = program(DAL, LIGHT);
        reader.setup();
        BProgramSyncSnapshot read = readBack(reader, bytes);

        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> trigger(read, "rename"));

        assertTrue(error.getMessage().contains("snapshot") && error.getMessage().contains("start"),
                error::getMessage);
    }

    private static BProgram withOtherRows(int count) {
        return program(DAL, String.join("\n",
                "ctx.schema('CREATE TABLE other(id INT PRIMARY KEY, v VARCHAR)')",
                "ctx.populate('other', (function () {",
                "  const rows = []",
                "  for (let i = 0; i < " + count + "; i++) rows.push({id: i, v: 'value ' + i})",
                "  return rows",
                "})())"), LIGHT);
    }

    private int copiedLength(BProgram bprog) throws Exception {
        return BProgramIO.forCopying(bprog).serialize(start(bprog)).length;
    }

    @Test
    void stubbedBytesDoNotGrowWithTheContext() throws Exception {
        int small = copiedLength(withOtherRows(10));
        int large = copiedLength(withOtherRows(1000));

        assertTrue(Math.abs(large - small) < 64, small + " and " + large);

        // written out, the context is all there
        BProgram portable = withOtherRows(1000);
        engine(portable).setPortableSnapshots(true);
        int full = copiedLength(portable);
        assertTrue(full > large + 1000, large + " and " + full);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotsWithEqualSeedsAreEqual(boolean portable) throws Exception {
        BProgram bprog = program(DAL,
                "ctx.bthread('light', 'Occupied', function (room) {",
                "  sync({request: Event('on ' + room.id)})",
                "})",
                "bthread('A', function () { sync({request: Event('enter', {room: 'r2'})}) })",
                "bthread('B', function () { sync({request: Event('enter', {room: 'r3'})}) })");
        engine(bprog).setPortableSnapshots(portable);
        BProgramSyncSnapshot first = start(bprog);
        BProgramSyncSnapshot second = BProgramSyncSnapshotCloner.clone(first);

        List<BEvent> entries = bprog.getEventSelectionStrategy().selectableEvents(first).stream()
                .filter(e -> e.getName().equals("enter"))
                .collect(Collectors.toList());
        assertEquals(2, entries.size());
        for (int i = 0; i < 2; i++) {
            first = first.triggerEvent(entries.get(i), executor, List.of(), bprog.getStorageModificationStrategy());
            second = second.triggerEvent(entries.get(1 - i), executor, List.of(),
                    bprog.getStorageModificationStrategy());
        }

        assertEquals(List.of("on r1", "on r2", "on r3"), selectable(first));
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotsThatDifferOnlyInTheContextAreNotEqual(boolean portable) throws Exception {
        BProgram bprog = program(DAL,
                "bthread('bt', function () {",
                "  while (true) sync({request: Event('enter', {room: 'r2'})})",
                "})");
        engine(bprog).setPortableSnapshots(portable);
        BProgramSyncSnapshot before = start(bprog);

        BProgramSyncSnapshot after = trigger(BProgramSyncSnapshotCloner.clone(before), "enter");

        assertNotEquals(before, after);
    }

    @Test
    void contextBProgramSetsPortableSnapshots() {
        try (ContextBProgram bprog = new ContextBProgram("EffectsAndReads/rooms.js")) {
            bprog.setPortableSnapshots(true);
            assertTrue(bprog.getEngine().isPortableSnapshots());
        }
    }
}
