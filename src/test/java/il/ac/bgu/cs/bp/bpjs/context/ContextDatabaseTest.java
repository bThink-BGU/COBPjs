package il.ac.bgu.cs.bp.bpjs.context;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ContextDatabaseTest {

    private final ContextDatabase db = new ContextDatabase();

    @AfterEach
    void close() {
        db.close();
    }

    private static List<List<Object>> values(List<Object[]> rows) {
        return rows.stream().map(Arrays::asList).collect(Collectors.toList());
    }

    /** Creates the given DDL and data, commits, and forgets what is dirty. */
    private void setUp(String sql) {
        db.executeDdl(sql);
        db.commit();
        db.drainDirtyTables();
    }

    private void twoTables() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY, v INT); CREATE TABLE b(id INT PRIMARY KEY, v INT);"
                + "INSERT INTO a VALUES (1, 0); INSERT INTO b VALUES (1, 0)");
    }

    @Test
    void readTableIsSortedByPrimaryKey() {
        setUp("CREATE TABLE piece(id VARCHAR PRIMARY KEY, cell VARCHAR)");
        db.execute("INSERT INTO piece VALUES ('p2', 'a')", ParamSource.NONE);
        db.execute("INSERT INTO piece VALUES ('p1', 'b')", ParamSource.NONE);
        TableImage piece = db.readTable("piece");
        assertEquals(List.of("id", "cell"), piece.columns());
        assertEquals(List.of(List.of("p1", "b"), List.of("p2", "a")), values(piece.rows()));
    }

    @Test
    void compositePrimaryKeyIsAcceptedAndSortsInKeyOrder() {
        setUp("CREATE TABLE t(v VARCHAR, x INT, y INT, PRIMARY KEY(y, x));"
                + "INSERT INTO t VALUES ('a',2,2),('b',2,1),('c',1,2)");
        assertEquals(List.of(List.of("b", 2L, 1L), List.of("c", 1L, 2L), List.of("a", 2L, 2L)),
                values(db.readTable("t").rows()));
    }

    @Test
    void tableWithoutPrimaryKeyIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE TABLE ok(id INT PRIMARY KEY); CREATE TABLE tag(name VARCHAR UNIQUE)"));
        assertTrue(e.getMessage().contains("'tag'"), e.getMessage());
        assertTrue(e.getMessage().contains("primary key"), e.getMessage());
    }

    @Test
    void namesKeepTheCaseOfTheDdl() {
        setUp("CREATE TABLE Piece(pieceId INT PRIMARY KEY); CREATE VIEW BigPiece AS SELECT * FROM Piece");
        TableImage piece = db.readTable("PIECE");
        assertEquals("Piece", piece.name());
        assertEquals(List.of("pieceId"), piece.columns());
        assertEquals(Set.of("piece"), db.tableNames());
        assertEquals(Set.of("bigpiece"), db.viewNames());
        assertEquals(Set.of("piece"), db.readAll().tables().keySet());
    }

    @Test
    void populateMatchesTableNameIgnoringCase() {
        setUp("CREATE TABLE piece(id VARCHAR PRIMARY KEY, cell VARCHAR)");
        db.insertRows("Piece", List.of(Map.of("ID", "p1", "cell", "a")));
        assertEquals(List.of(List.of("p1", "a")), values(db.readTable("piece").rows()));
        assertEquals(Set.of("piece"), db.tableNames());
        assertEquals(Set.of("piece"), db.drainDirtyTables());
    }

    @Test
    void populatingAMissingTableNamesIt() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.insertRows("Nothing", List.of(Map.of("id", 1L))));
        assertTrue(e.getMessage().contains("Nothing"), e.getMessage());
    }

    @Test
    void columnLabelsKeepTheirCase() {
        setUp("CREATE TABLE piece(id VARCHAR PRIMARY KEY)");
        assertEquals(List.of("playerId"), db.select("SELECT id AS playerId FROM piece", ParamSource.NONE).columns());
    }

    @Test
    void integerParametersMatchIntColumns() {
        setUp("CREATE TABLE r(id INT PRIMARY KEY); INSERT INTO r VALUES (3)");
        Rows rows = db.select("SELECT id FROM r WHERE id = :x", p -> SqlValues.fromJs(3.0));
        assertEquals(List.of(List.of(3L)), values(rows.rows()));
    }

    @Test
    void nullParameterIsSqlNull() {
        setUp("CREATE TABLE r(id INT PRIMARY KEY); INSERT INTO r VALUES (3)");
        assertTrue(db.select("SELECT id FROM r WHERE id = :x", p -> null).rows().isEmpty());
    }

    @Test
    void unresolvedParameterIsAnError() {
        setUp("CREATE TABLE r(id INT PRIMARY KEY)");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.select("SELECT id FROM r WHERE id = :x", ParamSource.NONE));
        assertTrue(e.getMessage().contains(":x"), e.getMessage());
    }

    @Test
    void sqlErrorsNameTheStatement() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.execute("DELETE FROM nowhere", ParamSource.NONE));
        assertTrue(e.getMessage().contains("DELETE FROM nowhere"), e.getMessage());
    }

    @Test
    void orderByIsRespected() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY); INSERT INTO a VALUES (1),(2)");
        Rows rows = db.select("SELECT id FROM a ORDER BY id DESC", ParamSource.NONE);
        assertEquals(List.of(List.of(2L), List.of(1L)), values(rows.rows()));
    }

    @Test
    void executeReturnsTheUpdateCount() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY); INSERT INTO a VALUES (1),(2)");
        assertEquals(2, db.execute("DELETE FROM a", ParamSource.NONE));
    }

    @Test
    void executeMarksTargetTableDirty() {
        twoTables();
        db.execute("UPDATE a SET v = 1", ParamSource.NONE);
        assertEquals(Set.of("a"), db.drainDirtyTables());
        assertEquals(Set.of(), db.drainDirtyTables());
    }

    @Test
    void everyKindOfChangeIsDetectedInsideOneTransaction() {
        twoTables();
        for (String change : new String[]{
                "INSERT INTO a VALUES (2, 0)",
                "UPDATE a SET v = 1 WHERE id = 2",
                "MERGE INTO a KEY(id) VALUES (2, 5)",
                "DELETE FROM a WHERE id = 2",
                "TRUNCATE TABLE a"}) {
            db.execute(change, ParamSource.NONE);
            assertEquals(Set.of("a"), db.drainDirtyTables(), change);
        }
    }

    @Test
    void changesStayDirtyAcrossCommit() {
        twoTables();
        db.execute("UPDATE a SET v = 1", ParamSource.NONE);
        db.commit();
        assertEquals(Set.of("a"), db.drainDirtyTables());
    }

    @Test
    void commitOfDrainedChangesLeavesNothingDirty() {
        twoTables();
        db.execute("UPDATE a SET v = 1", ParamSource.NONE);
        db.drainDirtyTables();
        db.commit();
        assertEquals(Set.of(), db.drainDirtyTables());
    }

    @Test
    void rollbackOfDrainedChangesMarksTheTableAgain() {
        twoTables();
        db.execute("UPDATE a SET v = 1", ParamSource.NONE);
        db.drainDirtyTables();
        db.rollback();
        assertEquals(Set.of("a"), db.drainDirtyTables());
    }

    @Test
    void cascadingForeignKeyMarksReferencingTables() {
        setUp("CREATE TABLE parent(id INT PRIMARY KEY);"
                + "CREATE TABLE child(id INT PRIMARY KEY, parent INT REFERENCES parent(id) ON DELETE CASCADE);"
                + "INSERT INTO parent VALUES (1); INSERT INTO child VALUES (1, 1)");
        db.execute("DELETE FROM parent", ParamSource.NONE);
        assertEquals(Set.of("parent", "child"), db.drainDirtyTables());
    }

    @Test
    void statementThatChangesNothingLeavesNothingDirty() {
        twoTables();
        db.execute("CALL 1", ParamSource.NONE);
        assertEquals(Set.of(), db.drainDirtyTables());
    }

    @Test
    void rollbackRestoresContent() {
        twoTables();
        TableImage before = db.readTable("a");
        db.execute("DELETE FROM a", ParamSource.NONE);
        db.rollback();
        assertEquals(before, db.readTable("a"));
    }

    @Test
    void loadReloadsOnlyDifferingTables() {
        twoTables();
        ContextImage i1 = db.readAll();
        db.execute("UPDATE a SET v = 7", ParamSource.NONE);
        db.commit();
        ContextImage i2 = i1.with(List.of(db.readTable("a")));
        db.load(i1, i2);
        assertEquals(i1, db.readAll());
        assertEquals(Set.of(), db.drainDirtyTables());
    }

    @Test
    void loadSkipsTablesWhoseImageIsTheLoadedOne() {
        twoTables();
        ContextImage loaded = db.readAll();
        db.execute("UPDATE b SET v = 7", ParamSource.NONE);
        db.commit();
        db.load(loaded.with(List.of(new TableImage("a", List.of("id", "v"), new ArrayList<>()))), loaded);
        assertTrue(db.readTable("a").rows().isEmpty());
        assertEquals(List.of(List.of(1L, 7L)), values(db.readTable("b").rows()));
    }

    @Test
    void reloadingAReferencedTableDoesNotCascade() {
        setUp("CREATE TABLE parent(id INT PRIMARY KEY, v INT);"
                + "CREATE TABLE child(id INT PRIMARY KEY, parent INT REFERENCES parent(id) ON DELETE CASCADE);"
                + "INSERT INTO parent VALUES (1, 0); INSERT INTO child VALUES (1, 1)");
        ContextImage before = db.readAll();
        db.execute("UPDATE parent SET v = 1", ParamSource.NONE);
        db.commit();
        ContextImage after = before.with(List.of(db.readTable("parent")));
        db.load(before, after);
        assertEquals(before, db.readAll());
        // referential integrity is back on
        assertThrows(IllegalArgumentException.class,
                () -> db.execute("INSERT INTO child VALUES (2, 9)", ParamSource.NONE));
    }

    @Test
    void loadRestoresComputedColumns() {
        setUp("CREATE TABLE g(id INT PRIMARY KEY, n INT, twice INT GENERATED ALWAYS AS (n * 2));"
                + "INSERT INTO g(id, n) VALUES (1, 4)");
        ContextImage image = db.readAll();
        db.execute("DELETE FROM g", ParamSource.NONE);
        db.commit();
        db.load(image, null);
        assertEquals(image, db.readAll());
    }

    @Test
    void identityColumnIsRejected() {
        for (String column : new String[]{"id INT GENERATED ALWAYS AS IDENTITY", "id INT GENERATED BY DEFAULT AS IDENTITY",
                "id INT AUTO_INCREMENT"}) {
            try (ContextDatabase database = new ContextDatabase()) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> database.executeDdl("CREATE TABLE t(" + column + " PRIMARY KEY, v VARCHAR)"), column);
                assertTrue(e.getMessage().contains("'t.id'"), e.getMessage());
                assertTrue(e.getMessage().contains("supplied by the program"), e.getMessage());
            }
        }
    }

    @Test
    void sequenceIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE SEQUENCE s"));
        assertTrue(e.getMessage().contains("'s'"), e.getMessage());
        assertTrue(e.getMessage().contains("supplied by the program"), e.getMessage());
    }

    @Test
    void failedLoadChangesNothing() {
        twoTables();
        ContextImage before = db.readAll();
        ContextImage broken = new ContextImage(List.of(
                new TableImage("a", List.of("id", "v"), new ArrayList<>()),
                new TableImage("b", List.of("id", "nope"), Collections.singletonList(new Object[]{1L, 1L}))));
        assertThrows(IllegalArgumentException.class, () -> db.load(broken, null));
        assertEquals(before, db.readAll());
    }

    @Test
    void rowOrderDoesNotDependOnLoadHistory() {
        setUp("CREATE TABLE a(k INT PRIMARY KEY, id INT);"
                + "INSERT INTO a VALUES (1,3); INSERT INTO a VALUES (2,1); INSERT INTO a VALUES (3,2)");
        ContextImage image = db.readAll();
        List<List<Object>> before = values(db.select("SELECT id FROM a", ParamSource.NONE).rows());
        db.load(image, null);
        List<List<Object>> after = values(db.select("SELECT id FROM a", ParamSource.NONE).rows());
        assertEquals(before, after);
        assertEquals(List.of(List.of(1L), List.of(2L), List.of(3L)), after);
    }

    @Test
    void unsupportedColumnTypeIsReported() {
        setUp("CREATE TABLE d(id INT PRIMARY KEY, born DATE); INSERT INTO d VALUES (1, DATE '2000-01-01')");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> db.readTable("d"));
        assertTrue(e.getMessage().contains("DATE"), e.getMessage());
        assertTrue(e.getMessage().contains("born"), e.getMessage());
    }

    @Test
    void databasesArePrivate() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY)");
        try (ContextDatabase other = new ContextDatabase()) {
            assertEquals(Set.of(), other.tableNames());
        }
    }

    @Test
    void closeTwiceIsSafeAndLaterUseIsRejected() {
        db.close();
        db.close();
        ContextImage empty = new ContextImage(List.of());
        List<Executable> uses = List.of(
                () -> db.executeDdl("CREATE TABLE a(id INT PRIMARY KEY)"),
                db::tableNames,
                db::viewNames,
                () -> db.insertRows("a", List.of()),
                () -> db.execute("CALL 1", ParamSource.NONE),
                () -> db.select("CALL 1", ParamSource.NONE),
                db::drainDirtyTables,
                db::commit,
                db::rollback,
                () -> db.readTable("a"),
                db::readAll,
                () -> db.load(empty, null));
        uses.forEach(use -> assertThrows(IllegalStateException.class, use));
    }
}
