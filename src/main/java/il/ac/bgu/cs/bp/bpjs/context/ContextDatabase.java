package il.ac.bgu.cs.bp.bpjs.context;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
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
 * <p>
 * So that equal images give equal query answers whatever their history (tied rows and LIMIT follow
 * the storage order), after {@link #load} and {@link #readTable} every table is stored in its
 * canonical order: {@link SqlValues#ROW_ORDER} over the primary key columns. For the same reason
 * H2's automatic statistics and its reuse of query plans are switched off.
 */
final class ContextDatabase implements AutoCloseable {

    private static final String SCHEMA = "PUBLIC";
    private static final String SUPPLY_IDS =
            " Sequences and identity columns are not supported; ids must be supplied by the program.";

    /** Where a column of a query's result comes from. */
    static final class ResultColumn {
        final String label;
        /** The base table, in lower case; null if the column is not taken directly from one. */
        final String table;
        /** The column's name in that table; meaningless if there is no table. */
        final String column;

        private ResultColumn(String label, String table, String column) {
            this.label = label;
            this.table = table;
            this.column = column;
        }
    }

    /** What the catalog says about a table. */
    private static final class Table {
        final String name;
        final List<String> primaryKey;
        /** Columns that H2 computes, which cannot be assigned. */
        final Set<String> computed;

        Table(String name, List<String> primaryKey, Set<String> computed) {
            this.name = name;
            this.primaryKey = primaryKey;
            this.computed = computed;
        }
    }

    private final Connection connection;
    /** The counters, by table name in lower case, as of the last drain or load. */
    private Map<String, Long> baseline = Collections.emptyMap();
    /** Tables found changed before a commit and not yet drained. */
    private final Set<String> pending = new LinkedHashSet<>();
    /** By table name in lower case; null until read, and again after DDL. */
    private Map<String, Table> catalog;
    private boolean closed;
    /** The statements of the last {@link #executeDdl} that ran to their end. */
    private int ddlStatementsRun;

    ContextDatabase() {
        String url = "jdbc:h2:mem:cobp_" + UUID.randomUUID().toString().replace("-", "")
                + ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE"
                + ";ANALYZE_AUTO=0;QUERY_CACHE_SIZE=0";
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
     *                                  or there is an identity column, a sequence, an invisible column,
     *                                  a trigger, a synonym or a user-defined function, or anything else
     *                                  that is not an ordinary table or a view in the schema PUBLIC.
     */
    void executeDdl(String sql) {
        checkOpen();
        catalog = null;
        ddlStatementsRun = 0;
        try {
            for (String statement : SqlText.splitStatements(sql)) {
                try (Statement s = connection.createStatement()) {
                    s.execute(statement);
                    ddlStatementsRun++;
                } catch (SQLException e) {
                    throw failure(statement, e);
                }
            }
        } finally {
            disableAutoCommit(); // a statement can switch it on
        }
        rejectUnseenTables();
        catalog(); // rejects a table without a primary key
        rejectGeneratedIds();
        rejectHiddenBehaviour();
        rejectIndirectReads();
    }

    int ddlStatementsRun() {
        return ddlStatementsRun;
    }

    /** The statements that would define the tables, views and so on as they are now, without their rows. */
    String definitionScript() {
        checkOpen();
        return String.join("\n", strings("SCRIPT NODATA"));
    }

    /**
     * The columns of the query's result. Columns of views, subqueries and common table expressions
     * have no source table, with one exception: H2 reports a subquery or common table expression that goes
     * by the name of a base table, as in {@code FROM (SELECT ...) AS room}, as that table.
     */
    List<ResultColumn> describe(String selectSql) {
        checkOpen();
        try (PreparedStatement s = connection.prepareStatement(NamedParams.parse(selectSql).jdbcSql())) {
            ResultSetMetaData metaData = s.getMetaData();
            List<ResultColumn> columns = new ArrayList<>();
            for (int i = 1; i <= metaData.getColumnCount(); i++) {
                String table = metaData.getTableName(i).toLowerCase(Locale.ROOT);
                boolean base = SCHEMA.equalsIgnoreCase(metaData.getSchemaName(i)) && catalog().containsKey(table);
                columns.add(new ResultColumn(metaData.getColumnLabel(i), base ? table : null,
                        metaData.getColumnName(i)));
            }
            return columns;
        } catch (SQLException e) {
            throw failure(selectSql, e);
        }
    }

    /** The primary key columns of the table, in key order. The table name is matched ignoring case. */
    List<String> primaryKey(String table) {
        checkOpen();
        return Collections.unmodifiableList(table(table).primaryKey);
    }

    /** The base tables, in lower case. */
    Set<String> tableNames() {
        checkOpen();
        return Collections.unmodifiableSet(catalog().keySet());
    }

    /** The views, in lower case. */
    Set<String> viewNames() {
        checkOpen();
        return namesOfType("VIEW").keySet();
    }

    /** Inserts rows given as column-to-value maps. The table name is matched ignoring case. */
    void insertRows(String table, List<Map<String, Object>> rows) {
        checkOpen();
        String name = table(table).name;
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

    /**
     * A point of the running transaction that {@link #rollbackTo} can return to. A savepoint of the same name
     * is replaced. Callers reuse names, since H2's rollback to a savepoint takes time for every one it holds.
     */
    Savepoint savepoint(String name) {
        checkOpen();
        try {
            return connection.setSavepoint(name);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot set a savepoint: " + e.getMessage(), e);
        }
    }

    /** Undoes what was done since the savepoint; the rest of the transaction stays. */
    void rollbackTo(Savepoint savepoint) {
        checkOpen();
        try {
            connection.rollback(savepoint);
        } catch (SQLException e) {
            throw new IllegalStateException("Rollback failed: " + e.getMessage(), e);
        }
    }

    void rollback() {
        checkOpen();
        try {
            connection.rollback();
        } catch (SQLException e) {
            throw new IllegalStateException("Rollback failed: " + e.getMessage(), e);
        }
    }

    /**
     * Reads a table. Call after {@link #commit()}: if the table is not stored in canonical order, it
     * is rewritten in that order, and the rewrite commits. The rewrite does not make anything dirty.
     */
    TableImage readTable(String table) {
        checkOpen();
        Table info = table(table);
        String sql = "SELECT _ROWID_, * FROM " + quote(info.name);
        Rows rows;
        try (Statement s = connection.createStatement(); ResultSet result = s.executeQuery(sql)) {
            rows = read(result);
        } catch (SQLException e) {
            throw failure(sql, e);
        }
        // the first column is the row id, which tells the storage order
        int[] key = info.primaryKey.stream().mapToInt(rows.columns()::indexOf).toArray();
        int[] values = IntStream.range(1, rows.columns().size()).toArray();
        List<Object[]> sorted = new ArrayList<>(rows.rows());
        sorted.sort((a, b) -> SqlValues.ROW_ORDER.compare(pick(a, key), pick(b, key)));
        TableImage image = new TableImage(info.name, rows.columns().subList(1, rows.columns().size()),
                sorted.stream().map(row -> pick(row, values)).collect(Collectors.toList()));
        if (!IntStream.range(1, sorted.size()).allMatch(i -> (Long) sorted.get(i - 1)[0] < (Long) sorted.get(i)[0])) {
            // take note of what is already dirty: the new counters become the baseline
            pending.addAll(changedSinceBaseline(counters()));
            write(List.of(image));
            baseline = counters();
        }
        return image;
    }

    /** Reads all tables, as {@link #readTable} does. */
    ContextImage readAll() {
        checkOpen();
        List<TableImage> tables = new ArrayList<>();
        for (Table table : catalog().values()) {
            tables.add(readTable(table.name));
        }
        return new ContextImage(tables);
    }

    /**
     * Makes the database content equal to target. Tables whose TableImage is the same object as in
     * loaded, which must describe what the database holds, are skipped. loaded may be null (reload
     * everything). Commits, and leaves nothing dirty. The caller's pending changes are committed even if the
     * load fails; on failure the content is otherwise not changed.
     */
    void load(ContextImage target, ContextImage loaded) {
        checkOpen();
        write(target.tables().entrySet().stream()
                .filter(table -> loaded == null || loaded.tables().get(table.getKey()) != table.getValue())
                .map(Map.Entry::getValue)
                .collect(Collectors.toList()));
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

    /**
     * Replaces the content of the tables, without integrity checks and cascades, and commits.
     * On failure the content is not changed.
     */
    private void write(List<TableImage> tables) {
        executeInternal("SET REFERENTIAL_INTEGRITY FALSE");
        boolean done = false;
        try {
            tables.forEach(this::reload);
            connection.commit();
            done = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Commit failed: " + e.getMessage(), e);
        } finally {
            // must precede switching integrity checks back on, which commits
            if (!done) {
                rollback();
            }
            executeInternal("SET REFERENTIAL_INTEGRITY TRUE");
        }
    }

    /** Deletes the table's rows and inserts the image's, in their order. */
    private void reload(TableImage table) {
        Table info = table(table.name());
        String name = info.name;
        int[] assigned = IntStream.range(0, table.columns().size())
                .filter(i -> !info.computed.contains(table.columns().get(i))).toArray();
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

    private void disableAutoCommit() {
        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot switch auto-commit off: " + e.getMessage(), e);
        }
    }

    /**
     * Images hold only the ordinary tables of PUBLIC, so changes to any other table would not be part of
     * the state. H2 calls a linked table a base table; only its storage type tells it apart.
     */
    private void rejectUnseenTables() {
        rejectFirst("SELECT TABLE_SCHEMA || '.' || TABLE_NAME FROM INFORMATION_SCHEMA.TABLES"
                        + " WHERE TABLE_SCHEMA <> 'INFORMATION_SCHEMA' AND NOT (TABLE_SCHEMA = '" + SCHEMA + "'"
                        + " AND (TABLE_TYPE = 'VIEW' OR TABLE_TYPE = 'BASE TABLE' AND STORAGE_TYPE <> 'TABLE LINK'))"
                        + " ORDER BY TABLE_SCHEMA, TABLE_NAME",
                "'%s' is not supported. Only ordinary tables and views in the schema PUBLIC are; temporary"
                        + " tables, linked tables and other schemas are not.");
    }

    /** Identity columns first: each has a sequence of its own, which would be a less helpful thing to name. */
    private void rejectGeneratedIds() {
        rejectFirst("SELECT TABLE_NAME || '.' || COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND IS_IDENTITY = 'YES'"
                        + " ORDER BY TABLE_NAME, ORDINAL_POSITION",
                "Column '%s' is an identity (auto-increment) column." + SUPPLY_IDS);
        rejectFirst("SELECT SEQUENCE_NAME FROM INFORMATION_SCHEMA.SEQUENCES ORDER BY SEQUENCE_NAME",
                "'%s' is a sequence." + SUPPLY_IDS);
    }

    /** Rewriting a table would lose the values of invisible columns and fire triggers. */
    private void rejectHiddenBehaviour() {
        rejectFirst("SELECT TABLE_NAME || '.' || COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND IS_VISIBLE = FALSE"
                        + " ORDER BY TABLE_NAME, ORDINAL_POSITION",
                "Column '%s' is INVISIBLE. Invisible columns are not supported.");
        rejectFirst("SELECT TRIGGER_NAME FROM INFORMATION_SCHEMA.TRIGGERS ORDER BY TRIGGER_NAME",
                "'%s' is a trigger. Triggers are not supported.");
    }

    /** A query must name every table it reads, or its cached results would not be known to be outdated. */
    private void rejectIndirectReads() {
        rejectFirst("SELECT SYNONYM_NAME FROM INFORMATION_SCHEMA.SYNONYMS ORDER BY SYNONYM_NAME",
                "'%s' is a synonym. Synonyms are not supported; use the table's own name.");
        // lists only what the schema defined, not the built-in functions
        rejectFirst("SELECT ROUTINE_NAME FROM INFORMATION_SCHEMA.ROUTINES ORDER BY ROUTINE_NAME",
                "'%s' is a user-defined function. User-defined functions and aggregates are not supported.");
    }

    private void rejectFirst(String sql, String message) {
        List<String> found = strings(sql);
        if (!found.isEmpty()) {
            throw new IllegalArgumentException(String.format(message, found.get(0)));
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

    private Map<String, Table> catalog() {
        if (catalog == null) {
            Map<String, Table> tables = new LinkedHashMap<>();
            namesOfType("BASE TABLE").forEach((key, name) -> tables.put(key, new Table(name, readPrimaryKey(name),
                    new LinkedHashSet<>(strings("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                            + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND IS_GENERATED = 'ALWAYS'", SCHEMA, name)))));
            catalog = tables;
        }
        return catalog;
    }

    /** The table of that name, ignoring case. */
    private Table table(String name) {
        Table table = catalog().get(name.toLowerCase(Locale.ROOT));
        if (table == null) {
            throw new IllegalArgumentException("There is no table '" + name + "'");
        }
        return table;
    }

    private List<String> readPrimaryKey(String table) {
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
