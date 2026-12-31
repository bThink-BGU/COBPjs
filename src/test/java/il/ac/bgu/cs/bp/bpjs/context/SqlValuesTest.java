package il.ac.bgu.cs.bp.bpjs.context;

import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Undefined;

import java.math.BigDecimal;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class SqlValuesTest {

    @Test
    void jdbcValuesBecomeCanonical() {
        assertEquals(3L, SqlValues.canonical(Integer.valueOf(3)));
        assertEquals(3L, SqlValues.canonical((short) 3));
        assertEquals(1.5, SqlValues.canonical(1.5f));
        assertEquals(new BigDecimal("1.5"), SqlValues.canonical(new BigDecimal("1.50")));
        assertEquals("a", SqlValues.canonical("a"));
        assertEquals(true, SqlValues.canonical(true));
        assertNull(SqlValues.canonical(null));
    }

    @Test
    void unsupportedTypeIsNamed() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> SqlValues.canonical(new java.sql.Date(0)));
        assertTrue(e.getMessage().contains("java.sql.Date"), e.getMessage());
    }

    @Test
    void canonicalValuesBecomeJsValues() {
        assertEquals(Integer.valueOf(3), SqlValues.toJs(3L));
        assertEquals(Double.valueOf(5e12), SqlValues.toJs(5_000_000_000_000L));
        assertEquals(Double.valueOf(1.5), SqlValues.toJs(new BigDecimal("1.5")));
        assertEquals("a", SqlValues.toJs("a"));
        assertNull(SqlValues.toJs(null));
    }

    @Test
    void jsValuesBecomeParameters() {
        assertEquals(3L, SqlValues.fromJs(Double.valueOf(3.0)));
        assertEquals(3L, SqlValues.fromJs(Integer.valueOf(3)));
        assertEquals(2.5, SqlValues.fromJs(Double.valueOf(2.5)));
        assertEquals("ab", SqlValues.fromJs(new StringBuilder("ab")));
        assertEquals(false, SqlValues.fromJs(false));
        assertEquals(Double.valueOf(1e30), SqlValues.fromJs(1e30));
        assertNull(SqlValues.fromJs(null));
        assertThrows(IllegalArgumentException.class, () -> SqlValues.fromJs(Undefined.instance));
        assertThrows(IllegalArgumentException.class, () -> SqlValues.fromJs(new Object()));
    }

    @Test
    void valuesHaveATotalOrder() {
        assertTrue(SqlValues.ORDER.compare(null, false) < 0);
        assertTrue(SqlValues.ORDER.compare(true, 0L) < 0);
        assertTrue(SqlValues.ORDER.compare(2L, 2.5) < 0);
        assertTrue(SqlValues.ORDER.compare(new BigDecimal("2.5"), 3L) < 0);
        assertTrue(SqlValues.ORDER.compare(10L, "1") < 0);
        assertTrue(SqlValues.ORDER.compare(1.0, Double.NaN) < 0);
        assertEquals(0, SqlValues.ORDER.compare(null, null));
    }

    @Test
    void rowsAreOrderedLexicographically() {
        Object[][] rows = {{2L, "a"}, {1L, "b"}, {1L, "a"}};
        Arrays.sort(rows, SqlValues.ROW_ORDER);
        assertArrayEquals(new Object[][]{{1L, "a"}, {1L, "b"}, {2L, "a"}}, rows);
    }
}
