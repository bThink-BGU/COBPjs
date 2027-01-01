package il.ac.bgu.cs.bp.bpjs.context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.stream.Collectors;

/** The immutable result of a defined query: its rows, in the query's order and by their identities. */
final class QueryResult {

    private final List<String> columns;
    private final List<String> keyColumns;
    private final List<Object[]> inQueryOrder;
    /** Ordered by {@link SqlValues#ROW_ORDER} over the identity. */
    private final NavigableMap<List<Object>, Object[]> rows;

    QueryResult(List<String> columns, List<String> keyColumns, List<Object[]> inQueryOrder,
            NavigableMap<List<Object>, Object[]> rows) {
        this.columns = Collections.unmodifiableList(columns);
        this.keyColumns = Collections.unmodifiableList(keyColumns);
        this.inQueryOrder = inQueryOrder;
        this.rows = rows;
    }

    /** The rows as a read of the query gives them: by its ORDER BY, or else by all their columns. */
    List<Object[]> rowsInQueryOrder() {
        return inQueryOrder.stream().map(Object[]::clone).collect(Collectors.toList());
    }

    List<String> columns() {
        return columns;
    }

    /** The labels of the columns that make up a row's identity. */
    List<String> keyColumns() {
        return keyColumns;
    }

    /** Sorted with {@link SqlValues#ROW_ORDER}. */
    List<List<Object>> identities() {
        return Collections.unmodifiableList(new ArrayList<>(rows.keySet()));
    }

    boolean contains(List<Object> identity) {
        return rows.containsKey(identity);
    }

    /** The values of the row with that identity, or null if there is none. */
    Object[] row(List<Object> identity) {
        Object[] row = rows.get(identity);
        return row == null ? null : row.clone();
    }
}
