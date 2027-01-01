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

    /**
     * Runs a statement on the parent of a foreign key with the given action: the child is then dirty and has the
     * expected rows, and an image of both tables is the same after a reload, also into another database.
     */
    private void assertReferentialAction(String action, String statement, List<List<Object>> childRows) {
        String ddl = "CREATE TABLE parent(id INT PRIMARY KEY);"
                + "CREATE TABLE child(id INT PRIMARY KEY, parent INT REFERENCES parent(id) " + action + ")";
        setUp(ddl);
        insert("INSERT INTO parent VALUES (1), (2)", "INSERT INTO child VALUES (1, 1), (2, 2)");
        db.drainDirtyTables();

        db.execute(statement, ParamSource.NONE);

        assertEquals(Set.of("parent", "child"), db.drainDirtyTables());
        db.commit();
        ContextImage image = db.readAll();
        assertEquals(childRows, values(image.tables().get("child").rows()));
        db.load(image, null);
        assertEquals(image, db.readAll());
        try (ContextDatabase other = new ContextDatabase()) {
            other.executeDdl(ddl);
            other.load(image, null);
            assertEquals(image, other.readAll());
        }
    }

    @Test
    void onUpdateCascadeMarksReferencingTables() {
        assertReferentialAction("ON UPDATE CASCADE", "UPDATE parent SET id = 3 WHERE id = 1",
                List.of(List.of(1L, 3L), List.of(2L, 2L)));
    }

    @Test
    void onDeleteSetNullMarksReferencingTables() {
        assertReferentialAction("ON DELETE SET NULL", "DELETE FROM parent WHERE id = 1",
                List.of(Arrays.asList(1L, null), List.of(2L, 2L)));
    }

    @Test
    void onUpdateSetNullMarksReferencingTables() {
        assertReferentialAction("ON UPDATE SET NULL", "UPDATE parent SET id = 3 WHERE id = 1",
                List.of(Arrays.asList(1L, null), List.of(2L, 2L)));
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
    void describeReportsTheSourceColumns() {
        setUp("CREATE TABLE Piece(id VARCHAR PRIMARY KEY, cell VARCHAR)");
        assertEquals(List.of("id|piece|id", "c|piece|cell", "u|null|u"),
                describe("SELECT id, cell AS c, UPPER(cell) AS u FROM piece"));
        assertEquals(List.of("attacker|piece|id", "king|piece|id"),
                describe("SELECT a.id AS attacker, k.id AS king FROM piece a JOIN piece k ON a.id <> k.id"));
        assertEquals(List.of("id|piece|id", "cell|piece|cell"), describe("SELECT * FROM PIECE"));
        assertEquals(List.of("id"), db.primaryKey("PIECE"));
    }

    @Test
    void columnsOfViewsAndSubqueriesHaveNoSourceTable() {
        setUp("CREATE TABLE piece(id VARCHAR PRIMARY KEY); CREATE VIEW v AS SELECT * FROM piece");
        assertEquals(List.of("id|null|id"), describe("SELECT * FROM v"));
        assertEquals(List.of("id|null|id"), describe("SELECT id FROM (SELECT * FROM piece) t"));
        assertEquals(List.of("id|null|id"), describe("WITH t AS (SELECT * FROM piece) SELECT * FROM t"));
    }

    private List<String> describe(String sql) {
        return db.describe(sql).stream().map(c -> c.label + "|" + c.table + "|" + c.column)
                .collect(Collectors.toList());
    }

    @Test
    void invisibleColumnIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE TABLE t(id INT PRIMARY KEY, secret INT INVISIBLE)"));
        assertTrue(e.getMessage().contains("'t.secret'"), e.getMessage());
        assertTrue(e.getMessage().contains("INVISIBLE"), e.getMessage());
    }

    /** A trigger that does nothing. */
    public static final class NoTrigger implements org.h2.api.Trigger {
        @Override
        public void fire(java.sql.Connection connection, Object[] oldRow, Object[] newRow) {
        }
    }

    @Test
    void triggerIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE TABLE t(id INT PRIMARY KEY);"
                        + "CREATE TRIGGER audit BEFORE INSERT ON t FOR EACH ROW CALL '" + NoTrigger.class.getName() + "'"));
        assertTrue(e.getMessage().contains("'audit'"), e.getMessage());
    }

    @Test
    void synonymIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE TABLE piece(id VARCHAR PRIMARY KEY); CREATE SYNONYM p2 FOR piece"));
        assertTrue(e.getMessage().contains("'p2'"), e.getMessage());
        assertTrue(e.getMessage().contains("synonym"), e.getMessage());
    }

    @Test
    void aliasFunctionIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE ALIAS magnitude FOR 'java.lang.Math.abs(long)'"));
        assertTrue(e.getMessage().contains("'magnitude'"), e.getMessage());
        assertTrue(e.getMessage().contains("function"), e.getMessage());
    }

    /** An aggregate of nothing. */
    public static final class NoAggregate implements org.h2.api.Aggregate {
        @Override
        public int getInternalType(int[] inputTypes) {
            return java.sql.Types.INTEGER;
        }

        @Override
        public void add(Object value) {
        }

        @Override
        public Object getResult() {
            return 0;
        }
    }

    @Test
    void userDefinedAggregateIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> db.executeDdl("CREATE AGGREGATE nothing FOR '" + NoAggregate.class.getName() + "'"));
        assertTrue(e.getMessage().contains("'nothing'"), e.getMessage());
    }

    @Test
    void builtInFunctionsStayUsable() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY, v VARCHAR); INSERT INTO a VALUES (-1, UPPER('x'))");
        assertEquals(List.of(List.of(1L, "X")), query(db, "SELECT ABS(id), v FROM a"));
    }

    private void assertSchemaRejects(String sql, String table) {
        try (ContextDatabase database = new ContextDatabase()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> database.executeDdl(sql), sql);
            assertTrue(e.getMessage().contains("'" + table + "'"), e.getMessage());
            assertTrue(e.getMessage().contains("PUBLIC"), e.getMessage());
        }
    }

    @Test
    void tableInAnotherSchemaIsRejected() {
        assertSchemaRejects("CREATE SCHEMA s; CREATE TABLE s.t(id INT PRIMARY KEY)", "s.t");
        assertSchemaRejects("CREATE SCHEMA s; CREATE VIEW s.v AS SELECT 1 AS x", "s.v");
    }

    @Test
    void temporaryTableIsRejected() {
        for (String kind : new String[]{"TEMPORARY", "LOCAL TEMPORARY", "GLOBAL TEMPORARY"}) {
            assertSchemaRejects("CREATE " + kind + " TABLE t(id INT PRIMARY KEY)", "PUBLIC.t");
        }
    }

    @Test
    void linkedTableIsRejected() throws java.sql.SQLException {
        String url = "jdbc:h2:mem:linked_source";
        try (java.sql.Connection source = java.sql.DriverManager.getConnection(url);
             java.sql.Statement statement = source.createStatement()) {
            statement.execute("CREATE TABLE T(id INT PRIMARY KEY)");
            String link = "CREATE LINKED TABLE far('org.h2.Driver', '" + url + "', '', '', 'T')";
            assertSchemaRejects(link, "PUBLIC.far");
            assertSchemaRejects(link + "; ALTER TABLE far ADD PRIMARY KEY(id)", "PUBLIC.far");
        }
    }

    @Test
    void ddlCannotSwitchAutoCommitOn() {
        twoTables();
        db.executeDdl("SET AUTOCOMMIT TRUE");
        db.execute("DELETE FROM a", ParamSource.NONE);
        db.rollback();
        assertEquals(1, db.readTable("a").rows().size());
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
        setUp("CREATE TABLE a(id VARCHAR PRIMARY KEY, g INT)");
        insert("INSERT INTO a VALUES ('3', 0)", "INSERT INTO a VALUES ('1', 0)", "INSERT INTO a VALUES ('2', 0)");
        ContextImage image = db.readAll();
        List<List<Object>> before = query(db, "SELECT id FROM a ORDER BY g");
        db.load(image, null);
        assertEquals(before, query(db, "SELECT id FROM a ORDER BY g"));
        assertEquals(List.of(List.of("1"), List.of("2"), List.of("3")), before);
    }

    private void insert(String... statements) {
        for (String statement : statements) {
            db.execute(statement, ParamSource.NONE);
        }
        db.commit();
    }

    private static List<List<Object>> query(ContextDatabase database, String sql) {
        return values(database.select(sql, ParamSource.NONE).rows());
    }

    /** A database that got its rows by inserts and one that loaded their image must answer alike. */
    private void assertSameAnswersAfterLoad(String ddl, List<String> inserts, String columns) {
        setUp(ddl);
        insert(inserts.toArray(new String[0]));
        ContextImage image = db.readAll();
        try (ContextDatabase loaded = new ContextDatabase()) {
            loaded.executeDdl(ddl);
            loaded.load(image, null);
            for (String sql : new String[]{
                    "SELECT " + columns + " FROM p ORDER BY g",
                    "SELECT " + columns + " FROM (SELECT " + columns + " FROM p ORDER BY g)",
                    "SELECT " + columns + " FROM p LIMIT 1"}) {
                assertEquals(query(loaded, sql), query(db, sql), sql);
            }
        }
    }

    @Test
    void tiedOrderByDoesNotDependOnHistory() {
        assertSameAnswersAfterLoad("CREATE TABLE p(id VARCHAR PRIMARY KEY, g INT)",
                List.of("INSERT INTO p VALUES ('p2', 0)", "INSERT INTO p VALUES ('p1', 0)"), "id");
    }

    @Test
    void tiedOrderByDoesNotDependOnHistoryWithACompositeKey() {
        assertSameAnswersAfterLoad("CREATE TABLE p(k VARCHAR, n INT, g INT, PRIMARY KEY(k, n))",
                List.of("INSERT INTO p VALUES ('b', 1, 0)", "INSERT INTO p VALUES ('a', 2, 0)",
                        "INSERT INTO p VALUES ('a', 1, 0)"), "k, n");
    }

    @Test
    void readTableRestoresCanonicalStorageOrder() {
        setUp("CREATE TABLE p(id VARCHAR PRIMARY KEY, g INT)");
        insert("INSERT INTO p VALUES ('p2', 2)", "INSERT INTO p VALUES ('p1', 1)");
        db.drainDirtyTables();
        String storageOrder = "SELECT id FROM p ORDER BY _ROWID_";
        assertEquals(List.of(List.of("p2"), List.of("p1")), query(db, storageOrder));
        TableImage image = db.readTable("p");
        assertEquals(List.of(List.of("p1"), List.of("p2")), query(db, storageOrder));
        assertEquals(Set.of(), db.drainDirtyTables());
        assertEquals(List.of(List.of("p1", 1L), List.of("p2", 2L)), values(image.rows()));
        assertEquals(image, db.readTable("p"));
    }

    @Test
    void rewritingATableKeepsEarlierDirtiness() {
        setUp("CREATE TABLE p(id VARCHAR PRIMARY KEY); CREATE TABLE q(id INT PRIMARY KEY)");
        insert("INSERT INTO p VALUES ('p2')", "INSERT INTO p VALUES ('p1')", "INSERT INTO q VALUES (1)");
        db.readTable("p");
        assertEquals(Set.of("p", "q"), db.drainDirtyTables());
    }

    @Test
    void rewriteDoesNotCascade() {
        setUp("CREATE TABLE parent(id VARCHAR PRIMARY KEY);"
                + "CREATE TABLE child(id INT PRIMARY KEY, parent VARCHAR REFERENCES parent(id) ON DELETE CASCADE)");
        insert("INSERT INTO parent VALUES ('b')", "INSERT INTO parent VALUES ('a')",
                "INSERT INTO child VALUES (1, 'b')", "INSERT INTO child VALUES (2, 'a')");
        ContextImage image = db.readAll();
        assertEquals(List.of(List.of("a"), List.of("b")), query(db, "SELECT id FROM parent ORDER BY _ROWID_"));
        assertEquals(2, image.tables().get("child").rows().size());
        assertEquals(image, db.readAll());
        // referential integrity is back on
        assertThrows(IllegalArgumentException.class,
                () -> db.execute("INSERT INTO child VALUES (3, 'z')", ParamSource.NONE));
    }

    @Test
    void laterDdlIsSeen() {
        setUp("CREATE TABLE a(id INT PRIMARY KEY)");
        db.readAll();
        db.executeDdl("CREATE TABLE b(id INT PRIMARY KEY); ALTER TABLE a ADD COLUMN twice INT GENERATED ALWAYS AS (id * 2)");
        db.insertRows("b", List.of(Map.of("id", 1L)));
        db.insertRows("a", List.of(Map.of("id", 1L)));
        db.commit();
        assertEquals(Set.of("a", "b"), db.tableNames());
        ContextImage image = db.readAll();
        db.load(image, null);
        assertEquals(image, db.readAll());
    }

    @Test
    void plansCannotDependOnHistory() {
        assertEquals(List.of(List.of("ANALYZE_AUTO", "0"), List.of("QUERY_CACHE_SIZE", "0")),
                query(db, "SELECT SETTING_NAME, SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS"
                        + " WHERE SETTING_NAME IN ('ANALYZE_AUTO', 'QUERY_CACHE_SIZE')"));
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
