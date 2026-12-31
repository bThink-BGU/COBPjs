package il.ac.bgu.cs.bp.bpjs.context;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A private H2 in-memory database: the working copy of a {@link ContextImage}.
 * <p>
 * Which tables changed is read from H2's per-table modification counter, so changes made by
 * cascades and other indirect means are seen too. A counter also moves on rollback and on failed
 * statements, so a table may be reported dirty although its content did not change.
 * <p>
 * Every table must have a primary key. Identity columns and sequences are rejected: their counters
 * are not part of an image, so ids must be supplied by the program.
 */
final class ContextDatabase implements AutoCloseable {

    private static final String SCHEMA = "PUBLIC";

    private final Connection connection;
    /** The counters, by table name in lower case, as of the last drain or load. */
    private Map<String, Long> baseline = Collections.emptyMap();
    /** Tables found changed before a commit and not yet drained. */
    private final Set<String> pending = new LinkedHashSet<>();
    private boolean closed;

    ContextDatabase() {
        String url = "jdbc:h2:mem:cobp_" + UUID.randomUUID().toString().replace("-", "")
                + ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        try {
            connection = DriverManager.getConnection(url);
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot open the context database: " + e.getMessage(), e);
        }
    }

    /**
     * Runs one or more statements.
     *
     * @throws IllegalArgumentException if a statement fails, or afterwards a table has no primary key
     *                                  or there is an identity column or a sequence.
     */
    void executeDdl(String sql) {
        checkOpen();
        for (String statement : SqlText.splitStatements(sql)) {
            try (Statement s = connection.createStatement()) {
                s.execute(statement);
            } catch (SQLException e) {
                throw failure(statement, e);
            }
        }
        for (String table : namesOfType("BASE TABLE").values()) {
            primaryKey(table);
        }
        rejectGeneratedIds();
    }

    /** The base tables, in lower case. */
    Set<String> tableNames() {
        checkOpen();
        return namesOfType("BASE TABLE").keySet();
    }

    /** The views, in lower case. */
    Set<String> viewNames() {
        checkOpen();
        return namesOfType("VIEW").keySet();
    }

    /** Inserts rows given as column-to-value maps. The table name is matched ignoring case. */
    void insertRows(String table, List<Map<String, Object>> rows) {
        checkOpen();
        String name = actualName(table);
        for (Map<String, Object> row : rows) {
            String values = row.isEmpty() ? " DEFAULT VALUES"
                    : " (" + row.keySet().stream().map(ContextDatabase::quote).collect(Collectors.joining(", "))
                    + ") VALUES (" + placeholders(row.size()) + ")";
            String sql = "INSERT INTO " + quote(name) + values;
            try (PreparedStatement s = connection.prepareStatement(sql)) {
                bind(s, row.values().toArray());
                s.executeUpdate();
            } catch (SQLException e) {
                throw failure(sql, e);
            }
        }
    }

    /** Runs a data changing statement and returns the number of rows it changed. */
    int execute(String oneStatement, ParamSource params) {
        checkOpen();
        try (PreparedStatement s = prepare(oneStatement, params)) {
            s.execute();
            return Math.max(s.getUpdateCount(), 0);
        } catch (SQLException e) {
            throw failure(oneStatement, e);
        }
    }

    /** Runs a query. Without an ORDER BY, the rows are sorted over all their columns. */
    Rows select(String oneStatement, ParamSource params) {
        checkOpen();
        try (PreparedStatement s = prepare(oneStatement, params); ResultSet result = s.executeQuery()) {
            Rows rows = read(result);
            if (SqlText.hasOrderBy(oneStatement)) {
                return rows;
            }
            List<Object[]> sorted = new ArrayList<>(rows.rows());
            sorted.sort(SqlValues.ROW_ORDER);
            return new Rows(rows.columns(), sorted);
        } catch (SQLException e) {
            throw failure(oneStatement, e);
        }
    }

    /** The tables changed since the last drain or load, in lower case. */
    Set<String> drainDirtyTables() {
        checkOpen();
        Map<String, Long> current = counters();
        Set<String> dirty = new LinkedHashSet<>(pending);
        dirty.addAll(changedSinceBaseline(current));
        pending.clear();
        baseline = current;
        return dirty;
    }

    void commit() {
        checkOpen();
        // committing moves the counters of the changed tables again, so take note of them first
        pending.addAll(changedSinceBaseline(counters()));
        try {
            connection.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("Commit failed: " + e.getMessage(), e);
        }
        baseline = counters();
    }

    void rollback() {
        checkOpen();
        try {
            connection.rollback();
        } catch (SQLException e) {
            throw new IllegalStateException("Rollback failed: " + e.getMessage(), e);
        }
    }

    TableImage readTable(String table) {
        checkOpen();
        String name = actualName(table);
        List<String> key = primaryKey(name);
        String sql = "SELECT * FROM " + quote(name);
        try (Statement s = connection.createStatement(); ResultSet result = s.executeQuery(sql)) {
            Rows rows = read(result);
            int[] keyIndices = key.stream().mapToInt(rows.columns()::indexOf).toArray();
            List<Object[]> sorted = new ArrayList<>(rows.rows());
            sorted.sort((a, b) -> SqlValues.ROW_ORDER.compare(pick(a, keyIndices), pick(b, keyIndices)));
            return new TableImage(name, rows.columns(), sorted);
        } catch (SQLException e) {
            throw failure(sql, e);
        }
    }

    ContextImage readAll() {
        checkOpen();
        List<TableImage> tables = new ArrayList<>();
        for (String table : namesOfType("BASE TABLE").values()) {
            tables.add(readTable(table));
        }
        return new ContextImage(tables);
    }

    /**
     * Makes the database content equal to target. Tables whose TableImage is the same object as in
     * loaded, which must describe what the database holds, are skipped. loaded may be null (reload
     * everything). Commits, and leaves nothing dirty. On failure the content is not changed.
     */
    void load(ContextImage target, ContextImage loaded) {
        checkOpen();
        executeInternal("SET REFERENTIAL_INTEGRITY FALSE");
        boolean done = false;
        try {
            for (Map.Entry<String, TableImage> table : target.tables().entrySet()) {
                if (loaded == null || loaded.tables().get(table.getKey()) != table.getValue()) {
                    reload(table.getValue());
                }
            }
            commit();
            done = true;
        } finally {
            // must precede switching integrity checks back on, which commits
            if (!done) {
                rollback();
            }
            executeInternal("SET REFERENTIAL_INTEGRITY TRUE");
        }
        baseline = counters();
        pending.clear();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot close the context database: " + e.getMessage(), e);
        }
    }

    private void reload(TableImage table) {
        String name = actualName(table.name());
        // computed columns cannot be assigned; H2 computes them again
        Set<String> computed = new LinkedHashSet<>(strings(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
                        + " AND IS_GENERATED = 'ALWAYS'", SCHEMA, name));
        int[] assigned = IntStream.range(0, table.columns().size())
                .filter(i -> !computed.contains(table.columns().get(i))).toArray();
        String columns = Arrays.stream(assigned)
                .mapToObj(i -> quote(table.columns().get(i))).collect(Collectors.joining(", "));
        executeInternal("DELETE FROM " + quote(name));
        String sql = "INSERT INTO " + quote(name) + " (" + columns + ") VALUES ("
                + placeholders(assigned.length) + ")";
        try (PreparedStatement s = connection.prepareStatement(sql)) {
            for (Object[] row : table.rows()) {
                bind(s, pick(row, assigned));
                s.addBatch();
            }
            s.executeBatch();
        } catch (SQLException e) {
            throw failure(sql, e);
        }
    }

    /** Identity columns first: each has a sequence of its own, which would be a less helpful thing to name. */
    private void rejectGeneratedIds() {
        rejectFirst("SELECT TABLE_NAME || '.' || COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND IS_IDENTITY = 'YES'"
                        + " ORDER BY TABLE_NAME, ORDINAL_POSITION",
                "Column '%s' is an identity (auto-increment) column.");
        rejectFirst("SELECT SEQUENCE_NAME FROM INFORMATION_SCHEMA.SEQUENCES ORDER BY SEQUENCE_NAME",
                "'%s' is a sequence.");
    }

    private void rejectFirst(String sql, String message) {
        List<String> found = strings(sql);
        if (!found.isEmpty()) {
            throw new IllegalArgumentException(String.format(message, found.get(0))
                    + " Sequences and identity columns are not supported; ids must be supplied by the program.");
        }
    }

    private Set<String> changedSinceBaseline(Map<String, Long> current) {
        return current.keySet().stream()
                .filter(table -> !Objects.equals(current.get(table), baseline.get(table)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Map<String, Long> counters() {
        String sql = "SELECT TABLE_NAME, LAST_MODIFICATION FROM INFORMATION_SCHEMA.TABLES"
                + " WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME";
        try (Statement s = connection.createStatement(); ResultSet result = s.executeQuery(sql)) {
            Map<String, Long> counters = new LinkedHashMap<>();
            while (result.next()) {
                counters.put(result.getString(1).toLowerCase(Locale.ROOT), result.getLong(2));
            }
            return counters;
        } catch (SQLException e) {
            throw failure(sql, e);
        }
    }

    /** The names as declared, by name in lower case. */
    private SortedMap<String, String> namesOfType(String type) {
        SortedMap<String, String> names = new TreeMap<>();
        strings("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = ?",
                SCHEMA, type).forEach(name -> names.put(name.toLowerCase(Locale.ROOT), name));
        return names;
    }

    private String actualName(String table) {
        String name = namesOfType("BASE TABLE").get(table.toLowerCase(Locale.ROOT));
        if (name == null) {
            throw new IllegalArgumentException("There is no table '" + table + "'");
        }
        return name;
    }

    /** The primary key columns of the table, in key order. */
    private List<String> primaryKey(String table) {
        SortedMap<Short, String> columns = new TreeMap<>();
        try (ResultSet result = connection.getMetaData().getPrimaryKeys(null, SCHEMA, table)) {
            while (result.next()) {
                columns.put(result.getShort("KEY_SEQ"), result.getString("COLUMN_NAME"));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read the primary key of '" + table + "': " + e.getMessage(), e);
        }
        if (columns.isEmpty()) {
            throw new IllegalArgumentException(
                    "Table '" + table + "' has no primary key. Every context table needs one.");
        }
        return new ArrayList<>(columns.values());
    }

    private List<String> strings(String sql, Object... params) {
        try (PreparedStatement s = connection.prepareStatement(sql)) {
            bind(s, params);
            try (ResultSet result = s.executeQuery()) {
                List<String> values = new ArrayList<>();
                while (result.next()) {
                    values.add(result.getString(1));
                }
                return values;
            }
        } catch (SQLException e) {
            throw failure(sql, e);
        }
    }

    private void executeInternal(String sql) {
        try (Statement s = connection.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            throw failure(sql, e);
        }
    }

    private PreparedStatement prepare(String statement, ParamSource params) throws SQLException {
        NamedParams parsed = NamedParams.parse(statement);
        Object[] values = parsed.paths().stream().map(params::resolve).toArray();
        PreparedStatement prepared = connection.prepareStatement(parsed.jdbcSql());
        try {
            bind(prepared, values);
        } catch (SQLException e) {
            prepared.close();
            throw e;
        }
        return prepared;
    }

    private static void bind(PreparedStatement statement, Object[] values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);
        }
    }

    private static Rows read(ResultSet result) throws SQLException {
        ResultSetMetaData metaData = result.getMetaData();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
            columns.add(metaData.getColumnLabel(i));
        }
        List<Object[]> rows = new ArrayList<>();
        while (result.next()) {
            Object[] row = new Object[columns.size()];
            for (int i = 0; i < row.length; i++) {
                try {
                    row[i] = SqlValues.canonical(result.getObject(i + 1));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Column '" + columns.get(i) + "' has the unsupported type "
                            + metaData.getColumnTypeName(i + 1) + ". " + e.getMessage(), e);
                }
            }
            rows.add(row);
        }
        return new Rows(columns, rows);
    }

    private static Object[] pick(Object[] row, int[] indices) {
        Object[] picked = new Object[indices.length];
        for (int i = 0; i < indices.length; i++) {
            picked[i] = row[indices[i]];
        }
        return picked;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private static IllegalArgumentException failure(String sql, SQLException e) {
        return new IllegalArgumentException("SQL failed: " + sql + " -- " + e.getMessage(), e);
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The context database is closed");
        }
    }
}
