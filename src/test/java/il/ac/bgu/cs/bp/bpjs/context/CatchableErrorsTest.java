package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.program;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.run;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.runToError;
import static il.ac.bgu.cs.bp.bpjs.context.TestSupport.verify;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A call of ctx or db that throws leaves no trace, so a program may catch its error and go on. */
public class CatchableErrorsTest {

    private static final String DAL = String.join("\n",
            "ctx.schema(`CREATE TABLE item(id INT PRIMARY KEY, name VARCHAR)`)",
            "ctx.populate('item', [{id: 1, name: 'a'}])",
            "ctx.query('Items', `SELECT * FROM item ORDER BY id`)");

    /** A b-thread that requests the given event and then requests one event for every item. */
    private static final String REPORT = String.join("\n",
            "bthread('report', function () {",
            "  sync({request: Event('go')})",
            "  const items = ctx.runQuery('Items')",
            "  for (let k = 0; k < items.length; k++) sync({request: Event('item ' + items[k].id)})",
            "})");

    /** Calls that fail, one per reason. */
    private static final String[] FAILING_EXECS = {
            "db.exec('DELETE FROM item WHERE _ROWID_ = 1')",
            "db.exec('DELETE FROM item; DROP TABLE item')",
            "db.exec('DELETE FROM item; INSERT INTO item VALUES (:nothing, \\'x\\')')",
            "db.exec(42)",
            "db.exec('DELETE FROM item', 5)",
            "db.exec('DELETE FROM item; INSERT INTO nosuch VALUES (1)')",
            "db.exec('INSERT INTO item VALUES (50, \\'x\\'); INSERT INTO item VALUES (50, \\'y\\')')",
            "db.exec('DELETE FROM item; INSERT INTO item VALUES (:a, \\'x\\')',"
                    + " {get a() { throw new Error('getter') }})",
            // a nested call that succeeded is part of the outer call, and is undone with it
            "db.exec('DELETE FROM item; INSERT INTO item VALUES (:a, \\'x\\')',"
                    + " {get a() { db.exec('INSERT INTO item VALUES (60, \\'n\\')'); throw 'late' }})"};

    @AfterEach
    void closeEngines() {
        TestSupport.closeEngines();
    }

    @Test
    void aCaughtFailedExecLeavesNoTraceAndTheEffectGoesOn() {
        for (String failing : FAILING_EXECS) {
            String effect = String.join("\n",
                    "ctx.effect('go', function (db) {",
                    "  db.exec('INSERT INTO item VALUES (2, \\'b\\')')",
                    "  let caught = false",
                    "  try { " + failing + " } catch (e) { caught = true }",
                    "  bp.ASSERT(caught, 'nothing was thrown')",
                    "  db.exec('INSERT INTO item VALUES (3, \\'c\\')')",
                    "})");

            assertEquals(List.of("go", "item 1", "item 2", "item 3"), run(program(DAL, effect, REPORT)), failing);
            VerificationResult result = verify(program(DAL, effect, REPORT));
            assertFalse(result.isViolationFound(), failing);
        }
    }

    @Test
    void anUncaughtFailedExecLeavesTheContextUnchanged() {
        for (String failing : FAILING_EXECS) {
            String effect = "ctx.effect('go', function (db) {\n"
                    + "  db.exec('INSERT INTO item VALUES (2, \\'b\\')')\n"
                    + "  " + failing + "\n"
                    + "})";
            BProgram bprog = program(DAL, effect, REPORT);

            runToError(bprog);

            ContextEngine engine = ContextBProgram.engineOf(bprog);
            assertEquals(1, engine.select(engine.start(), "SELECT * FROM item", ParamSource.NONE).rows().size());
            assertTrue(verify(program(DAL, effect, REPORT)).isViolationFound(), failing);
        }
    }

    @Test
    void verificationOfAnEffectThatCatchesIsStable() {
        String source = String.join("\n", DAL,
                "ctx.effect('go', function (db) {",
                "  try { db.exec('INSERT INTO item VALUES (7, \\'x\\'); INSERT INTO item VALUES (7, \\'y\\')') }",
                "  catch (e) { }",
                "  db.exec('UPDATE item SET name = \\'z\\'')",
                "})",
                "bthread('bt', function () {",
                "  while (true) {",
                "    sync({request: Event('go')})",
                "    bp.ASSERT(ctx.runQuery('SELECT * FROM item').length == 1, 'rows of the failed call')",
                "  }",
                "})");

        VerificationResult first = verify(program(source));
        VerificationResult second = verify(program(source));

        assertFalse(first.isViolationFound());
        assertFalse(second.isViolationFound());
        assertTrue(first.getScannedStatesCount() > 1);
        assertEquals(first.getScannedStatesCount(), second.getScannedStatesCount());
        assertEquals(first.getScannedEdgesCount(), second.getScannedEdgesCount());
    }

    /** An engine with a table whose storage order a rolled back call could change. */
    private static ContextEngine engineOfItems() {
        ContextEngine engine = new ContextEngine();
        engine.schema("CREATE TABLE item(id VARCHAR PRIMARY KEY, name VARCHAR)");
        engine.exec("INSERT INTO item VALUES ('a', 'x'), ('b', 'x'), ('c', 'x')", ParamSource.NONE);
        engine.defineEffect("Js", null);
        return engine;
    }

    /** The ids in the order the database holds the rows. */
    private static List<Object> storageOrder(ContextEngine engine) {
        return engine.database().select("SELECT id FROM item ORDER BY _ROWID_", ParamSource.NONE).rows().stream()
                .map(row -> row[0]).collect(Collectors.toList());
    }

    @Test
    void theStorageOrderHoldsAfterARolledBackCall() {
        try (ContextEngine engine = engineOfItems()) {
            ContextImage initial = engine.start();

            engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                assertThrows(BPjsRuntimeException.class, () -> session.exec(
                        "DELETE FROM item WHERE id = 'a'; INSERT INTO item VALUES ('a', 'y');"
                                + " INSERT INTO item VALUES ('b', 'y')", ParamSource.NONE));
                // 'a' is stored last now, which is not the canonical order
                session.exec("DELETE FROM item WHERE id = 'a'; INSERT INTO item VALUES ('a', 'x'), ('d', 'x')",
                        ParamSource.NONE);
            });

            assertEquals(List.of("a", "b", "c", "d"), storageOrder(engine));
            assertSame(initial, engine.applyEffect(initial, "Js", ParamSource.NONE, session ->
                    assertThrows(BPjsRuntimeException.class, () -> session.exec(
                            "DELETE FROM item; INSERT INTO nosuch VALUES (1)", ParamSource.NONE))));
            assertEquals(List.of("a", "b", "c"), storageOrder(engine));
        }
    }

    @Test
    void anErrorFailsTheEffectEvenIfCaught() {
        try (ContextEngine engine = engineOfItems()) {
            ContextImage initial = engine.start();

            AssertionError error = assertThrows(AssertionError.class,
                    () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                        try {
                            session.exec("DELETE FROM item WHERE id = :id", path -> {
                                throw new AssertionError("boom");
                            });
                        } catch (AssertionError ignored) {
                            // as a Java body may do
                        }
                    }));

            assertEquals("boom", error.getMessage());
            assertEquals(List.of("a", "b", "c"), storageOrder(engine));
        }
    }

    /** Throws a java.lang.Error, for a program to call. */
    public static String error() {
        throw new AssertionError("java boom");
    }

    @Test
    void aProgramCannotCatchAJavaError() {
        String thrower = "Packages.il.ac.bgu.cs.bp.bpjs.context.CatchableErrorsTest.error()";
        for (String call : new String[]{thrower,
                "db.exec('DELETE FROM item WHERE id = :a', {get a() { return " + thrower + " }})"}) {
            BProgram bprog = program(DAL,
                    "ctx.effect('go', function (db) { try { " + call + " } catch (e) { } })", REPORT);

            Throwable thrown = assertThrows(Throwable.class, () -> run(bprog), call);

            assertTrue(String.valueOf(thrown.getMessage()).contains("java boom"), thrown.toString());
        }
    }

    @Test
    void aFailedRollbackFailsTheEffectEvenIfCaught() {
        ContextEngine engine = engineOfItems();
        ContextImage initial = engine.start();

        BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class,
                () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                    try {
                        session.exec("DELETE FROM item WHERE id = :id", path -> {
                            engine.close();
                            throw new IllegalArgumentException("boom");
                        });
                    } catch (RuntimeException ignored) {
                        // as a JS effect may do
                    }
                }));

        assertTrue(e.getMessage().contains("could not be undone"), e.getMessage());
    }

    @Test
    void aCleanlyUndoneFailedAssertionIsThrownAsItIs() {
        try (ContextEngine engine = engineOfItems()) {
            ContextImage initial = engine.start();
            FailedAssertionException assertion = new FailedAssertionException("x");

            FailedAssertionException thrown = assertThrows(FailedAssertionException.class,
                    () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                        session.exec("DELETE FROM item", ParamSource.NONE);
                        throw assertion;
                    }));

            assertSame(assertion, thrown);
            assertEquals(List.of("a", "b", "c"), storageOrder(engine));
        }
    }

    @Test
    void aFailedRollbackOfAnUncaughtCallFailsTheEffect() {
        ContextEngine engine = engineOfItems();
        ContextImage initial = engine.start();
        IllegalArgumentException boom = new IllegalArgumentException("boom");

        BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class,
                () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session ->
                        session.exec("DELETE FROM item WHERE id = :id", path -> {
                            engine.close();
                            throw boom;
                        })));

        assertTrue(e.getMessage().contains("could not be undone"), e.getMessage());
        // the call's own error wraps what its parameter threw
        assertTrue(Arrays.stream(e.getCause().getSuppressed()).anyMatch(call -> call.getCause() == boom));
    }

    @Test
    void aFailedRollbackWinsOverAFailedAssertionThatFollowsIt() {
        ContextEngine engine = engineOfItems();
        ContextImage initial = engine.start();
        FailedAssertionException assertion = new FailedAssertionException("x");

        BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class,
                () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                    try {
                        session.exec("DELETE FROM item WHERE id = :id", path -> {
                            engine.close();
                            throw new IllegalArgumentException("boom");
                        });
                    } catch (RuntimeException ignored) {
                        // as a JS effect may do
                    }
                    throw assertion;
                }));

        assertTrue(e.getMessage().contains("could not be undone"), e.getMessage());
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            assertFalse(cause instanceof FailedAssertionException, cause.toString());
        }
        assertTrue(Arrays.asList(e.getCause().getSuppressed()).contains(assertion));
    }

    @Test
    void anErrorWinsOverAFailedAssertionThatFollowsIt() {
        try (ContextEngine engine = engineOfItems()) {
            ContextImage initial = engine.start();
            FailedAssertionException assertion = new FailedAssertionException("x");

            AssertionError error = assertThrows(AssertionError.class,
                    () -> engine.applyEffect(initial, "Js", ParamSource.NONE, session -> {
                        try {
                            session.exec("DELETE FROM item WHERE id = :id", path -> {
                                throw new AssertionError("boom");
                            });
                        } catch (AssertionError ignored) {
                            // as a Java body may do
                        }
                        throw assertion;
                    }));

            assertEquals("boom", error.getMessage());
            assertTrue(Arrays.asList(error.getSuppressed()).contains(assertion));
        }
    }

    /** Closes the engines of the programs, so that no effect can be undone, for a program to call. */
    public static void closeContexts() {
        TestSupport.closeEngines();
    }

    @Test
    void aFailedAssertionOfAnEffectThatCannotBeUndoneIsAnError() {
        BProgram bprog = program(DAL, String.join("\n",
                "ctx.effect('go', function () {",
                "  Packages.il.ac.bgu.cs.bp.bpjs.context.CatchableErrorsTest.closeContexts()",
                "  bp.ASSERT(false, 'broken rule')",
                "})"), REPORT);

        Exception error = runToError(bprog);

        assertTrue(error instanceof BPjsRuntimeException, error.toString());
        assertTrue(error.getMessage().contains("Effect of event 'go' failed"), error.getMessage());
        assertEquals(1, error.getCause().getSuppressed().length, "the rollback failure");
        List<Throwable> chain = Stream.iterate((Throwable) error, Objects::nonNull, Throwable::getCause)
                .collect(Collectors.toList());
        assertTrue(chain.stream().anyMatch(cause -> cause instanceof FailedAssertionException), chain.toString());
        assertTrue(chain.stream().anyMatch(cause -> cause.getSuppressed().length > 0), chain.toString());
    }

    /** A read whose parameter getter changes the context, and then the read fails. */
    @Test
    void aFailedReadUndoesWhatItsParametersDid() {
        String getter = "{get x() { db.exec('DELETE FROM item WHERE id = 1'); throw new Error('e') }}";
        // fails after the getter, on the labels of the result
        String deletes = "{get x() { db.exec('DELETE FROM item WHERE id = 1'); return 1 }}";
        String[] reads = {
                "db.query('SELECT * FROM item WHERE id = :x', " + getter + ")",
                "ctx.runQuery('SELECT * FROM item WHERE id = :x', " + getter + ")",
                "db.query('SELECT id AS a, name AS a FROM item WHERE id = :x', " + deletes + ")",
                "ctx.runQuery('SELECT id AS a, name AS a FROM item WHERE id = :x', " + deletes + ")"};
        for (String read : reads) {
            String effect = String.join("\n",
                    "ctx.effect('go', function (db) {",
                    "  let caught = false",
                    "  try { " + read + " } catch (e) { caught = true }",
                    "  bp.ASSERT(caught, 'nothing was thrown')",
                    "})");

            assertEquals(List.of("go", "item 1"), run(program(DAL, effect, REPORT)), read);
        }
    }

    /**
     * A JS value whose conversion to a string, which a call of db or a read of ctx makes, counts itself in ran,
     * runs the given statement and gives the given text. With a string's tag it passes for a string.
     */
    private static String converting(String statement, String text, boolean string) {
        return "(function () {\n"
                + "  const o = " + (string ? "Object.create(String.prototype)" : "function () {}") + "\n"
                + (string ? "  o[Symbol.toStringTag] = 'String'\n" : "")
                + "  o.toString = function () { ran++; db.exec(\"" + statement + "\"); return \"" + text + "\" }\n"
                + "  return o\n"
                + "})()";
    }

    /** An effect that makes the call and asserts that the argument's code ran and whether the call threw. */
    private static String effectMaking(String call, boolean throwing) {
        return String.join("\n",
                "ctx.effect('go', function (db) {",
                "  let ran = 0",
                "  let thrown = 'nothing'",
                "  try { " + call + " } catch (e) { thrown = String(e.message || e) }",
                "  bp.ASSERT(ran > 0, 'the argument was not converted: ' + thrown)",
                "  bp.ASSERT((thrown !== 'nothing') === " + throwing + ", thrown)",
                "})");
    }

    @Test
    void whatReadingAnArgumentDidIsUndoneWithTheFailedCall() {
        String delete = "DELETE FROM item";
        String notAString = converting(delete, "x", false);
        // passes for a string, so the call goes on to fail in the database or on the query name
        String badSql = converting(delete, "SELECT * FROM nosuch", true);
        String[] calls = {
                "db.exec(" + notAString + ")",
                "db.query(" + notAString + ")",
                "ctx.runQuery(" + notAString + ")",
                "db.exec(" + badSql + ")",
                "db.query(" + badSql + ")",
                "ctx.runQuery(" + badSql + ")",
                "db.exec('DELETE FROM item', " + notAString + ")",
                "db.query('SELECT * FROM item', " + notAString + ")",
                "ctx.runQuery('SELECT * FROM item', " + notAString + ")"};
        assertAll(Arrays.stream(calls).map(call -> () -> assertEquals(List.of("go", "item 1"),
                run(program(DAL, effectMaking(call, true), REPORT)), call)));
    }

    @Test
    void aSuccessfulCallKeepsWhatReadingItsArgumentDid() {
        String insert = "INSERT INTO item VALUES (2, 'b')";
        String select = converting(insert, "SELECT * FROM item", true);
        String[] calls = {
                "db.exec(" + converting(insert, "UPDATE item SET name = 'z'", true) + ")",
                "db.query(" + select + ")",
                "ctx.runQuery(" + select + ")"};
        assertAll(Arrays.stream(calls).map(call -> () -> assertEquals(List.of("go", "item 1", "item 2"),
                run(program(DAL, effectMaking(call, false), REPORT)), call)));
    }
    /** Takes a few seconds at most; with a cost that grows with the square of the number of calls, many times more. */
    @Test
    void manyCaughtFailuresInOneEffectTakeTimeInProportion() {
        BProgram bprog = program(DAL,
                "ctx.effect('go', function (db) {",
                "  for (let i = 0; i < 20000; i++) {",
                "    try { db.exec('INSERT INTO item VALUES (1, \\'dup\\')') } catch (e) { }",
                "  }",
                "})",
                REPORT);

        assertTimeout(Duration.ofSeconds(10), () -> assertEquals(List.of("go", "item 1"), run(bprog)));
    }

    @Test
    void aCaughtFailedExecDoesNotChangeWhatVerificationExplores() {
        String source = String.join("\n", DAL,
                "ctx.effect('go', function (db) {",
                "  %s",
                "  db.exec('UPDATE item SET name = \\'z\\'')",
                "})",
                "ctx.effect('add', `INSERT INTO item VALUES (2, 'b')`)",
                "bthread('bt', function () {",
                "  sync({request: Event('go')})",
                "  sync({request: Event('add')})",
                "  sync({request: Event('go')})",
                "})",
                "bthread('other', function () {",
                "  sync({waitFor: Event('add')})",
                "  sync({request: Event('go')})",
                "})");

        VerificationResult with = verify(program(source.replace("%s",
                "try { db.exec('DELETE FROM item; INSERT INTO nosuch VALUES (1)') } catch (e) { }")));
        VerificationResult without = verify(program(source.replace("%s", "")));

        assertFalse(with.isViolationFound());
        assertTrue(without.getScannedStatesCount() > 2);
        assertEquals(without.getScannedStatesCount(), with.getScannedStatesCount());
        assertEquals(without.getScannedEdgesCount(), with.getScannedEdgesCount());
    }

    // --- definitions

    @Test
    void aSchemaThatChangedNothingIsNotRebuilt() {
        try (ContextEngine engine = new ContextEngine()) {
            engine.schema("CREATE TABLE item(id INT PRIMARY KEY)");
            engine.populate("item", List.of(java.util.Map.of("id", 1)));
            for (String failing : new String[]{
                    "CREATE TABLE item(id INT PRIMARY KEY)",
                    "CREATE TABLE t(id NOSUCHTYPE PRIMARY KEY); CREATE TABLE u(id INT PRIMARY KEY)",
                    "ALTER TABLE nosuch ADD x INT"}) {
                assertThrows(BPjsRuntimeException.class, () -> engine.schema(failing), failing);
            }
            assertEquals(0, engine.rebuildCount());

            assertThrows(BPjsRuntimeException.class,
                    () -> engine.schema("CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE item(id INT)"));
            assertEquals(1, engine.rebuildCount());
            // a single statement can fail after H2 has done a part of it
            assertThrows(BPjsRuntimeException.class,
                    () -> engine.schema("ALTER TABLE item ADD x INT REFERENCES nosuch(id)"));
            assertEquals(2, engine.rebuildCount());
            engine.schema("ALTER TABLE item ADD x INT");
        }
    }

    /** Each is a definition that fails, then one of the same name that does not. */
    @Test
    void aCaughtFailedDefinitionLeavesNoTraceAndTheNameCanBeDefined() {
        String[][] definitions = {
                {"ctx.schema('CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE u(id INT)')",
                        "ctx.schema('CREATE TABLE t(id INT PRIMARY KEY)')"},
                {"ctx.populate('item', [{id: 2, name: 'b'}, {id: 1, name: 'dup'}])",
                        "ctx.populate('item', [{id: 2, name: 'b'}])"},
                {"ctx.exec('INSERT INTO item VALUES (2, \\'b\\'); INSERT INTO item VALUES (1, \\'dup\\')')",
                        "ctx.exec('INSERT INTO item VALUES (2, \\'b\\')')"},
                {"ctx.query('Q', 'DELETE FROM item')", "ctx.query('Q', 'SELECT * FROM item')"},
                {"ctx.effect('e', 'SELECT * FROM item WHERE _ROWID_ = 1')",
                        "ctx.effect('e', 'DELETE FROM item')"},
                {"ctx.effect('e', 5)", "ctx.effect('e', function (db) { })"},
                {"ctx.bthread('c', 'NoSuchQuery', function () {})", "ctx.bthread('c', 'Items', function () {})"},
                {"ctx.bthread('c', 'Items', function () {}, {get endWithContext() { throw 'no' }})",
                        "ctx.bthread('c', 'Items', function () {})"}};
        for (String[] definition : definitions) {
            String source = String.join("\n",
                    "let caught = false",
                    "try { " + definition[0] + " } catch (e) { caught = true }",
                    "if (!caught) throw new Error('nothing was thrown')",
                    definition[1]);

            run(program(DAL, source));
        }
    }

    @Test
    void whatARolledBackDefinitionDidIsGone() {
        assertEquals(List.of("go", "item 1", "item 5"), run(program(DAL,
                "try { ctx.populate('item', [{id: 2}, {id: 1}]) } catch (e) { }",
                "try { ctx.exec('INSERT INTO item VALUES (3, \\'c\\'); INSERT INTO nosuch VALUES (1)') }"
                        + " catch (e) { }",
                "ctx.populate('item', [{id: 5}])",
                REPORT)));
    }

    @Test
    void aDefinitionMadeWhileArgumentsAreReadDoesNotKeepTheOutersWork() {
        assertEquals(List.of("go", "item 1", "item 9"), run(program(DAL,
                "try {",
                "  ctx.exec('INSERT INTO item VALUES (2, \\'b\\'); INSERT INTO item VALUES (:a, \\'c\\')',",
                "      {get a() { ctx.exec('INSERT INTO item VALUES (9, \\'n\\')'); throw 'late' }})",
                "} catch (e) { }",
                REPORT)));
    }

    @Test
    void anUncaughtFailedDefinitionFailsAsAnyTopLevelError() {
        BProgram bprog = program(DAL, "ctx.schema('CREATE TABLE t(id INT)')");

        RuntimeException e = assertThrows(RuntimeException.class, bprog::setup);

        assertTrue(e.getMessage().contains("primary key"), e.getMessage());
        assertFalse(e.getMessage().contains("cannot start"), e.getMessage());
    }

    private static final String[] FAILING_SCHEMAS = {
            "CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE u(id INT PRIMARY KEY, x NOSUCHTYPE)",
            "CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE u(id INT)",
            "CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE u(id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)",
            "CREATE TABLE t(id INT PRIMARY KEY); CREATE VIEW v AS SELECT * FROM item; CREATE SYNONYM s FOR item",
            "CREATE TABLE t(id INT PRIMARY KEY); ALTER TABLE item ADD extra INT; ALTER TABLE nosuch ADD x INT"};

    @Test
    void aFailedSchemaIsUndoneAndWhatWasThereBeforeStays() {
        for (String failing : FAILING_SCHEMAS) {
            try (ContextEngine engine = new ContextEngine()) {
                engine.schema("CREATE TABLE item(id INT PRIMARY KEY, name VARCHAR);"
                        + " CREATE INDEX by_name ON item(name); CREATE VIEW names AS SELECT name FROM item");
                engine.populate("item", List.of(java.util.Map.of("id", 2, "name", "b")));
                engine.exec("INSERT INTO item VALUES (1, :n)", path -> "a");

                assertThrows(BPjsRuntimeException.class, () -> engine.schema(failing), failing);

                // none of these names is taken
                engine.schema("CREATE TABLE t(id INT PRIMARY KEY); CREATE TABLE u(id INT PRIMARY KEY);"
                        + " CREATE VIEW v AS SELECT id FROM t; CREATE INDEX i ON t(id);"
                        + " ALTER TABLE item ADD extra INT");
                engine.schema("CREATE INDEX IF NOT EXISTS by_name ON item(name)");
                ContextImage image = engine.start();
                assertEquals(List.of(List.of(1L, "a"), List.of(2L, "b")),
                        engine.select(image, "SELECT id, name FROM item ORDER BY id", ParamSource.NONE).rows()
                                .stream().map(Arrays::asList).collect(Collectors.toList()), failing);
                assertEquals(2, engine.select(image, "SELECT * FROM names", ParamSource.NONE).rows().size());
            }
        }
    }

    @Test
    void aProgramThatCatchesAFailedSchemaRuns() {
        for (String failing : new String[]{FAILING_SCHEMAS[0], FAILING_SCHEMAS[1]}) {
            assertEquals(List.of("go", "item 1"), run(program(DAL,
                    "try { ctx.schema('" + failing + "') } catch (e) { }",
                    "ctx.schema('CREATE TABLE t(id INT PRIMARY KEY)')",
                    REPORT)), failing);
        }
    }

    @Test
    void aContextThatCannotBeRestoredStopsTheStart(@TempDir Path directory) throws IOException {
        Path csv = directory.resolve("rows.csv");
        Files.writeString(csv, "ID\n1\n");
        try (ContextEngine engine = new ContextEngine()) {
            engine.schema("CREATE TABLE t(id VARCHAR PRIMARY KEY)");
            engine.exec("INSERT INTO t SELECT * FROM CSVREAD('" + csv.toString().replace('\\', '/') + "')",
                    ParamSource.NONE);
            Files.delete(csv);

            assertThrows(BPjsRuntimeException.class, () -> engine.schema("CREATE TABLE u(id INT)"));

            BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class, engine::start);
            assertTrue(e.getMessage().contains("ctx.schema"), e.getMessage());
            assertTrue(e.getMessage().contains("could not be restored"), e.getMessage());
        }
    }

    // --- thrown values are left alone

    /** Counts the calls of every trap of a Proxy. */
    private static final String PROXY = String.join("\n",
            "let traps = 0",
            "const handler = {}",
            ";['get', 'has', 'getOwnPropertyDescriptor', 'getPrototypeOf', 'ownKeys', 'defineProperty', 'set']",
            "    .forEach(function (name) {",
            "      handler[name] = function () { traps++; return Reflect[name].apply(null, arguments) }",
            "    })",
            "const thrown = new Proxy({message: 'proxy'}, handler)",
            "const thrower = {get a() { throw thrown }, get endWithContext() { throw thrown }}",
            "const countOf = function (call) {",
            "  traps = 0",
            "  let caught = false",
            "  try { call() } catch (e) {",
            "    if (e !== thrown) throw new Error('another value was caught')",
            "    caught = true",
            "  }",
            "  if (!caught) throw new Error('nothing was thrown')",
            "  return traps",
            "}",
            "const plain = countOf(function () { throw thrown })");

    @Test
    void aThrownProxyIsTheSameObjectAndNoTrapRunsAgain() {
        String[] calls = {
                "ctx.exec('DELETE FROM item WHERE id = :a', thrower)",
                "ctx.populate('item', [thrower])",
                "ctx.bthread('c', 'Items', function () {}, thrower)"};
        for (String call : calls) {
            run(program(DAL, PROXY,
                    "const n = countOf(function () { " + call + " })",
                    "if (n !== plain) throw new Error(n + ' traps, not ' + plain)"));
        }
    }

    /** Throws a Java exception, for a program to call. */
    public static String exception() {
        throw new IllegalStateException("from java");
    }

    @Test
    void aJavaExceptionReachesTheCatchWithItsMessage() {
        String thrower = "{get a() { return Packages.il.ac.bgu.cs.bp.bpjs.context.CatchableErrorsTest.exception()"
                + " }, get endWithContext() { return this.a }}";
        String[] calls = {
                "ctx.exec('DELETE FROM item WHERE id = :a', " + thrower + ")",
                "ctx.populate('item', [" + thrower + "])",
                "ctx.bthread('c', 'Items', function () {}, " + thrower + ")"};
        for (String call : calls) {
            run(program(DAL,
                    "let message = 'nothing was thrown'",
                    "try { " + call + " } catch (e) { message = String(e.message || e) }",
                    "if (message.indexOf('from java') < 0) throw new Error(message)"));
        }
    }
}
