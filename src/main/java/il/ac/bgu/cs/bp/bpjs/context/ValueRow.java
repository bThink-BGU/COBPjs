package il.ac.bgu.cs.bp.bpjs.context;

import org.mozilla.javascript.Scriptable;

import java.util.Arrays;
import java.util.StringJoiner;

/** A row holding the values it was read with. */
final class ValueRow extends ContextRow {

    private static final long serialVersionUID = 1L;

    private final String[] columns;
    private final Object[] values;

    ValueRow(String[] columns, Object[] canonicalValues) {
        this.columns = columns.clone();
        this.values = canonicalValues.clone();
    }

    @Override
    public Object get(String name, Scriptable start) {
        int column = Arrays.asList(columns).indexOf(name);
        return column < 0 ? NOT_FOUND : SqlValues.toJs(values[column]);
    }

    @Override
    public boolean has(String name, Scriptable start) {
        return Arrays.asList(columns).contains(name);
    }

    @Override
    public Object[] getIds() {
        return Arrays.copyOf(columns, columns.length, Object[].class);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof ValueRow
                && Arrays.equals(columns, ((ValueRow) other).columns)
                && Arrays.equals(values, ((ValueRow) other).values);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(columns) + Arrays.hashCode(values);
    }

    @Override
    public String toString() {
        StringJoiner text = new StringJoiner(", ", "{", "}");
        for (int i = 0; i < columns.length; i++) {
            text.add(columns[i] + ": " + SqlValues.toJs(values[i]));
        }
        return text.toString();
    }
}