package il.ac.bgu.cs.bp.bpjs.context;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlTextTest {

    @Test
    void splitsOnSemicolonsOutsideLiterals() {
        assertEquals(List.of("DELETE FROM a", "UPDATE b SET x = ';'"),
                SqlText.splitStatements("DELETE FROM a;\n UPDATE b SET x = ';' ; "));
    }

    @Test
    void ignoresSemicolonsInComments() {
        assertEquals(List.of("SELECT 1 -- a;b\n FROM t"), SqlText.splitStatements("SELECT 1 -- a;b\n FROM t"));
        assertEquals(List.of("SELECT /* ; */ 1", "SELECT \"a;b\""),
                SqlText.splitStatements("SELECT /* ; */ 1; SELECT \"a;b\""));
    }

    @Test
    void dropsStatementsThatAreOnlyComments() {
        assertEquals(List.of("DELETE FROM a"), SqlText.splitStatements("DELETE FROM a; -- done"));
        assertEquals(List.of(), SqlText.splitStatements(" ; /* nothing */ ;"));
    }

    @Test
    void findsFirstKeywordSkippingComments() {
        assertEquals("UPDATE", SqlText.firstKeyword("  /* c */ update t set a=1"));
        assertEquals("SELECT", SqlText.firstKeyword("-- c\nselect 1"));
        assertEquals("", SqlText.firstKeyword("   "));
    }

    @Test
    void collectsIdentifiersOutsideLiteralsAndComments() {
        assertEquals(Set.of("select", "p", "id", "from", "piece", "where", "kind"),
                SqlText.identifiers("SELECT p.id FROM Piece p WHERE kind = 'Pawn of room'"));
        assertEquals(Set.of("select", "a1", "from", "my_table"),
                SqlText.identifiers("SELECT a1 -- hidden\n FROM /* gone */ My_Table"));
    }

    @Test
    void includesQuotedIdentifiersAndSkipsNumbers() {
        assertEquals(Set.of("select", "from", "piece", "where", "x"),
                SqlText.identifiers("SELECT 12 FROM \"Piece\" WHERE x > 1e5"));
    }

    @Test
    void findsTheUseOfStateOutsideTheContext() {
        assertEquals("the session variable @x_1", SqlText.stateOutsideContext("SELECT SET(@x_1, 1)"));
        assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT t._rowid_ FROM t"));
        assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT \"_RowId_\" FROM t"));
        assertEquals("FINAL TABLE", SqlText.stateOutsideContext("SELECT * FROM final/**/table (DELETE FROM t)"));
        assertNull(SqlText.stateOutsideContext("SELECT '@x', \"@y\", my_rowid_, _rowid_x FROM t -- @z _ROWID_"));
        assertNull(SqlText.stateOutsideContext("SELECT renew, table_1 FROM old_table WHERE new = final"));
        assertNull(SqlText.stateOutsideContext("INSERT INTO new TABLE src"));
    }

    @Test
    void keepsIdentifierIgnorableCharactersInsideWordsAsH2Does() {
        assertEquals(Set.of("select", "from", "ro\u00adom", "pie\u200bce"),
                SqlText.identifiers("SELECT FROM ro\u00adom, pie\u200bce"));
    }

    @Test
    void aLiteralOrAQuotedNameDoesNotHideWhatFollowsIt() {
        for (String sql : new String[]{
                "SELECT id FROM t WHERE s='a' AND _ROWID_ > 0",
                "SELECT 'x' AS x, _ROWID_ AS r FROM t",
                "SELECT \"ID\", _ROWID_ AS r FROM t",
                "DELETE FROM t WHERE s='a' AND _ROWID_=1",
                "CREATE VIEW v AS SELECT 'q' AS q, _ROWID_ AS r FROM t"}) {
            assertEquals("_ROWID_", SqlText.stateOutsideContext(sql), sql);
        }
        assertNull(SqlText.stateOutsideContext("SELECT id AS \"a@b\" FROM t"));
        assertNull(SqlText.stateOutsideContext("SELECT '_ROWID_', 'a' AS x FROM t"));
        assertEquals("the session variable @v", SqlText.stateOutsideContext("SELECT 'a', @v"));
        assertEquals("NEW TABLE", SqlText.stateOutsideContext("SELECT 'a' FROM NEW TABLE (DELETE FROM t)"));
    }

    @Test
    void readsANoBreakSpaceAsSpaceBeforeADeltaTable() {
        assertEquals("FINAL TABLE", SqlText.stateOutsideContext("SELECT n FROM FINAL\u00a0TABLE(UPDATE t SET n=77)"));
        assertEquals("OLD TABLE", SqlText.stateOutsideContext("SELECT n FROM OLD TABLE\u00a0(DELETE FROM t)"));
    }

    @Test
    void readsTheControlCharactersThatH2TreatsAsSpaceBeforeADeltaTable() {
        for (char space = '\u001c'; space <= '\u001f'; space++) {
            String code = "U+" + Integer.toHexString(space);
            assertEquals("FINAL TABLE", SqlText.stateOutsideContext(
                    "SELECT n FROM FINAL" + space + "TABLE(UPDATE t SET n=77)"), code);
            assertEquals("NEW TABLE", SqlText.stateOutsideContext(
                    "SELECT n FROM NEW" + space + "TABLE(UPDATE t SET n=77)"), code);
            assertEquals("OLD TABLE", SqlText.stateOutsideContext(
                    "SELECT n FROM OLD TABLE" + space + "(DELETE FROM t)"), code);
        }
    }

    /** H2 takes a dotless i for an i, since its upper case is I. */
    @Test
    void foldsCaseAsH2Does() {
        assertEquals("FINAL TABLE", SqlText.stateOutsideContext("SELECT v FROM F\u0131NAL TABLE(UPDATE t SET v=77)"));
        assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT _ROW\u0131D_ FROM t"));
        assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT \"_ROW\u0131D_\" FROM t"));
        assertEquals("INSERT", SqlText.firstKeyword("\u0131nsert INTO t VALUES (1)"));
        assertTrue(SqlText.identifiers("SELECT * FROM p\u0131ece").contains("piece"));
        assertTrue(SqlText.identifiers("SELECT * FROM \"P\u0131ece\"").contains("piece"));
    }

    /**
     * H2 compares some keywords by the upper case of the whole word, which turns the ligature fi into FI, and
     * others character by character, which takes a capital dotted I for an I.
     */
    @Test
    void readsAKeywordByEitherOfH2sFoldingsOfCase() {
        assertAll(
                () -> assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT _ROW\u0130D_ FROM t")),
                () -> assertEquals("_ROWID_", SqlText.stateOutsideContext("SELECT \"_ROW\u0130D_\" FROM t")),
                () -> assertEquals("FINAL TABLE",
                        SqlText.stateOutsideContext("SELECT * FROM \uFB01nal TABLE(DELETE FROM t)")),
                () -> assertEquals("FINAL TABLE",
                        SqlText.stateOutsideContext("SELECT * FROM F\u0130NAL TABLE(DELETE FROM t)")),
                () -> assertEquals("FINAL TABLE",
                        SqlText.stateOutsideContext("SELECT * FROM \uFB01nal /* c */ TABLE(DELETE FROM t)")),
                () -> assertEquals("INSERT", SqlText.firstKeyword("\u0130NSERT INTO t VALUES (1)")),
                () -> assertTrue(SqlText.isSchemaStatement("CREATE \u0130NDEX i ON t(v)")),
                () -> assertTrue(SqlText.isSchemaStatement("CREATE UN\u0130QUE \u0131NDEX i ON t(v)")),
                () -> assertTrue(SqlText.isLeftToTheDatabase("CREATE AL\u0130AS f FOR 'x.y'")));
    }

    @Test
    void lettersOfAnotherLanguageInALiteralAreNoKeywords() {
        assertNull(SqlText.stateOutsideContext(
                "SELECT '\uFB01nal TABLE( _ROW\u0130D_ F\u0131NAL TABLE(', \u0131s\u0131k FROM \u0130l"));
    }

    @Test
    void detectsOrderBy() {
        assertTrue(SqlText.hasOrderBy("select * from t order  by a"));
        assertTrue(SqlText.hasOrderBy("select * from t ORDER /* c */\n BY a"));
        assertFalse(SqlText.hasOrderBy("select 'order by' from t"));
        assertFalse(SqlText.hasOrderBy("select * from t -- order by a"));
        assertFalse(SqlText.hasOrderBy("select order_by, byorder from t"));
    }

    @Test
    void treatsDoubleSlashAsALineComment() {
        String sql = "SELECT '1' // it's a; note\n FROM piece";
        assertEquals(Set.of("select", "from", "piece"), SqlText.identifiers(sql));
        assertEquals(List.of(sql), SqlText.splitStatements(sql));
        assertEquals("SELECT", SqlText.firstKeyword("// c\nselect 1"));
        assertFalse(SqlText.hasOrderBy("select * from t // order by a"));
    }

    @Test
    void endsLineCommentsAtACarriageReturn() {
        assertEquals(Set.of("select", "from", "piece"), SqlText.identifiers("SELECT 1 -- a\r FROM piece"));
        assertEquals(Set.of("select", "from", "piece"), SqlText.identifiers("SELECT 1 // a\r FROM piece"));
    }

    @Test
    void treatsDollarQuotesAsAString() {
        assertEquals(Set.of("select", "from", "piece"), SqlText.identifiers("SELECT $$it's$$ FROM piece"));
        assertEquals(List.of("SELECT $$a;b$$", "SELECT 2"), SqlText.splitStatements("SELECT $$a;b$$; SELECT 2"));
        assertFalse(SqlText.hasOrderBy("select $$order by$$ from t"));
        assertEquals(Set.of("select", "a$$b$$", "from", "piece"), SqlText.identifiers("SELECT a$$b$$ FROM piece"));
    }

    @Test
    void countsNestedBlockComments() {
        String sql = "SELECT 1 /* a /* b; */ ' */ FROM piece";
        assertEquals(Set.of("select", "from", "piece"), SqlText.identifiers(sql));
        assertEquals(List.of(sql), SqlText.splitStatements(sql));
        assertEquals("SELECT", SqlText.firstKeyword("/* /* */ update */ select 1"));
        assertFalse(SqlText.hasOrderBy("select * from t /* /* */ order by a */"));
    }

    @Test
    void keepsDollarAndOtherIdentifierCharactersInsideWords() {
        assertEquals(Set.of("select", "id", "from", "my$t"), SqlText.identifiers("SELECT id FROM my$t"));
        assertEquals(Set.of("select", "from", "\u20act", "e\u0301t"),
                SqlText.identifiers("SELECT FROM \u20act, e\u0301t"));
        assertFalse(SqlText.hasOrderBy("select order$ by from t"));
    }

    @Test
    void readsADoubledQuoteInAQuotedIdentifierAsOneQuote() {
        assertEquals(Set.of("select", "id", "from", "a\"b"), SqlText.identifiers("SELECT id FROM \"a\"\"b\""));
        assertEquals(Set.of("select", "from", "my table"), SqlText.identifiers("SELECT FROM \"My Table\""));
    }

    @Test
    void treatsBackticksAsQuotedIdentifiers() {
        assertEquals(Set.of("select", "as", "it's;", "from", "piece"), SqlText.identifiers("SELECT 1 AS `it's;` FROM piece"));
        assertEquals(List.of("SELECT `a;b`"), SqlText.splitStatements("SELECT `a;b`"));
    }
    /** A regular expression that repeats a group can overflow the stack on a long text. */
    @Test
    void numbersWithVeryManyUnderscoresAreRead() {
        String groups = "_1".repeat(100_000);
        String[] numbers = {"1" + groups, "1." + "1" + groups, "1e1" + groups, ".11" + groups, "0x1" + groups,
                "0b1" + groups, "0o1" + groups};
        for (String number : numbers) {
            String start = number.substring(0, 4);
            assertTrue(SqlText.isNumber(number), start);
            assertNull(SqlText.gluedToken("SELECT " + number + " FROM t"), start);
            assertEquals(number + "_", SqlText.gluedToken("SELECT " + number + "_ FROM t"), start);
        }
    }

    private static final String SILENTLY_ALTERED = "SELECT /* was: /* old */ don't */ 'hello {name}' AS z -- it's";

    /** H2's layer for the JDBC escape syntax ends a block comment at its first end, so it misreads the rest. */
    @Test
    void h2AltersALiteralAfterANestedBlockComment() throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(SILENTLY_ALTERED)) {
            assertTrue(result.next());
            assertEquals("hello  name ", result.getString(1));
        }
    }

    @Test
    void aNestedBlockCommentAndABraceDoNotGoTogether() {
        for (String sql : new String[]{SILENTLY_ALTERED, "SELECT /* /* */ ' */ '{id}' AS z -- '",
                "SELECT id /* /* x */ { */ FROM t", "SELECT id /* /* x */ } */ FROM t",
                "SELECT id /* /* x */ {1 */ FROM t", "SELECT id /* {a} /* */ } */ FROM t",
                "SELECT id /* { /* x */ */ FROM t", "SELECT id /* /* {id} */ */ FROM t",
                "SELECT id /* /* x */ */ FROM t -- {id}", "SELECT id /* /* x */ */ FROM t WHERE a = '{'",
                "SELECT \"{\" /* /* x */ */ FROM t", "SELECT id /* a } */ /* /* x */ */ FROM t"}) {
            assertTrue(SqlText.hasBraceAndNestedBlockComment(sql), sql);
        }
        for (String sql : new String[]{"SELECT id /* a /* b */ c */ FROM t", "SELECT id /* {id} */ FROM t",
                "SELECT id /* a */ /* } */ FROM t", "SELECT id /*/ { */ FROM t", "SELECT id -- /* /* {",
                "SELECT '/* /* */ {' FROM t"}) {
            assertFalse(SqlText.hasBraceAndNestedBlockComment(sql), sql);
        }
    }
    /**
     * Over every short text of the characters that numbers are made of, and some longer forms, the accepted
     * numbers are exactly those that H2 reads as one number.
     */
    @Test
    void acceptsExactlyTheNumbersThatH2Has() throws SQLException {
        List<String> texts = new ArrayList<>(List.of("0", "1", "2", "8", "."));
        for (int from = 0, length = 2; length <= 5; length++) {
            int to = texts.size();
            for (; from < to; from++) {
                for (char c : "0128_.exboFLl".toCharArray()) {
                    texts.add(texts.get(from) + c);
                }
            }
        }
        texts.addAll(List.of("1_000", "1_000.5", "1_000.5_0", "1_000l", "1_000L", "0B101", "0b1_0L", "0O17", "0o_17",
                "0X1f", "0x1_F", "0x_1F", "0x1Fl", "0x__1", "0x1__F", "1e+1_0", "1E-1_0", "1.5e-3", "1.e+5", "1e1_0L", ".1_0", ".5e1_0", "1_0.5", "1_0.e5", "1e+_1", "0x1_FL", "0b_1_0l",
                ".00_5", ".10_0", ".001_000", ".00_5_0", ".00_5e1_0", ".00__5", ".00_", ".0_0_5", "0b_1L", "0b_1l", "0o_1_7L", "0o_1_7l", "0x_1_Fl"));
        List<String> differences = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
                Statement statement = connection.createStatement()) {
            for (String text : texts) {
                // a lone dot is not a number, and neither is a text that starts with a dot and no digit
                if (text.charAt(0) == '.' && (text.length() == 1 || !Character.isDigit(text.charAt(1)))) {
                    continue;
                }
                boolean number;
                try {
                    statement.executeQuery("SELECT " + text + " AS z").close();
                    number = true;
                } catch (SQLException e) {
                    number = false;
                }
                if (number != SqlText.isNumber(text)) {
                    differences.add(text + (number ? " is a number to H2" : " is no number to H2"));
                }
            }
        }
        assertEquals(List.of(), differences.subList(0, Math.min(30, differences.size())));
    }
}
