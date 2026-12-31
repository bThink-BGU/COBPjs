package il.ac.bgu.cs.bp.bpjs.context;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** The immutable content of one table. Two images with the same content are equal. */
final class TableImage implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String name;
    private final ArrayList<String> columns;
    private final ArrayList<Object[]> rows;
    private transient int hash;

    TableImage(String name, List<String> columns, List<Object[]> rowsInCanonicalOrder) {
        this.name = name;
        this.columns = new ArrayList<>(columns);
        this.rows = new ArrayList<>(rowsInCanonicalOrder.size());
        rowsInCanonicalOrder.forEach(row -> this.rows.add(row.clone()));
    }

    String name() {
        return name;
    }

    List<String> columns() {
        return Collections.unmodifiableList(columns);
    }

    /** The rows themselves must not be changed either. */
    List<Object[]> rows() {
        return Collections.unmodifiableList(rows);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TableImage)) {
            return false;
        }
        TableImage that = (TableImage) other;
        if (hashCode() != that.hashCode() || !name.equals(that.name) || !columns.equals(that.columns)
                || rows.size() != that.rows.size()) {
            return false;
        }
        for (int i = 0; i < rows.size(); i++) {
            if (!Arrays.equals(rows.get(i), that.rows.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        if (hash == 0) {
            int result = Objects.hash(name, columns);
            for (Object[] row : rows) {
                result = 31 * result + Arrays.hashCode(row);
            }
            hash = result;
        }
        return hash;
    }

    @Override
    public String toString() {
        return name + columns + " (" + rows.size() + " rows)";
    }
}
