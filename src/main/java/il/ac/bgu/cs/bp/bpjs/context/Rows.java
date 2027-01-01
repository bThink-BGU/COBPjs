package il.ac.bgu.cs.bp.bpjs.context;

import java.util.Collections;
import java.util.List;

/**
 * The result of a select: rows of canonical values, and column labels, which are the {@code AS} alias or else
 * the name the column was declared with.
 */
final class Rows {

    private final List<String> columns;
    private final List<Object[]> rows;

    Rows(List<String> columns, List<Object[]> rows) {
        this.columns = Collections.unmodifiableList(columns);
        this.rows = Collections.unmodifiableList(rows);
    }

    List<String> columns() {
        return columns;
    }

    List<Object[]> rows() {
        return rows;
    }
}
