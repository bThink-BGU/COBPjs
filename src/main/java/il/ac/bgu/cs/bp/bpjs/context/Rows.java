package il.ac.bgu.cs.bp.bpjs.context;

import java.util.Collections;
import java.util.List;

/**
 * The result of a select: rows of canonical values, and column labels. A label is the {@code AS} alias; without
 * one it is the declared name of a table's column, or H2's text of a computed value, such as {@code COUNT(*)}.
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
