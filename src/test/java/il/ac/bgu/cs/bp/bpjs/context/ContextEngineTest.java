package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ContextEngineTest {

    private static final String WHITE_PAWNS = "SELECT * FROM piece WHERE kind='Pawn' AND color='white'";
    private static final String PAIRS = "SELECT a.id AS attacker, k.id AS king, a.cell AS cell"
            + " FROM piece a JOIN piece k ON a.color <> k.color WHERE k.kind='King'";

    private final ContextEngine engine = new ContextEngine();

    @BeforeEach
    void define() {
        engine.schema("CREATE TABLE piece(id VARCHAR PRIMARY KEY, kind VARCHAR, color VARCHAR, cell VARCHAR)");
        engine.populate("piece", List.of(
                piece("p1", "Pawn", "white", "a2"),
                piece("p2", "Pawn", "white", "b2"),
                piece("k", "King", "black", "e8")));
        engine.defineEffect("Move", "UPDATE piece SET cell = :dst WHERE cell = :src");
    }

    @AfterEach
    void close() {
        engine.close();
    }

    private static Map<String, Object> piece(String id, String kind, String color, String cell) {
        return Map.of("id", id, "kind", kind, "color", color, "cell", cell);
    }

    private static ParamSource params(Map<String, Object> values) {
        return path -> {
            if (!values.containsKey(path)) {
                throw new IllegalArgumentException("no parameter " + path);
            }
            return values.get(path);
        };
    }

    private ContextImage apply(ContextImage image, String event, Map<String, Object> data) {
        return engine.applyEffect(image, event, params(data), null);
    }

    private ContextImage move(ContextImage image, String src, String dst) {
        return apply(image, "Move", Map.of("src", src, "dst", dst));
    }

    private static List<List<Object>> values(Rows rows) {
        return rows.rows().stream().map(Arrays::asList).collect(Collectors.toList());
    }

    private List<List<Object>> read(ContextImage image, String sql) {
        return values(engine.select(image, sql, ParamSource.NONE));
    }

    private List<List<Object>> content(ContextImage image) {
        return read(image, "SELECT * FROM piece ORDER BY id");
    }

    private static BPjsRuntimeException rejected(Executable action, String... fragments) {
        BPjsRuntimeException e = assertThrows(BPjsRuntimeException.class, action);
        for (String fragment : fragments) {
            assertTrue(e.getMessage().contains(fragment), e.getMessage());
        }
        return e;
    }

    @Test
    void startReturnsTheInitialImage() {
        assertFalse(engine.isStarted());
        ContextImage image = engine.start();
        assertTrue(engine.isStarted());
        assertSame(image, engine.start());
        assertEquals(3, image.tables().get("piece").rows().size());
    }

    @Test
    void definitionsAfterStartAreRejected() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        engine.start();
        List<Executable> definitions = List.of(
                () -> engine.schema("CREATE TABLE t(id INT PRIMARY KEY)"),
                () -> engine.populate("piece", List.of()),
                () -> engine.exec("DELETE FROM piece", ParamSource.NONE),
                () -> engine.defineQuery("q", "SELECT * FROM piece"),
                () -> engine.defineEffect("e", "DELETE FROM piece"),
                () -> engine.defineCbt("c", "WhitePawn", true));
        for (Executable definition : definitions) {
            IllegalStateException e = assertThrows(IllegalStateException.class, definition);
            assertTrue(e.getMessage().contains("top-level"), e.getMessage());
        }
    }

    @Test
    void topLevelExecChangesTheInitialData() {
        engine.exec("UPDATE piece SET cell = :c WHERE id = 'p1'; DELETE FROM piece WHERE id = 'k'",
                params(Map.of("c", "h1")));
        assertEquals(List.of(List.of("p1", "h1"), List.of("p2", "b2")),
                read(engine.start(), "SELECT id, cell FROM piece"));
    }

    @Test
    void sqlEffectUsesEventDataAsParameters() {
        ContextImage image = engine.start();
        ContextImage moved = move(image, "a2", "a3");
        assertNotEquals(image, moved);
        assertEquals(List.of(List.of("a3")), read(moved, "SELECT cell FROM piece WHERE id = 'p1'"));
    }

    @Test
    void multiStatementEffectIsOneTransaction() {
        engine.defineQuery("All", "SELECT * FROM piece");
        engine.defineEffect("Bad", "DELETE FROM piece; UPDATE nosuch SET x = 1");
        ContextImage image = engine.start();
        rejected(() -> apply(image, "Bad", Map.of()), "Bad");
        assertEquals(3, content(image).size());
        assertEquals(3, engine.results(image, "All").identities().size());
        assertNotEquals(image, move(image, "a2", "a3"));
    }

    @Test
    void effectsAcceptOnlyDataChangingStatements() {
        engine.defineEffect("Truncate", "TRUNCATE TABLE piece");
        engine.defineEffect("Create", "DELETE FROM piece; CREATE TABLE t(id INT PRIMARY KEY)");
        engine.defineEffect("Commit", "DELETE FROM piece; COMMIT");
        engine.defineEffect("Set", "SET REFERENTIAL_INTEGRITY FALSE");
        ContextImage image = engine.start();
        List<List<Object>> before = content(image);
        rejected(() -> apply(image, "Truncate", Map.of()), "Truncate", "TRUNCATE", "INSERT, UPDATE, DELETE and MERGE");
        rejected(() -> apply(image, "Create", Map.of()), "CREATE");
        rejected(() -> apply(image, "Commit", Map.of()), "COMMIT");
        rejected(() -> apply(image, "Set", Map.of()), "SET");
        assertEquals(before, content(image));
        assertSame(image, move(image, "zz", "a1"));
    }

    @Test
    void execRejectsOtherStatements() {
        rejected(() -> engine.exec("DELETE FROM piece; TRUNCATE TABLE piece", ParamSource.NONE), "TRUNCATE");
        assertEquals(3, content(engine.start()).size());
    }

    @Test
    void schemaAcceptsOnlyCreateAndAlter() {
        rejected(() -> engine.schema("CREATE TABLE t(id INT PRIMARY KEY); SET AUTOCOMMIT TRUE"), "SET", "CREATE and ALTER");
        // nothing ran
        rejected(() -> engine.defineCbt("c", "none", true));
        try (ContextEngine other = new ContextEngine()) {
            other.schema("-- a comment\nCREATE TABLE t(id INT); ALTER TABLE t ALTER COLUMN id SET NOT NULL;"
                    + "ALTER TABLE t ADD PRIMARY KEY(id)");
            rejected(() -> other.schema("INSERT INTO t VALUES (1)"), "INSERT");
        }
    }

    @Test
    void schemaRejectsTheOtherKindsOfStatement() {
        String allowed = "CREATE TABLE, CREATE INDEX, CREATE VIEW, ALTER TABLE, ALTER INDEX and ALTER VIEW";
        String[][] cases = {
                {"CREATE DOMAIN d AS INT", "CREATE DOMAIN"},
                {"CREATE CONSTANT c VALUE 1", "CREATE CONSTANT"},
                {"CREATE SCHEMA s", "CREATE SCHEMA"},
                {"CREATE ROLE r", "CREATE ROLE"},
                {"CREATE USER u PASSWORD 'x'", "CREATE USER"},
                {"CREATE AGGREGATE a FOR 'x.Y'", "CREATE AGGREGATE"},
                {"CREATE OR REPLACE FORCE DOMAIN d AS INT", "CREATE OR REPLACE FORCE DOMAIN"},
                {"CREATE /* c */ DOMAIN d AS INT", "CREATE DOMAIN"},
                {"/* CREATE TABLE */ CREATE -- TABLE\n DOMAIN d AS INT", "CREATE DOMAIN"},
                {"CREATE/**/DOMAIN d AS INT", "CREATE DOMAIN"},
                {"ALTER SEQUENCE s RESTART WITH 5", "ALTER SEQUENCE"},
                {"ALTER USER u RENAME TO v", "ALTER USER"}};
        for (String[] c : cases) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> other.schema(c[0]), "'" + c[1] + "' is not allowed in ctx.schema", allowed);
                other.start();
            }
        }
    }

    @Test
    void aSequenceThatTheDatabaseChecksMissIsRejected() {
        rejected(() -> engine.schema("CREATE SEQUENCE s BELONGS_TO_TABLE; CREATE TABLE t(id INT PRIMARY KEY)"),
                "CREATE SEQUENCE");
        rejected(() -> engine.select(engine.start(), "SELECT * FROM t", ParamSource.NONE), "not found");
    }

    @Test
    void aTemporaryTableThatWouldNotBeCreatedIsRejected() {
        rejected(() -> engine.schema("CREATE TEMPORARY TABLE IF NOT EXISTS piece(id INT PRIMARY KEY)"),
                "'CREATE TEMPORARY TABLE'");
        assertEquals(3, content(engine.start()).size());
    }

    @Test
    void schemaAcceptsTheOtherFormsOfTheAllowedKinds() {
        engine.schema("CREATE TABLE t(id INT PRIMARY KEY, a INT, b INT, c INT, d INT)");
        engine.schema("CREATE UNIQUE NULLS DISTINCT INDEX i1 ON t(a); CREATE UNIQUE NULLS NOT DISTINCT INDEX i2 ON t(b);"
                + "CREATE UNIQUE NULLS ALL DISTINCT INDEX i3 ON t(c);"
                + "CREATE UNIQUE NULLS DISTINCT HASH INDEX i4 ON t(d)");
        engine.schema("CREATE OR REPLACE TABLE r(id INT PRIMARY KEY);"
                + "CREATE OR REPLACE CACHED TABLE r2(id INT PRIMARY KEY)");
        engine.start();
    }

    @Test
    void aMaterializedViewIsRejectedByName() {
        for (String replace : new String[]{"", "OR REPLACE "}) {
            try (ContextEngine other = new ContextEngine()) {
                other.schema("CREATE TABLE t(id INT PRIMARY KEY)");
                rejected(() -> other.schema("CREATE " + replace + "MATERIALIZED VIEW m AS SELECT id FROM t"),
                        "'CREATE " + replace + "MATERIALIZED VIEW' is not allowed in ctx.schema",
                        "does not follow its source tables");
            }
        }
    }

    @Test
    void aFormOfAnAllowedKindIsNamedByItsOwnWords() {
        String[][] cases = {
                {"CREATE HASH UNIQUE INDEX i ON piece(id)", "CREATE HASH UNIQUE INDEX"},
                {"CREATE FORCE OR REPLACE VIEW v AS SELECT * FROM piece", "CREATE FORCE OR REPLACE VIEW"},
                {"CREATE CACHED OR REPLACE TABLE x(id INT PRIMARY KEY)", "CREATE CACHED OR REPLACE TABLE"},
                {"CREATE UNIQUE HASH NULLS DISTINCT INDEX i ON piece(id)", "CREATE UNIQUE HASH NULLS DISTINCT INDEX"}};
        for (String[] c : cases) {
            try (ContextEngine other = new ContextEngine()) {
                BPjsRuntimeException e = rejected(() -> other.schema(c[0]),
                        "'" + c[1] + "' is not a form that ctx.schema accepts");
                assertFalse(e.getMessage().contains("not allowed"), e.getMessage());
            }
        }
    }

    @Test
    void schemaAcceptsEveryAllowedKindOfStatement() {
        engine.schema("CREATE CACHED TABLE c(id INT PRIMARY KEY, v INT)");
        engine.schema("CREATE MEMORY TABLE m(id INT PRIMARY KEY)");
        engine.schema("CREATE TABLE IF NOT EXISTS t(id INT PRIMARY KEY, v INT);"
                + "CREATE CACHED TABLE IF NOT EXISTS c(id INT PRIMARY KEY)");
        engine.schema("CREATE INDEX i1 ON t(v); CREATE UNIQUE INDEX i2 ON c(v); CREATE HASH INDEX i3 ON t(v);"
                + "CREATE UNIQUE HASH INDEX i4 ON c(v); CREATE INDEX IF NOT EXISTS i1 ON t(v)");
        engine.schema("CREATE VIEW v1 AS SELECT * FROM t; CREATE OR REPLACE VIEW v1 AS SELECT id FROM t;"
                + "CREATE FORCE VIEW v2 AS SELECT * FROM t; CREATE OR REPLACE FORCE VIEW v2 AS SELECT id FROM t");
        engine.schema("ALTER TABLE t ADD COLUMN w INT; ALTER INDEX i1 RENAME TO i5; ALTER VIEW v1 RECOMPILE");
        engine.schema("/* c */ create -- c\n /* c */ table low(id int primary key)");
        engine.start();
    }

    @Test
    void schemaKeepsTheMessageOfAStatementThatIsRejectedForItsOwnReason() {
        String[][] cases = {
                {"CREATE SEQUENCE s", "'s' is a sequence"},
                {"CREATE ALIAS f FOR 'java.lang.Math.abs(long)'", "'f' is a user-defined function"},
                {"CREATE FORCE ALIAS f FOR 'java.lang.Math.abs(long)'", "'f' is a user-defined function"},
                {"CREATE SYNONYM p2 FOR piece", "'p2' is a synonym"},
                {"CREATE TEMPORARY TABLE x(id INT PRIMARY KEY)", "temporary tables"},
                {"CREATE LOCAL TEMPORARY TABLE x(id INT PRIMARY KEY)", "temporary tables"},
                {"CREATE MEMORY GLOBAL TEMPORARY TABLE x(id INT PRIMARY KEY)", "temporary tables"},
                {"CREATE TRIGGER audit BEFORE INSERT ON piece FOR EACH ROW CALL '"
                        + ContextDatabaseTest.NoTrigger.class.getName() + "'", "'audit' is a trigger"}};
        for (String[] c : cases) {
            try (ContextEngine other = new ContextEngine()) {
                other.schema("CREATE TABLE piece(id VARCHAR PRIMARY KEY)");
                rejected(() -> other.schema(c[0]), c[1]);
            }
        }
    }

    /** Each has a control character that H2 skips as a space and Java takes for a part of a word. */
    @Test
    void controlCharactersInSqlCodeAreRejected() {
        String[][] schemas = {
                {"CREATE \u0001DOMAIN view AS INT", "U+0001"},
                {"CREATE \u0001SCHEMA index", "U+0001"},
                {"CREATE \u0008ROLE view", "U+0008"},
                {"CREATE \u000eCONSTANT view VALUE 1", "U+000E"},
                {"CREATE TABLE x(id INT PRIMARY KEY)\u001b", "U+001B"},
                {"\u0000CREATE TABLE x(id INT PRIMARY KEY)", "U+0000"}};
        for (String[] c : schemas) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> other.schema(c[0]), "control character " + c[1]);
            }
        }
        List<Consumer<ContextEngine>> definitions = List.of(
                e -> e.exec("DELETE FROM \u0001piece", ParamSource.NONE),
                e -> e.defineQuery("q", "SELECT * FROM FINAL \u0001TABLE(UPDATE piece SET cell = 'x')"),
                e -> e.defineEffect("e", "\u0001DELETE FROM piece"));
        for (Consumer<ContextEngine> definition : definitions) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> definition.accept(other), "control character U+0001");
            }
        }
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        for (String sql : new String[]{
                "SELECT * FROM FINAL \u0001TABLE(UPDATE piece SET cell = 'x')",
                "SELECT * FROM FINAL TABLE \u0001(UPDATE piece SET cell = 'x')",
                "SELECT * FROM \u0001FINAL TABLE(UPDATE piece SET cell = 'x')",
                "SELECT \u0001_ROWID_ FROM piece",
                "\u0001FINAL TABLE("}) {
            rejected(() -> engine.select(image, sql, ParamSource.NONE), "control character U+0001");
            rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                    session -> session.query(sql, ParamSource.NONE)), "control character U+0001");
        }
        rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                session -> session.exec("DELETE FROM \u0001piece", ParamSource.NONE)), "control character U+0001");
        assertEquals(3, content(image).size());
    }

    @Test
    void controlCharactersInALiteralAQuotedNameOrACommentAreAccepted() {
        engine.exec("UPDATE piece SET cell = '\u0001' WHERE id = 'p1' /* \u0002 */ -- \u000e", ParamSource.NONE);
        ContextImage image = engine.start();
        assertEquals(List.of(List.of("\u0001")),
                read(image, "SELECT cell AS \"\u0001\" FROM piece WHERE cell = '\u0001'"));
    }

    /** H2's JDBC layer blanks out these braces before it parses, which joins what they keep apart. */
    @Test
    void jdbcEscapeBracesInSqlCodeAreRejected() {
        ContextImage image = engine.start();
        for (String sql : new String[]{
                "SELECT * FROM FINAL {fn TABLE(UPDATE piece SET cell = 'x')}",
                "SELECT * FROM FINAL TABLE {fn (UPDATE piece SET cell = 'x')}",
                "SELECT {d '2020-01-01'} FROM piece",
                "SELECT id FROM piece }"}) {
            rejected(() -> engine.select(image, sql, ParamSource.NONE), "JDBC escape syntax is not supported");
        }
        assertEquals(List.of(List.of("{a}")), read(image, "SELECT '{a}' AS \"{b}\" /* {c} */ FROM piece LIMIT 1"));
        assertEquals(3, read(image, "SELECT id, CAST(DATE '2020-01-01' AS VARCHAR) FROM piece").size());
    }

    @Test
    void jdbcEscapeBracesStopADefinition() {
        List<Consumer<ContextEngine>> definitions = List.of(
                e -> e.schema("CREATE TABLE x(id INT PRIMARY KEY {)"),
                e -> e.exec("DELETE FROM piece WHERE id = {fn LCASE('A')}", ParamSource.NONE),
                e -> e.defineQuery("q", "SELECT * FROM FINAL {fn TABLE(DELETE FROM piece)}"),
                e -> e.defineEffect("e", "DELETE FROM piece }"));
        for (Consumer<ContextEngine> definition : definitions) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> definition.accept(other), "JDBC escape syntax is not supported");
            }
        }
    }

    /** H2's escape layer does not read these forms reliably. */
    @Test
    void bracesInDollarQuotesAndBackticksAreRejected() {
        String[] reads = {
                "SELECT $${fn a}$$ FROM piece",
                "SELECT $$a}$$ FROM piece",
                "SELECT id AS `{a}` FROM piece"};
        for (String sql : reads) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> other.defineQuery("q", sql), "JDBC escape syntax is not supported");
            }
        }
        ContextImage image = engine.start();
        for (String sql : reads) {
            rejected(() -> engine.select(image, sql, ParamSource.NONE), "JDBC escape syntax is not supported");
        }
    }

    /** Without the check, H2 reads the literal as {@code hello  name }, or answers with a bare syntax error. */
    @Test
    void aBraceWithANestedBlockCommentIsRejectedEverywhere() {
        String[] reads = {"SELECT /* was: /* old */ don't */ 'hello {name}' AS z -- it's",
                "SELECT /* was: /* old */ don't */ '{id}' AS z -- it's",
                "SELECT id /* /* x */ { */ FROM piece", "SELECT id /* /* x */ } */ FROM piece"};
        String why = "nested block comment";
        for (String sql : reads) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> other.defineQuery("q", sql), why);
                rejected(() -> other.defineEffect("e", sql), why);
                rejected(() -> other.exec(sql, ParamSource.NONE), why);
                rejected(() -> other.schema("CREATE VIEW v AS " + sql), why);
            }
        }
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        for (String sql : reads) {
            rejected(() -> engine.select(image, sql, ParamSource.NONE), why);
            rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                    session -> session.query(sql, ParamSource.NONE)), why);
            rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                    session -> session.exec(sql, ParamSource.NONE)), why);
        }
    }

    @Test
    void aNestedBlockCommentWithoutABraceRuns() {
        engine.schema("CREATE TABLE t1(id VARCHAR PRIMARY KEY)");
        engine.exec("INSERT INTO t1 VALUES ('a')", ParamSource.NONE);
        ContextImage image = engine.start();
        assertEquals(List.of(List.of("a")), read(image, "SELECT id /* a /* b */ c */ FROM t1"));
    }
    /** H2 leaves the braces of a comment alone. */
    @Test
    void bracesInCommentsAreAccepted() {
        engine.schema("-- piece {id, cell}\nCREATE TABLE t1(id VARCHAR PRIMARY KEY)");
        engine.exec("INSERT INTO t1 VALUES ('a') // }", ParamSource.NONE);
        engine.defineQuery("q", "SELECT id /* {id} */ FROM t1 -- {fn x");
        ContextImage image = engine.start();
        assertEquals(List.of(List.of("a")), read(image, "SELECT id FROM t1 -- returns {id}"));
        assertEquals(List.of(List.of("a")), read(image, "SELECT id /* {id} */ FROM t1"));
        assertEquals(List.of(List.of("a")), read(image, "SELECT id FROM t1 // { /* {fn x"));
    }

    /**
     * After a number or a parameter H2 starts a dollar-quoted string at {@code $$}, which hides from it the quote
     * that would otherwise open a literal around the rest of the text.
     */
    @Test
    void aDollarGluedToANumberOrAParameterIsRejectedInAProgram() {
        String[][] schemas = {
                {"CREATE VIEW w AS SELECT TOP 1$$'$$ id FROM piece; CREATE ROLE r1 --'", "1$$"}};
        for (String[] c : schemas) {
            try (ContextEngine other = new ContextEngine()) {
                other.schema("CREATE TABLE piece(id VARCHAR PRIMARY KEY)");
                rejected(() -> other.schema(c[0]), "'" + c[1] + "'", "must stand alone");
            }
        }
        String alias = "DELETE FROM piece WHERE id IN (SELECT TOP 1$$'$$ FROM piece);"
                + " CREATE ALIAS zabs FOR 'java.lang.Math.abs(int)' --'";
        List<Consumer<ContextEngine>> definitions = List.of(
                e -> e.exec(alias, ParamSource.NONE),
                e -> e.defineEffect("e", alias),
                e -> e.defineQuery("q", "SELECT TOP 1$$'$$, _ROWID_ FROM piece --'"));
        for (Consumer<ContextEngine> definition : definitions) {
            try (ContextEngine other = new ContextEngine()) {
                other.schema("CREATE TABLE piece(id VARCHAR PRIMARY KEY)");
                rejected(() -> definition.accept(other), "'1$$'", "must stand alone");
            }
        }
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                session -> session.exec(alias, ParamSource.NONE)), "'1$$'", "must stand alone");
        String[][] reads = {
                {"SELECT TOP 2$$'$$, id FROM FINAL TABLE(UPDATE piece SET cell = 'x') --'", "2$$"},
                {"SELECT TOP 2L$$'$$, id FROM FINAL TABLE(UPDATE piece SET cell = 'x') --'", "2L$$"},
                {"SELECT TOP :n$$'$$, id FROM FINAL TABLE(UPDATE piece SET cell = 'x') --'", ":n$$"},
                {"SELECT TOP :n.m$$'$$, _ROWID_ FROM piece --'", ":n.m$$"},
                {"SELECT TOP ?$$'$$, _ROWID_ FROM piece --'", "?$$"},
                {"SELECT TOP 1.e0$$'$$, _ROWID_ FROM piece --'", "1.e0$$"},
                {"SELECT TOP .5$$'$$, _ROWID_ FROM piece --'", ".5$$"},
                {"SELECT TOP 1$$'$$ x, (@c:=COALESCE(@c,0)+1) n FROM piece --'", "1$$"}};
        ParamSource two = params(Map.of("n", 2, "n.m", 2));
        for (String[] c : reads) {
            rejected(() -> engine.select(image, c[0], two), "'" + c[1] + "'", "must stand alone");
        }
        assertEquals(3, content(image).size());
    }

    /** H2 ends a number where its digits end, so what is glued to it is a word of its own. */
    @Test
    void aWordGluedToANumberIsRejectedInAProgram() {
        ContextImage image = engine.start();
        String[][] reads = {
                {"SELECT TOP 2L_ROWID_ FROM piece", "2L_ROWID_"},
                {"SELECT TOP 2l_ROWID_ FROM piece", "2l_ROWID_"},
                {"SELECT id FROM piece WHERE LENGTH(id)>0LORDER BY id DESC", "0LORDER"},
                {"SELECT id FROM piece WHERE LENGTH(id)=1and LENGTH(kind)=2", "1and"},
                {"SELECT 1FROM piece", "1FROM"},
                {"SELECT 1d FROM piece", "1d"},
                {"SELECT 2$$ FROM piece", "2$$"},
                {"SELECT 1.5L FROM piece", "1.5L"},
                {"SELECT 1__000 FROM piece", "1__000"},
                {"SELECT 1_000_ FROM piece", "1_000_"},
                {"SELECT .5_0 FROM piece", ".5_0"},
                {"SELECT id FROM piece WHERE LENGTH(id) > 1e", "1e"},
                {"SELECT id FROM piece WHERE LENGTH(id) > 0x", "0x"}};
        for (String[] c : reads) {
            rejected(() -> engine.select(image, c[0], ParamSource.NONE), "'" + c[1] + "'", "must stand alone");
        }
    }

    @Test
    void numbersThatStandAloneAreAccepted() {
        engine.schema("CREATE TABLE t1(col_2 DECIMAL(10,2) PRIMARY KEY, x1 INT DEFAULT 0x1F, s VARCHAR DEFAULT '2L$$')");
        engine.exec("INSERT INTO t1(col_2) VALUES (.5), (1.), (12), (1.5E-3), (1e3)", ParamSource.NONE);
        engine.defineEffect("Add", "INSERT INTO t1(col_2, x1) VALUES (:a1, 0X1f)");
        ContextImage image = apply(engine.start(), "Add", Map.of("a1", 7));
        assertEquals(5, read(image, "SELECT col_2, x1 FROM t1 WHERE col_2 < 1.5e3 AND col_2 > 1E-10 AND x1>0"
                + " AND s IS NULL OR s = '2L$$' LIMIT 5").size());
    }

    @Test
    void theNumberFormsOfH2AreAccepted() {
        engine.schema("CREATE TABLE t1(n BIGINT PRIMARY KEY, x DECIMAL(1_0,2) DEFAULT 1_000.5)");
        engine.exec("INSERT INTO t1(n) VALUES (1L), (2l), (1_000), (0b101), (0o17), (0x1_F), (0x_2F), (2_000L)",
                ParamSource.NONE);
        engine.defineEffect("Add", "INSERT INTO t1(n) VALUES (100L)");
        ContextImage image = apply(engine.start(), "Add", Map.of());
        assertEquals(1, read(image, "SELECT n FROM t1 WHERE n = 1L").size());
        assertEquals(1, read(image, "SELECT 100L FROM t1 WHERE n = 100").size());
        assertEquals(2, read(image, "SELECT n FROM t1 ORDER BY n LIMIT 2L").size());
        assertEquals(9, read(image, "SELECT n FROM t1 WHERE x = 1_000.5").size());
    }

    @Test
    void aFailedDefinitionDoesNotStopTheStart() {
        rejected(() -> engine.schema("CREATE SYNONYM p2 FOR piece"), "p2");
        rejected(() -> engine.defineCbt("x", "NoSuchQuery", true), "NoSuchQuery");
        ContextImage image = engine.start();
        assertTrue(engine.isStarted());
        assertTrue(engine.cbts().isEmpty());
        rejected(() -> engine.select(image, "SELECT * FROM p2", ParamSource.NONE), "p2");
    }

    @Test
    void noKindOfFailedDefinitionStopsTheStart() {
        List<Consumer<ContextEngine>> failing = List.of(
                e -> e.populate("nosuch", List.of(Map.of("id", "x"))),
                e -> e.exec("DELETE FROM nosuch", ParamSource.NONE),
                e -> e.defineQuery("q", "DELETE FROM piece"),
                e -> {
                    e.defineEffect("e", null);
                    e.defineEffect("e", null);
                },
                e -> e.defineCbt("c", "NoSuchQuery", true));
        for (Consumer<ContextEngine> definition : failing) {
            try (ContextEngine other = new ContextEngine()) {
                rejected(() -> definition.accept(other));
                other.start();
                assertTrue(other.cbts().isEmpty());
            }
        }
    }

    @Test
    void aFailureCaughtByTheEffectDoesNotFailIt() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        for (Consumer<ContextEngine.EffectSession> failing : List.<Consumer<ContextEngine.EffectSession>>of(
                session -> session.exec("DELETE FROM piece WHERE id='p1'; UPDATE nosuch SET x=1", ParamSource.NONE),
                session -> session.exec("TRUNCATE TABLE piece", ParamSource.NONE),
                session -> session.query("SELECT * FROM nosuch", ParamSource.NONE))) {
            ContextImage after = engine.applyEffect(image, "Js", ParamSource.NONE, session -> {
                session.exec("DELETE FROM piece WHERE id='p2'", ParamSource.NONE);
                try {
                    failing.accept(session);
                } catch (RuntimeException ignored) {
                    // as a JS effect may do
                }
                session.exec("DELETE FROM piece WHERE id='k'", ParamSource.NONE);
            });
            assertEquals(List.of("p1"), read(after, "SELECT id FROM piece ORDER BY id").stream()
                    .map(row -> row.get(0)).collect(Collectors.toList()));
            assertEquals(3, content(image).size());
        }
    }

    @Test
    void theOriginalErrorSurvivesAFailingRollback() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        BPjsRuntimeException e = rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE, session -> {
            engine.close();
            throw new IllegalArgumentException("boom");
        }), "Js", "boom");
        assertEquals("boom", e.getCause().getMessage());
    }

    static Stream<Arguments> nullArguments() {
        return Stream.of(
                nullCase("ctx.schema", "sql", e -> e.schema(null)),
                nullCase("populate", "table", e -> e.populate(null, List.of())),
                nullCase("populate", "rows", e -> e.populate("piece", null)),
                nullCase("populate", "row", e -> e.populate("piece", Collections.singletonList(null))),
                nullCase("ctx.exec", "sql", e -> e.exec(null, ParamSource.NONE)),
                nullCase("ctx.exec", "params", e -> e.exec("DELETE FROM piece", null)),
                nullCase("ctx.query", "name", e -> e.defineQuery(null, WHITE_PAWNS)),
                nullCase("ctx.query", "sql", e -> e.defineQuery("Q", null)),
                nullCase("ctx.effect", "eventName", e -> e.defineEffect(null, null)),
                nullCase("ctx.bthread", "name", e -> e.defineCbt(null, "Q", true)),
                nullCase("ctx.bthread", "queryName", e -> e.defineCbt("c", null, true)),
                nullCase("applyEffect", "image", e -> e.applyEffect(null, "Move", ParamSource.NONE, null)),
                nullCase("applyEffect", "eventName", e -> e.applyEffect(e.start(), null, ParamSource.NONE, null)),
                nullCase("applyEffect", "eventData", e -> e.applyEffect(e.start(), "Move", null, null)),
                nullCase("applyEffect", "jsBody", e -> {
                    e.defineEffect("Js", null);
                    e.applyEffect(e.start(), "Js", ParamSource.NONE, null);
                }),
                nullCase("results", "image", e -> e.results(null, "Q")),
                nullCase("results", "queryName", e -> e.results(e.start(), null)),
                nullCase("select", "image", e -> e.select(null, "SELECT 1", ParamSource.NONE)),
                nullCase("select", "sql", e -> e.select(e.start(), null, ParamSource.NONE)),
                nullCase("select", "params", e -> e.select(e.start(), "SELECT 1", null)),
                nullCase("changes", "before", e -> e.changes(null, e.start())),
                nullCase("changes", "after", e -> e.changes(e.start(), null)),
                nullCase("db.query", "sql", e -> inEffect(e, session -> session.query(null, ParamSource.NONE))),
                nullCase("db.exec", "params", e -> inEffect(e, session -> session.exec("DELETE FROM piece", null))));
    }

    private static Arguments nullCase(String call, String argument, Consumer<ContextEngine> action) {
        return Arguments.of(call, argument, action);
    }

    private static void inEffect(ContextEngine engine, ContextEngine.EffectBody body) {
        engine.defineEffect("Js", null);
        engine.applyEffect(engine.start(), "Js", ParamSource.NONE, body);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("nullArguments")
    void nullArgumentsAreNamed(String call, String argument, Consumer<ContextEngine> action) {
        rejected(() -> action.accept(engine), call, "'" + argument + "' is null");
    }

    @Test
    void concurrentReadsSeeTheImageTheyAskFor() throws Exception {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        engine.defineCbt("pawn", "WhitePawn", true);
        engine.defineEffect("Capture", "DELETE FROM piece WHERE id = :id");
        ContextImage before = engine.start();
        ContextImage after = apply(before, "Capture", Map.of("id", "p1"));
        ExecutorService threads = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> readers = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int offset = t;
                readers.add(threads.submit(() -> {
                    for (int i = 0; i < 200; i++) {
                        boolean old = (i + offset) % 2 == 0;
                        ContextImage image = old ? before : after;
                        List<List<Object>> expected = old
                                ? List.of(List.of("p1"), List.of("p2")) : List.of(List.of("p2"));
                        assertEquals(expected, engine.results(image, "WhitePawn").identities());
                        assertEquals(expected,
                                read(image, "SELECT id FROM piece WHERE kind = 'Pawn' ORDER BY id"));
                    }
                }));
            }
            for (Future<?> reader : readers) {
                reader.get(60, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    void sessionExecRejectsOtherStatements() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        for (String statement : new String[]{"TRUNCATE TABLE piece", "CREATE TABLE t(id INT PRIMARY KEY)",
                "COMMIT", "SET REFERENTIAL_INTEGRITY FALSE"}) {
            rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE, session -> {
                session.exec("DELETE FROM piece", ParamSource.NONE);
                session.exec(statement, ParamSource.NONE);
            }), SqlText.firstKeyword(statement));
        }
        assertEquals(3, content(image).size());
    }

    @Test
    void effectThatChangesNothingReturnsTheSameImage() {
        engine.defineEffect("Touch", "UPDATE piece SET cell = cell");
        ContextImage image = engine.start();
        assertSame(image, move(image, "zz", "a3"));
        assertSame(image, apply(image, "Touch", Map.of()));
    }

    @Test
    void equalContextsAreTheSameObject() {
        ContextImage initial = engine.start();
        ContextImage twiceMoved = move(move(initial, "a2", "a3"), "a3", "a2");
        assertSame(initial, twiceMoved);
    }

    @Test
    void jsBodyEffectRunsWithASession() {
        engine.defineEffect("Promote", null);
        ContextImage image = engine.start();
        ContextImage promoted = engine.applyEffect(image, "Promote", ParamSource.NONE, session -> {
            assertEquals(1, session.exec("UPDATE piece SET kind='Queen' WHERE id = :id", p -> "p1"));
            assertEquals(List.of(List.of("Queen")),
                    values(session.query("SELECT kind FROM piece WHERE id = 'p1'", ParamSource.NONE)));
        });
        assertEquals(List.of(List.of("Queen")), read(promoted, "SELECT kind FROM piece WHERE id = 'p1'"));
    }

    @Test
    void sessionQueryOnlyReads() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        for (String sql : new String[]{"DELETE FROM piece", "SELECT 1; DELETE FROM piece",
                "WITH x AS (SELECT 1) DELETE FROM piece"}) {
            rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE,
                    session -> session.query(sql, ParamSource.NONE)));
        }
        assertEquals(3, content(image).size());
    }

    @Test
    void theEngineCannotBeReadWhileAnEffectRuns() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        rejected(() -> engine.applyEffect(image, "Js", ParamSource.NONE, session -> {
            session.exec("DELETE FROM piece", ParamSource.NONE);
            engine.select(image, "SELECT 1", ParamSource.NONE);
        }), "Js", "while an effect runs");
        assertEquals(3, content(image).size());
    }

    @Test
    void sessionIsInvalidAfterTheEffect() {
        engine.defineEffect("Js", null);
        ContextImage image = engine.start();
        List<ContextEngine.EffectSession> kept = new ArrayList<>();
        engine.applyEffect(image, "Js", ParamSource.NONE, kept::add);
        assertThrows(IllegalStateException.class, () -> kept.get(0).query("SELECT 1", ParamSource.NONE));
        assertThrows(IllegalStateException.class, () -> kept.get(0).exec("DELETE FROM piece", ParamSource.NONE));
    }

    @Test
    void identityIsThePrimaryKeyOfTheSourceTable() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        ContextImage image = engine.start();
        QueryResult result = engine.results(image, "WhitePawn");
        assertEquals(List.of(List.of("p1"), List.of("p2")), result.identities());
        assertEquals(List.of("id"), result.keyColumns());
        assertEquals(List.of("id", "kind", "color", "cell"), result.columns());
        assertTrue(result.contains(List.of("p1")));
        assertFalse(result.contains(List.of("k")));
        assertArrayEquals(new Object[]{"p2", "Pawn", "white", "b2"}, result.row(List.of("p2")));
        assertNull(result.row(List.of("k")));
        assertSame(result, engine.results(image, "WhitePawn"));
    }

    @Test
    void joinIdentityHasTheKeyOfEachSide() {
        engine.defineQuery("Pair", PAIRS);
        QueryResult result = engine.results(engine.start(), "Pair");
        assertEquals(List.of("attacker", "king"), result.keyColumns());
        assertEquals(List.of(List.of("p1", "k"), List.of("p2", "k")), result.identities());
    }

    @Test
    void compositePrimaryKeyIsTheIdentity() {
        seats();
        engine.defineQuery("Seats", "SELECT * FROM seat");
        QueryResult result = engine.results(engine.start(), "Seats");
        assertEquals(List.of("room", "n"), result.keyColumns());
        assertEquals(List.of(List.of("r", 1L), List.of("r", 2L)), result.identities());
    }

    private void seats() {
        engine.schema("CREATE TABLE seat(room VARCHAR, n INT, PRIMARY KEY(room, n))");
        engine.exec("INSERT INTO seat VALUES ('r', 2), ('r', 1)", ParamSource.NONE);
    }

    @Test
    void computedColumnsAreAllowedNextToTheKey() {
        engine.defineQuery("Upper", "SELECT id, UPPER(kind) AS k FROM piece");
        assertEquals(List.of("id"), engine.results(engine.start(), "Upper").keyColumns());
    }

    @Test
    void missingPrimaryKeyColumnIsRejected() {
        engine.defineQuery("NoKey", "SELECT kind, color FROM piece");
        rejected(engine::start, "NoKey", "piece", "'id'");
        try (ContextEngine other = new ContextEngine()) {
            other.schema("CREATE TABLE seat(room VARCHAR, n INT, PRIMARY KEY(room, n))");
            other.defineQuery("NoNumber", "SELECT room FROM seat");
            rejected(other::start, "NoNumber", "seat", "'n'");
        }
    }

    @Test
    void queryWithoutTableColumnsIsRejected() {
        engine.defineQuery("Count", "SELECT COUNT(*) AS n FROM piece");
        rejected(engine::start, "Count");
    }

    @Test
    void duplicateColumnLabelIsRejected() {
        engine.defineQuery("Dup", "SELECT * FROM piece a JOIN piece k ON a.color <> k.color");
        rejected(engine::start, "Dup", "'id'");
    }

    @Test
    void duplicateIdentityIsAnError() {
        engine.populate("piece", List.of(piece("q", "Pawn", "black", "a7")));
        engine.defineQuery("OneSide", "SELECT a.id AS attacker FROM piece a JOIN piece k ON a.color <> k.color");
        rejected(engine::start, "OneSide", "same identity");
        assertFalse(engine.isStarted());
    }

    @Test
    void queryWithASqlErrorOrAParameterIsRejected() {
        engine.defineQuery("Broken", "SELECT * FROM nosuch");
        rejected(engine::start, "Broken", "nosuch");
        try (ContextEngine other = new ContextEngine()) {
            other.schema("CREATE TABLE t(id INT PRIMARY KEY)");
            other.defineQuery("Param", "SELECT * FROM t WHERE id = :x");
            rejected(other::start, "Param", ":x");
        }
    }

    @Test
    void changesReportAddedAndRemoved() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        engine.defineCbt("pawn", "WhitePawn", true);
        engine.defineEffect("Capture", "DELETE FROM piece WHERE id = :id");
        ContextImage image = engine.start();
        ContextImage captured = apply(image, "Capture", Map.of("id", "p1"));
        List<ContextEngine.QueryChange> changes = engine.changes(image, captured);
        assertEquals(1, changes.size());
        assertEquals("WhitePawn", changes.get(0).query);
        assertEquals(List.of(List.of("p1")), changes.get(0).removed);
        assertEquals(List.of(), changes.get(0).added);
        ContextEngine.QueryChange back = engine.changes(captured, image).get(0);
        assertEquals(List.of(List.of("p1")), back.added);
        assertEquals(List.of(), back.removed);
    }

    @Test
    void joinChangesWhenEitherSideChanges() {
        engine.defineQuery("Pair", PAIRS);
        engine.defineCbt("pair", "Pair", true);
        engine.defineEffect("Capture", "DELETE FROM piece WHERE id = :id");
        ContextImage image = engine.start();
        List<ContextEngine.QueryChange> changes = engine.changes(image, apply(image, "Capture", Map.of("id", "k")));
        assertEquals(List.of(List.of("p1", "k"), List.of("p2", "k")), changes.get(0).removed);
    }

    @Test
    void queriesOnUnchangedTablesAreNotReported() {
        engine.schema("CREATE TABLE room(id VARCHAR PRIMARY KEY)");
        engine.exec("INSERT INTO room VALUES ('r1')", ParamSource.NONE);
        engine.defineQuery("Rooms", "SELECT * FROM room");
        engine.defineCbt("room", "Rooms", true);
        engine.defineEffect("Capture", "DELETE FROM piece WHERE id = :id");
        ContextImage image = engine.start();
        ContextImage captured = apply(image, "Capture", Map.of("id", "p1"));
        assertEquals(List.of(), engine.changes(image, captured));
        assertSame(engine.results(image, "Rooms"), engine.results(captured, "Rooms"));
    }

    @Test
    void queryWithoutCbtIsNotReported() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        ContextImage image = engine.start();
        assertEquals(List.of(), engine.changes(image, move(image, "a2", "a3")));
    }

    @Test
    void aQueryThroughAViewSeesChangesOfTheViewedTable() {
        engine.schema("CREATE TABLE marker(cell VARCHAR PRIMARY KEY); CREATE VIEW target AS SELECT * FROM marker");
        engine.defineQuery("OnTarget", "SELECT id FROM piece WHERE cell IN (SELECT cell FROM target)");
        engine.defineCbt("onTarget", "OnTarget", true);
        engine.defineEffect("Mark", "INSERT INTO marker VALUES ('a2')");
        ContextImage image = engine.start();
        ContextImage marked = apply(image, "Mark", Map.of());
        assertEquals(List.of(List.of("p1")), engine.changes(image, marked).get(0).added);
    }

    @Test
    void aQueryWithAUnicodeEscapedNameReadsAllTables() {
        engine.defineQuery("Escaped", "SELECT * FROM U&\"pi\\0065ce\"");
        engine.defineCbt("escaped", "Escaped", true);
        engine.defineEffect("Capture", "DELETE FROM piece WHERE id = :id");
        ContextImage image = engine.start();
        ContextImage captured = apply(image, "Capture", Map.of("id", "p1"));
        assertEquals(List.of(List.of("p1")), engine.changes(image, captured).get(0).removed);
    }

    @Test
    void selectIsReadOnly() {
        ContextImage image = engine.start();
        for (String sql : new String[]{"DELETE FROM piece", "SELECT 1; DELETE FROM piece",
                "WITH x AS (SELECT 1) DELETE FROM piece"}) {
            rejected(() -> engine.select(image, sql, ParamSource.NONE));
        }
        // so is a select that changes data as it reads
        rejected(() -> engine.select(image, "SELECT * FROM OLD TABLE (DELETE FROM piece)", ParamSource.NONE),
                "OLD TABLE");
        assertEquals(3, content(image).size());
    }

    @Test
    void selectSeesTheRequestedImage() {
        ContextImage i0 = engine.start();
        ContextImage i1 = move(i0, "a2", "a3");
        String sql = "SELECT cell FROM piece WHERE id = 'p1'";
        assertEquals(List.of(List.of("a2")), read(i0, sql));
        assertEquals(List.of(List.of("a3")), read(i1, sql));
        assertEquals(List.of(List.of("a2")), read(i0, sql));
    }

    @Test
    void definitionErrorsNameTheCulprit() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        engine.defineCbt("pawn", "WhitePawn", true);
        rejected(() -> engine.defineCbt("x", "NoSuchQuery", true), "NoSuchQuery");
        rejected(() -> engine.defineCbt("pawn", "WhitePawn", false), "pawn");
        rejected(() -> engine.defineEffect("Move", "DELETE FROM piece"), "Move");
        rejected(() -> engine.populate("nosuch", List.of(Map.of("id", "x"))), "nosuch");
        rejected(() -> engine.defineQuery("WhitePawn", WHITE_PAWNS), "WhitePawn");
        rejected(() -> engine.defineQuery("Write", "DELETE FROM piece"), "Write");
        rejected(() -> engine.schema("CREATE TABLE tag(name VARCHAR)"), "tag");
    }

    @Test
    void theDefinitionsCanBeAskedFor() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        engine.defineCbt("pawn", "WhitePawn", false);
        assertTrue(engine.hasEffect("Move"));
        assertFalse(engine.hasEffect("Other"));
        assertTrue(engine.isQuery("WhitePawn"));
        assertFalse(engine.isQuery("Other"));
        ContextEngine.CbtDef cbt = engine.cbts().iterator().next();
        assertEquals("pawn", cbt.name);
        assertEquals("WhitePawn", cbt.query);
        assertFalse(cbt.endWithContext);
        assertEquals(1, engine.cbtsOf("WhitePawn").size());
        assertTrue(engine.cbtsOf("Other").isEmpty());
    }

    @Test
    void adoptReturnsTheCanonicalInstance() throws IOException, ClassNotFoundException {
        ContextImage image = engine.start();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(image);
        }
        ContextImage copy;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (ContextImage) in.readObject();
        }
        assertNotSame(image, copy);
        assertSame(image, engine.adopt(copy));
        assertSame(image, engine.byId(engine.idOf(image)));
    }

    @Test
    void portableSnapshotsIsOffByDefault() {
        assertFalse(engine.isPortableSnapshots());
        engine.setPortableSnapshots(true);
        assertTrue(engine.isPortableSnapshots());
    }

    @Test
    void closedEngineRejectsEverything() {
        engine.defineQuery("WhitePawn", WHITE_PAWNS);
        ContextImage image = engine.start();
        engine.close();
        engine.close();
        List<Executable> uses = List.of(
                () -> engine.schema("CREATE TABLE t(id INT PRIMARY KEY)"),
                () -> engine.populate("piece", List.of()),
                () -> engine.exec("DELETE FROM piece", ParamSource.NONE),
                () -> engine.defineQuery("q", "SELECT * FROM piece"),
                () -> engine.defineEffect("e", "DELETE FROM piece"),
                () -> engine.defineCbt("c", "WhitePawn", true),
                engine::start,
                engine::isStarted,
                () -> engine.hasEffect("Move"),
                () -> engine.isQuery("WhitePawn"),
                engine::cbts,
                () -> engine.cbtsOf("WhitePawn"),
                () -> move(image, "a2", "a3"),
                () -> engine.results(image, "WhitePawn"),
                () -> engine.select(image, "SELECT 1", ParamSource.NONE),
                () -> engine.changes(image, image),
                () -> engine.adopt(image),
                () -> engine.idOf(image),
                () -> engine.byId(0),
                () -> engine.setPortableSnapshots(true),
                engine::isPortableSnapshots);
        uses.forEach(use -> assertThrows(IllegalStateException.class, use));
    }
}
