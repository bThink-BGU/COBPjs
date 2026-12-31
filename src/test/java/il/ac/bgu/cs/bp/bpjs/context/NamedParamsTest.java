package il.ac.bgu.cs.bp.bpjs.context;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NamedParamsTest {

    @Test
    void replacesParametersAndListsPathsInOrder() {
        NamedParams p = NamedParams.parse("UPDATE piece SET cell = :dst WHERE cell = :src AND r = :from.row");
        assertEquals("UPDATE piece SET cell = ? WHERE cell = ? AND r = ?", p.jdbcSql());
        assertEquals(List.of("dst", "src", "from.row"), p.paths());
    }

    @Test
    void leavesColonsThatAreNotParameters() {
        NamedParams q = NamedParams.parse("SELECT ':x', a::VARCHAR, \"b:c\" FROM t -- :y\n WHERE t = '10:30' AND k = :k /* :z */");
        assertEquals(List.of("k"), q.paths());
        assertEquals("SELECT ':x', a::VARCHAR, \"b:c\" FROM t -- :y\n WHERE t = '10:30' AND k = ? /* :z */", q.jdbcSql());
    }

    @Test
    void repeatsARepeatedParameter() {
        assertEquals(List.of("a", "a"), NamedParams.parse("x = :a OR y = :a").paths());
    }

    @Test
    void handlesParameterBoundaries() {
        NamedParams p = NamedParams.parse("f(:_a1, :b.c_2.d) + :e. + : 1 + :2 + 'it''s :no' :");
        assertEquals("f(?, ?) + ?. + : 1 + :2 + 'it''s :no' :", p.jdbcSql());
        assertEquals(List.of("_a1", "b.c_2.d", "e"), p.paths());
    }

    @Test
    void leavesColonsInDoubleSlashComments() {
        assertLeavesAlone("SELECT 1 // :x\n FROM t");
    }

    @Test
    void leavesColonsInDollarQuotedStrings() {
        assertLeavesAlone("SELECT $$at :x$$ FROM t");
    }

    @Test
    void leavesColonsInNestedBlockComments() {
        assertLeavesAlone("SELECT 1 /* a /* b */ :x */ FROM t");
    }

    @Test
    void leavesColonsInQuotedIdentifiersWithDoubledQuotes() {
        assertLeavesAlone("SELECT \"a\"\":x\" FROM t");
    }

    private static void assertLeavesAlone(String sql) {
        NamedParams p = NamedParams.parse(sql);
        assertEquals(List.of(), p.paths());
        assertEquals(sql, p.jdbcSql());
    }}
