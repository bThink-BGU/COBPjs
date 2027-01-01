package il.ac.bgu.cs.bp.bpjs.context;

import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.Wrapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Comparator;

/**
 * The canonical Java values of the context (null, Boolean, String, Long, Double, BigDecimal),
 * their total order, and their conversion to and from JavaScript values.
 */
final class SqlValues {

    /** Total order: null first, then Boolean, numbers (by numeric value), String. */
    static final Comparator<Object> ORDER = SqlValues::compare;

    /** Lexicographic by {@link #ORDER}. */
    static final Comparator<Object[]> ROW_ORDER = (a, b) -> {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int result = compare(a[i], b[i]);
            if (result != 0) {
                return result;
            }
        }
        return Integer.compare(a.length, b.length);
    };

    private SqlValues() {
    }

    /**
     * The canonical form of a value read through JDBC.
     *
     * @throws IllegalArgumentException if the value's type is not supported.
     */
    static Object canonical(Object jdbcValue) {
        if (jdbcValue == null || jdbcValue instanceof Boolean || jdbcValue instanceof String
                || jdbcValue instanceof Long || jdbcValue instanceof Double) {
            return jdbcValue;
        }
        if (jdbcValue instanceof Integer || jdbcValue instanceof Short || jdbcValue instanceof Byte) {
            return ((Number) jdbcValue).longValue();
        }
        if (jdbcValue instanceof Float) {
            return ((Float) jdbcValue).doubleValue();
        }
        if (jdbcValue instanceof BigDecimal) {
            return ((BigDecimal) jdbcValue).stripTrailingZeros();
        }
        throw new IllegalArgumentException("Unsupported value type: " + jdbcValue.getClass().getName());
    }

    /** A canonical value as Rhino expects it. */
    static Object toJs(Object canonical) {
        if (canonical instanceof Long) {
            long value = (Long) canonical;
            if (value == (int) value) {
                return (int) value;
            }
            return (double) value;
        }
        if (canonical instanceof Number) {
            return ((Number) canonical).doubleValue();
        }
        return canonical;
    }

    /**
     * A Rhino value as a JDBC parameter.
     *
     * @throws IllegalArgumentException if it is undefined or of a type that SQL cannot take.
     */
    static Object fromJs(Object jsValue) {
        // Rhino wraps a Java value that JS code was given, such as an event's name
        if (jsValue instanceof Wrapper) {
            Object java = ((Wrapper) jsValue).unwrap();
            if (isJavaParameter(java)) {
                return fromJs(java);
            }
        }
        if (jsValue == null || jsValue instanceof Boolean) {
            return jsValue;
        }
        if (jsValue instanceof CharSequence || jsValue instanceof Character) {
            return jsValue.toString();
        }
        if (jsValue instanceof Long || jsValue instanceof Integer) {
            return ((Number) jsValue).longValue();
        }
        // a JS BigInt, which a double could not hold exactly
        if (jsValue instanceof BigInteger) {
            return new BigDecimal((BigInteger) jsValue);
        }
        if (jsValue instanceof Number) {
            double value = ((Number) jsValue).doubleValue();
            // NaN and the infinities fail one of the two tests
            if (value == Math.rint(value) && Math.abs(value) < 0x1p63) {
                return (long) value;
            }
            return value;
        }
        if (Undefined.isUndefined(jsValue)) {
            throw new IllegalArgumentException("An undefined value cannot be used in SQL");
        }
        throw new IllegalArgumentException("A value of type " + jsValue.getClass().getName() + " cannot be used in SQL");
    }

    /** The Java types that are parameters like their JS counterparts. */
    private static boolean isJavaParameter(Object value) {
        return value instanceof String || value instanceof Character || value instanceof Boolean
                || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof Float || value instanceof Double;
    }

    private static int compare(Object a, Object b) {
        int result = Integer.compare(rank(a), rank(b));
        if (result != 0 || a == null) {
            return result;
        }
        if (a instanceof Boolean) {
            return Boolean.compare((Boolean) a, (Boolean) b);
        }
        if (a instanceof String) {
            return ((String) a).compareTo((String) b);
        }
        return compareNumbers((Number) a, (Number) b);
    }

    private static int rank(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Boolean) {
            return 1;
        }
        if (value instanceof Number) {
            return 2;
        }
        if (value instanceof String) {
            return 3;
        }
        throw new IllegalArgumentException("Not a canonical value: " + value.getClass().getName());
    }

    private static int compareNumbers(Number a, Number b) {
        if (a instanceof Long && b instanceof Long) {
            return Long.compare(a.longValue(), b.longValue());
        }
        // NaN and the infinities have no BigDecimal form
        if ((a instanceof Double && b instanceof Double)
                || !Double.isFinite(a.doubleValue()) || !Double.isFinite(b.doubleValue())) {
            return Double.compare(a.doubleValue(), b.doubleValue());
        }
        return exact(a).compareTo(exact(b));
    }

    private static BigDecimal exact(Number number) {
        if (number instanceof BigDecimal) {
            return (BigDecimal) number;
        }
        return number instanceof Long ? BigDecimal.valueOf(number.longValue()) : new BigDecimal(number.doubleValue());
    }
}
