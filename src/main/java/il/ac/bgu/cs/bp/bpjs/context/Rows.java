package il.ac.bgu.cs.bp.bpjs.context;

import java.util.Collections;
import java.util.List;

/** The result of a select: column labels as written in the SQL, and rows of canonical values. */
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
