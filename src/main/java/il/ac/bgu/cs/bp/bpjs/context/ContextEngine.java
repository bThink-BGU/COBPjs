package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;

import java.lang.ref.WeakReference;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The logic of the context layer: it holds the definitions, applies effects to context images, evaluates
 * queries on them, and tells which query results an effect added or removed. Definitions are accepted until
 * {@link #start()}. The database is a working copy, loaded with whatever image is needed; all methods are
 * thread safe.
 */
public final class ContextEngine implements AutoCloseable {

    private static final Set<String> READ_KEYWORDS = Set.of("SELECT", "WITH", "VALUES", "TABLE");
    private static final Set<String> CHANGE_KEYWORDS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE");
    private static final Set<String> SCHEMA_KEYWORDS = Set.of("CREATE", "ALTER");

    /** A contextual b-thread definition. */
    static final class CbtDef {
        final String name;
        final String query;
        final boolean endWithContext;

        private CbtDef(String name, String query, boolean endWithContext) {
            this.name = name;
            this.query = query;
            this.endWithContext = endWithContext;
        }
    }

    /** The identities that appeared in and disappeared from a query's result, sorted. */
    static final class QueryChange {
        final String query;
        final List<List<Object>> added;
        final List<List<Object>> removed;

        private QueryChange(String query, List<List<Object>> added, List<List<Object>> removed) {
            this.query = query;
            this.added = added;
            this.removed = removed;
        }
    }

    /** The body of an effect that is a JS function. */
    @FunctionalInterface
    interface EffectBody {
        void run(EffectSession session);
    }

    /** The database access of a running effect; valid only while the effect runs. */
    interface EffectSession {
        Rows query(String sql, ParamSource params);

        /** Makes a call of the effect; if it throws, what it changed is undone. */
        <T> T atomically(Supplier<T> call);

        /** The results of a named query, which must tell its rows apart. */
        Rows named(String queryName);

        int exec(String sql, ParamSource params);
    }

    /** A named query definition. */
    private static final class QueryDef {
        final String name;
        final String sql;
        /** The base tables the query reads, in lower case. Set at start. */
        Set<String> tables;
        /** The positions of the identity columns in the result. Set at start. */
        int[] key;

        QueryDef(String name, String sql) {
            this.name = name;
            this.sql = sql;
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    /** Tells this engine's image ids apart from those of other engines, also of other JVMs. */
    private final UUID identity = UUID.randomUUID();
    /** Replaced by a fresh database when a failed schema definition has to be undone. */
    private ContextDatabase db = new ContextDatabase();
    /** The successful definitions that changed the database, in order, which can be made again on a fresh one. */
    private final List<Consumer<ContextDatabase>> changes = new ArrayList<>();
    private final Map<String, QueryDef> queries = new LinkedHashMap<>();
    /** By event name; the value is null for an effect that is a JS function. */
    private final Map<String, String> effects = new HashMap<>();
    private final Map<String, CbtDef> cbts = new LinkedHashMap<>();
    /**
     * The canonical instance of each distinct image content, held only as long as something else holds it.
     * The values are weak references too, as a strong one would keep its key.
     */
    private final Map<ContextImage, WeakReference<ContextImage>> canonicals = new WeakHashMap<>();
    /** The images an id was handed out for, which are kept; an image's id is its position. */
    private final List<ContextImage> images = new ArrayList<>();
    private final Map<ContextImage, Long> ids = new HashMap<>();
    private int rebuilds;
    /** Set when a failed definition could not be undone, so the context cannot start; null if all were. */
    private BPjsRuntimeException restoreFailure;
    /** Null until started. */
    private ContextImage initial;
    /** The image the database holds; null if unknown. */
    private ContextImage loaded;
    private boolean effectRunning;
    /** Whether the running effect is SQL statements rather than a JS function. */
    private boolean sqlEffectRunning;
    /** A read that was refused while the running SQL effect was applied; it fails the effect. */
    private BPjsRuntimeException refusedRead;
    private boolean portableSnapshots;
    private boolean closed;

    public ContextEngine() {
    }

    // --- definitions

    /** Runs CREATE and ALTER statements that define tables, indexes and views. */
    public void schema(String sql) {
        define("ctx.schema", () -> {
            require(sql, "ctx.schema", "sql");
            requireContextStateOnly(sql);
            // thrown only if the database, which may have a better message, accepts the statement
            String refusal = null;
            for (String statement : SqlText.splitStatements(sql)) {
                String keyword = SqlText.firstKeyword(statement);
                if (!SCHEMA_KEYWORDS.contains(keyword)) {
                    throw new BPjsRuntimeException("'" + keyword + "' is not allowed in ctx.schema:"
                            + " only CREATE and ALTER statements define a schema");
                }
                if (!SqlText.isSchemaStatement(statement)) {
                    if (!SqlText.isLeftToTheDatabase(statement)) {
                        throw new BPjsRuntimeException(SqlText.schemaRefusal(statement));
                    }
                    if (refusal == null) {
                        refusal = SqlText.schemaRefusal(statement);
                    }
                }
            }
            String before = db.definitionScript();
            boolean done = false;
            try {
                db.executeDdl(sql);
                if (refusal != null) {
                    throw new BPjsRuntimeException(refusal);
                }
                db.commit();
                done = true;
            } finally {
                // H2 commits schema statements at once, so a rollback cannot undo them. The script is compared
                // too, since H2 can do a part of a statement that fails.
                if (!done && (db.ddlStatementsRun() > 0 || !db.definitionScript().equals(before))) {
                    rebuild();
                }
            }
            changes.add(database -> database.executeDdl(sql));
        });
    }

    public void populate(String table, List<Map<String, Object>> rows) {
        define("populate('" + table + "')", () -> {
            require(table, "populate", "table");
            require(rows, "populate", "rows");
            // a row may be converted as it is read, so each is read once
            List<Map<String, Object>> read = new ArrayList<>(rows);
            read.forEach(row -> require(row, "populate", "row"));
            db.insertRows(table, read);
            List<Map<String, Object>> inserted = read.stream()
                    .<Map<String, Object>>map(LinkedHashMap::new).collect(Collectors.toList());
            changes.add(database -> database.insertRows(table, inserted));
        });
    }

    public void exec(String sql, ParamSource params) {
        define("ctx.exec", () -> {
            require(sql, "ctx.exec", "sql");
            require(params, "ctx.exec", "params");
            List<String> statements = changeStatements(sql);
            // read first: reading runs code of the program, whose own definitions would commit part of this one
            ParamSource values = readAll(statements, params);
            execute(db, statements, values);
            changes.add(database -> execute(database, statements, values));
        });
    }

    public void defineQuery(String name, String sql) {
        define("ctx.query", () -> {
            require(name, "ctx.query", "name");
            require(sql, "ctx.query", "sql");
            if (queries.containsKey(name)) {
                throw new BPjsRuntimeException("Query '" + name + "' is already defined");
            }
            queries.put(name, new QueryDef(name, readStatement("Query '" + name + "'", sql)));
        });
    }

    /** The effect of events named eventName: SQL statements, or null for a JS function. */
    public void defineEffect(String eventName, String sqlOrNullForJsFunction) {
        define("ctx.effect", () -> {
            require(eventName, "ctx.effect", "eventName");
            if (effects.containsKey(eventName)) {
                throw new BPjsRuntimeException("An effect for event '" + eventName + "' is already defined");
            }
            if (sqlOrNullForJsFunction != null) {
                requireContextStateOnly(sqlOrNullForJsFunction);
            }
            effects.put(eventName, sqlOrNullForJsFunction);
        });
    }

    public void defineCbt(String name, String queryName, boolean endWithContext) {
        define("ctx.bthread", () -> {
            require(name, "ctx.bthread", "name");
            require(queryName, "ctx.bthread", "queryName");
            if (cbts.containsKey(name)) {
                throw new BPjsRuntimeException("Contextual b-thread '" + name + "' is already defined");
            }
            if (!queries.containsKey(queryName)) {
                throw new BPjsRuntimeException("Contextual b-thread '" + name + "' is bound to query '"
                        + queryName + "', which is not defined");
            }
            cbts.put(name, new CbtDef(name, queryName, endWithContext));
        });
    }

    // --- running

    /**
     * Freezes the definitions and returns the canonical initial image. Idempotent. Fails if a failed definition
     * could not be undone.
     */
    ContextImage start() {
        return locked(() -> {
            if (initial != null) {
                return initial;
            }
            if (restoreFailure != null) {
                throw new BPjsRuntimeException(restoreFailure.getMessage(), restoreFailure.getCause());
            }
            db.commit();
            db.drainDirtyTables();
            ContextImage image = wrapped("Reading the initial context", db::readAll);
            Map<String, QueryResult> results = new HashMap<>();
            for (QueryDef query : queries.values()) {
                prepare(query);
                results.put(query.name, evaluate(query));
            }
            initial = adopt(image);
            initial.cachedResults().putAll(results);
            loaded = initial;
            return initial;
        });
    }

    boolean isStarted() {
        return locked(() -> initial != null);
    }

    boolean hasEffect(String eventName) {
        return locked(() -> effects.containsKey(eventName));
    }

    boolean isQuery(String name) {
        return locked(() -> queries.containsKey(name));
    }

    /** In definition order. */
    Collection<CbtDef> cbts() {
        return locked(() -> Collections.unmodifiableList(new ArrayList<>(cbts.values())));
    }

    Collection<CbtDef> cbtsOf(String queryName) {
        return locked(() -> cbts.values().stream()
                .filter(cbt -> cbt.query.equals(queryName))
                .collect(Collectors.toUnmodifiableList()));
    }

    /**
     * Applies the effect of eventName in one transaction. The statements of a SQL effect get eventData as
     * parameters; a JS function effect runs jsBody. Returns image itself when nothing changed. A failed effect
     * throws, and changes nothing; a failed {@code bp.ASSERT} of an effect that was undone is thrown as it is.
     */
    ContextImage applyEffect(ContextImage image, String eventName, ParamSource eventData, EffectBody jsBody) {
        require(image, "applyEffect", "image");
        require(eventName, "applyEffect", "eventName");
        require(eventData, "applyEffect", "eventData");
        return locked(() -> {
            checkStartedAndIdle();
            if (!effects.containsKey(eventName)) {
                throw new BPjsRuntimeException("There is no effect for event '" + eventName + "'");
            }
            String sql = effects.get(eventName);
            if (sql == null) {
                require(jsBody, "applyEffect", "jsBody");
            }
            // changes() needs the results of the old image, which are cheapest to get while it is loaded
            for (CbtDef cbt : cbts.values()) {
                results(image, cbt.query);
            }
            load(image);
            try {
                runEffect(sql, eventData, jsBody);
                db.commit();
                ContextImage result = readChanges(image);
                loaded = result;
                return result;
            } catch (RuntimeException | Error e) {
                boolean undone = discardEffect(e);
                if (e instanceof Error) {
                    throw (Error) e;
                }
                for (Throwable cause = e; undone && cause != null; cause = cause.getCause()) {
                    if (cause instanceof FailedAssertionException) {
                        throw (FailedAssertionException) cause;
                    }
                }
                throw new BPjsRuntimeException(
                        "Effect of event '" + eventName + "' failed: " + e.getMessage(), e);
            }
        });
    }

    /** Results of a defined query for an image; cached on the image. */
    QueryResult results(ContextImage image, String queryName) {
        require(image, "results", "image");
        require(queryName, "results", "queryName");
        return locked(() -> {
            checkStarted();
            QueryDef query = query(queryName);
            ContextImage canonical = adopt(image);
            QueryResult result = canonical.cachedResults().get(queryName);
            if (result == null) {
                checkStartedAndIdle();
                load(canonical);
                result = evaluate(query);
                canonical.cachedResults().put(queryName, result);
            }
            return result;
        });
    }

    /** Ad-hoc read against an image. Rejects anything that is not a single read statement. */
    Rows select(ContextImage image, String sql, ParamSource params) {
        require(image, "select", "image");
        require(sql, "select", "sql");
        require(params, "select", "params");
        return locked(() -> {
            checkStartedAndIdle();
            String statement = readStatement("The read", sql);
            load(image);
            try {
                return wrapped("The read", () -> db.select(statement, params));
            } finally {
                db.rollback();
            }
        });
    }

    /** One entry for every query that has a contextual b-thread and reads a table that differs. */
    List<QueryChange> changes(ContextImage before, ContextImage after) {
        require(before, "changes", "before");
        require(after, "changes", "after");
        return locked(() -> {
            checkStarted();
            Set<String> changed = before.tablesDifferingFrom(after);
            Set<String> bound = cbts.values().stream().map(cbt -> cbt.query)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            List<QueryChange> changes = new ArrayList<>();
            for (String name : bound) {
                if (Collections.disjoint(queries.get(name).tables, changed)) {
                    continue;
                }
                QueryResult old = results(before, name);
                QueryResult current = results(after, name);
                changes.add(new QueryChange(name, missingFrom(old, current), missingFrom(current, old)));
            }
            return changes;
        });
    }

    // --- registry

    /** The canonical instance equal to image (registering it if new), attached to this engine. */
    ContextImage adopt(ContextImage image) {
        return locked(() -> {
            ContextImage known = canonical(image);
            if (known != null) {
                return known;
            }
            // an image of another engine carries that engine's cached results, so it is copied
            ContextImage canonical = image.engine() == null || image.engine() == this
                    ? image : image.with(List.of());
            canonical.attach(this);
            // an entry whose value was collected may still be there, and put would keep its key
            canonicals.remove(canonical);
            canonicals.put(canonical, new WeakReference<>(canonical));
            return canonical;
        });
    }

    private ContextImage canonical(ContextImage image) {
        WeakReference<ContextImage> reference = canonicals.get(image);
        return reference == null ? null : reference.get();
    }

    /** The number of distinct images the engine holds, weakly or not. */
    int imageCount() {
        return locked(canonicals::size);
    }

    /** The database, for tests of what it holds. */
    ContextDatabase database() {
        return locked(() -> db);
    }

    /** The number of times the database was replaced to undo a schema definition, for tests. */
    int rebuildCount() {
        return locked(() -> rebuilds);
    }

    UUID identity() {
        return identity;
    }

    /** The id of an adopted image, which the engine keeps from now on. */
    long idOf(ContextImage canonicalImage) {
        return locked(() -> {
            Long id = ids.get(canonicalImage);
            if (id == null) {
                ContextImage canonical = canonical(canonicalImage);
                if (canonical == null) {
                    throw new IllegalStateException("The context image is not registered");
                }
                id = (long) images.size();
                ids.put(canonical, id);
                images.add(canonical);
            }
            return id;
        });
    }

    ContextImage byId(long id) {
        return locked(() -> {
            if (id < 0 || id >= images.size()) {
                throw new IllegalStateException("There is no context image with id " + id);
            }
            return images.get((int) id);
        });
    }

    /**
     * Makes serialized snapshots carry the context in full, so that another b-program of the same program can read
     * them. That b-program must be started, with {@code setup().start(...)}, before it continues such a snapshot.
     */
    public void setPortableSnapshots(boolean portable) {
        locked(() -> portableSnapshots = portable);
    }

    public boolean isPortableSnapshots() {
        return locked(() -> portableSnapshots);
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (!closed) {
                closed = true;
                canonicals.clear();
                images.clear();
                ids.clear();
                db.close();
            }
        } finally {
            lock.unlock();
        }
    }

    // --- internals

    private <T> T locked(Supplier<T> action) {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("The context engine is closed");
            }
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private QueryDef query(String name) {
        QueryDef query = queries.get(name);
        if (query == null) {
            throw new BPjsRuntimeException("There is no query '" + name + "'. " + (queries.isEmpty()
                    ? "No query is defined." : "The queries are: " + String.join(", ", queries.keySet())));
        }
        return query;
    }

    private void checkDefining() {
        if (initial != null) {
            throw new IllegalStateException("Context definitions must be called from top-level program code");
        }
    }

    private void checkStarted() {
        if (initial == null) {
            throw new IllegalStateException("The context engine was not started. A b-program that continues a"
                    + " snapshot which another b-program wrote must be started first: setup().start(...)");
        }
    }

    /** Loading another image, or reading, would interfere with the transaction of a running effect. */
    private void checkStartedAndIdle() {
        checkStarted();
        if (sqlEffectRunning) {
            refuseReadInSqlEffect();
        }
        if (effectRunning) {
            throw new BPjsRuntimeException("The engine cannot read the database while an effect runs;"
                    + " use the effect's db object");
        }
    }

    /**
     * Fails a read made by JS code that runs while an SQL effect is applied, such as a getter of the event
     * data, and the effect with it, even if the code catches the error.
     */
    void refuseReadInSqlEffect() {
        locked(() -> {
            refusedRead = new BPjsRuntimeException("The context cannot be read while an SQL effect is applied;"
                    + " use a function effect to read");
            throw refusedRead;
        });
    }

    /** Runs a definition in a transaction of its own. One that throws leaves no trace. */
    private void define(String call, Runnable definition) {
        locked(() -> {
            checkDefining();
            boolean done = false;
            try {
                wrapped(call, () -> {
                    definition.run();
                    db.commit();
                    return null;
                });
                done = true;
            } finally {
                if (!done) {
                    rollBackDefinition(call);
                }
            }
            return null;
        });
    }

    /** Does not throw for a failure to roll back, so that the definition's own error is the one thrown. */
    private void rollBackDefinition(String call) {
        try {
            db.rollback();
        } catch (RuntimeException e) {
            cannotRestore(call, e);
        }
    }

    /** Replaces the database by a fresh one with the successful definitions made again. */
    private void rebuild() {
        ContextDatabase fresh = null;
        boolean done = false;
        try {
            fresh = new ContextDatabase();
            for (Consumer<ContextDatabase> change : changes) {
                change.accept(fresh);
                fresh.commit();
            }
            ContextDatabase failed = db;
            db = fresh;
            rebuilds++;
            done = true;
            failed.close();
        } catch (RuntimeException e) {
            cannotRestore("ctx.schema", e);
        } finally {
            if (!done && fresh != null) {
                fresh.close();
            }
        }
    }

    private void cannotRestore(String call, RuntimeException e) {
        if (restoreFailure == null) {
            restoreFailure = new BPjsRuntimeException("The context cannot start, since a call to " + call
                    + " failed and the database could not be restored: " + e.getMessage(), e);
        }
    }

    private static void require(Object argument, String call, String name) {
        if (argument == null) {
            throw new BPjsRuntimeException(call + ": argument '" + name + "' is null");
        }
    }

    /** Undoes a failed effect, and tells whether it could. A failure to do so is attached to the effect's error. */
    private boolean discardEffect(Throwable cause) {
        // first, so that the image is reloaded even if the rest fails, or the effect was already committed
        loaded = null;
        try {
            db.rollback();
            db.drainDirtyTables();
            return true;
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
            return false;
        }
    }

    private static <T> T wrapped(String what, Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new BPjsRuntimeException(what + " failed: " + e.getMessage(), e);
        }
    }

    private void load(ContextImage image) {
        if (loaded != image) {
            wrapped("Loading the context", () -> {
                db.load(image, loaded);
                return null;
            });
            loaded = image;
        }
    }

    private static String readStatement(String what, String sql) {
        requireContextStateOnly(sql);
        List<String> statements = SqlText.splitStatements(sql);
        if (statements.size() != 1 || !READ_KEYWORDS.contains(SqlText.firstKeyword(statements.get(0)))) {
            throw new BPjsRuntimeException(what + " must be a single SELECT, WITH, VALUES or TABLE statement,"
                    + " not: " + sql);
        }
        return statements.get(0);
    }

    /**
     * Refuses SQL through which state that is not part of the context could reach the program, and SQL whose
     * words cannot be told apart to check that. Every SQL text of a program comes through here.
     */
    private static void requireContextStateOnly(String sql) {
        if (SqlText.hasBraceAndNestedBlockComment(sql)) {
            throw new BPjsRuntimeException("SQL may not have a brace if it has a nested block comment, which makes"
                    + " H2's layer for the JDBC escape syntax misread the text; remove the nesting of the comment or"
                    + " the braces: " + sql);
        }
        int unreadable = SqlText.unreadableCharacter(sql);
        if (unreadable >= 0) {
            String what = Character.isISOControl(unreadable)
                    ? String.format("the control character U+%04X outside literals and comments", unreadable)
                    : "'" + (char) unreadable + "' outside '...' literals, \"...\" quoted identifiers and comments:"
                            + " JDBC escape syntax is not supported";
            throw new BPjsRuntimeException("SQL may not contain " + what + ": " + sql);
        }
        String glued = SqlText.gluedToken(sql);
        if (glued != null) {
            throw new BPjsRuntimeException("SQL may not contain '" + glued + "': a number must stand alone (as in"
                    + " 12, 1.5, 1e3 or 0x1F), and a parameter must stand alone, with no '$' after it: " + sql);
        }
        String found = SqlText.stateOutsideContext(sql);
        if (found != null) {
            throw new BPjsRuntimeException("SQL may not use " + found + ", since that is not part of the"
                    + " context: " + sql);
        }
    }

    /** The statements of SQL that changes data. Nothing runs if one of them is not allowed. */
    private static List<String> changeStatements(String sql) {
        requireContextStateOnly(sql);
        List<String> statements = SqlText.splitStatements(sql);
        for (String statement : statements) {
            String keyword = SqlText.firstKeyword(statement);
            if (!CHANGE_KEYWORDS.contains(keyword)) {
                throw new BPjsRuntimeException("'" + keyword + "' is not allowed here: only INSERT, UPDATE,"
                        + " DELETE and MERGE statements can change the context");
            }
        }
        return statements;
    }

    /** Runs the statements and returns the number of rows changed. */
    private static int execute(ContextDatabase database, List<String> statements, ParamSource params) {
        int count = 0;
        for (String statement : statements) {
            count += database.execute(statement, params);
        }
        return count;
    }

    /** The values of all parameters of the statements. */
    private static ParamSource readAll(List<String> statements, ParamSource params) {
        Map<String, Object> values = new HashMap<>();
        for (String statement : statements) {
            for (String path : NamedParams.parse(statement).paths()) {
                if (!values.containsKey(path)) {
                    values.put(path, params.resolve(path));
                }
            }
        }
        return values::get;
    }

    private void runEffect(String sql, ParamSource eventData, EffectBody jsBody) {
        // for SQL effects too: reading their parameters can run JS code of the event data
        effectRunning = true;
        sqlEffectRunning = sql != null;
        refusedRead = null;
        try {
            if (sql != null) {
                execute(db, changeStatements(sql), eventData);
                if (refusedRead != null) {
                    throw refusedRead;
                }
                return;
            }
            Session session = new Session();
            try {
                jsBody.run(session);
                session.rethrowFatal();
            } catch (RuntimeException | Error e) {
                session.rethrowFatalOver(e);
                throw e;
            } finally {
                session.valid = false;
            }
        } finally {
            effectRunning = false;
            sqlEffectRunning = false;
        }
    }

    /** The session of one run of a function effect. */
    private final class Session implements EffectSession {
        private boolean valid = true;
        /**
         * An Error, or a failure to undo a failed call. It fails the effect even if the effect's body caught it;
         * the errors of other calls leave no trace, so a body may catch them and go on.
         */
        private Throwable fatal;
        /** How many calls that can be undone are running, each within the one before. */
        private int depth;

        @Override
        public Rows query(String sql, ParamSource params) {
            return call(() -> {
                require(sql, "db.query", "sql");
                require(params, "db.query", "params");
                String statement = readStatement("db.query", sql);
                return wrapped("db.query", () -> db.select(statement, params));
            });
        }

        @Override
        public Rows named(String queryName) {
            return call(() -> {
                QueryDef query = ContextEngine.this.query(queryName);
                String what = "Query '" + queryName + "'";
                Rows rows = wrapped(what, () -> db.select(query.sql, ParamSource.NONE));
                byIdentity(query, rows);
                return rows;
            });
        }

        @Override
        public int exec(String sql, ParamSource params) {
            return call(() -> {
                require(sql, "db.exec", "sql");
                require(params, "db.exec", "params");
                return undoneIfThrown(() -> wrapped("db.exec",
                        () -> execute(db, changeStatements(sql), params)));
            });
        }

        @Override
        public <T> T atomically(Supplier<T> action) {
            return call(() -> undoneIfThrown(action));
        }

        private <T> T undoneIfThrown(Supplier<T> action) {
            // one savepoint per depth, so their number stays small however many calls the effect makes
            Savepoint before = db.savepoint("cobp_call_" + ++depth);
            boolean done = false;
            try {
                T result = action.get();
                done = true;
                return result;
            } finally {
                depth--;
                if (!done) {
                    undoTo(before);
                }
            }
        }

        private void undoTo(Savepoint savepoint) {
            try {
                db.rollbackTo(savepoint);
            } catch (RuntimeException e) {
                fatal = new BPjsRuntimeException("A call of the effect failed and its changes could not be undone: "
                        + e.getMessage(), e);
            }
        }

        private <T> T call(Supplier<T> action) {
            return locked(() -> {
                if (!valid) {
                    throw new IllegalStateException("db can be used only while its effect runs");
                }
                try {
                    return action.get();
                } catch (Error e) {
                    fatal = e;
                    throw e;
                }
            });
        }

        /** Throws the fatal failure, if thrown does not carry it, with thrown suppressed on it. */
        private void rethrowFatalOver(Throwable thrown) {
            if (fatal == null) {
                return;
            }
            for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
                if (cause == fatal) {
                    return;
                }
            }
            fatal.addSuppressed(thrown);
            rethrowFatal();
        }

        private void rethrowFatal() {
            if (fatal instanceof Error) {
                throw (Error) fatal;
            }
            if (fatal != null) {
                throw (RuntimeException) fatal;
            }
        }
    }

    /** The image the database holds after a committed effect on before. */
    private ContextImage readChanges(ContextImage before) {
        List<TableImage> replaced = new ArrayList<>();
        Set<String> changed = new HashSet<>();
        for (String table : db.drainDirtyTables()) {
            TableImage current = db.readTable(table);
            if (!current.equals(before.tables().get(table))) {
                replaced.add(current);
                changed.add(table);
            }
        }
        if (replaced.isEmpty()) {
            return before;
        }
        ContextImage after = adopt(before.with(replaced));
        // results are cached on the canonical instance, which before need not be
        adopt(before).cachedResults().forEach((name, result) -> {
            if (Collections.disjoint(queries.get(name).tables, changed)) {
                after.cachedResults().putIfAbsent(name, result);
            }
        });
        return after;
    }

    /** Finds the tables the query reads and the columns that identify its results. */
    private void prepare(QueryDef query) {
        String what = "Query '" + query.name + "'";
        List<ContextDatabase.ResultColumn> columns = wrapped(what, () -> db.describe(query.sql));

        Set<String> labels = new HashSet<>();
        /* the selected columns of each source table, in lower case */
        Map<String, Set<String>> selected = new LinkedHashMap<>();
        for (ContextDatabase.ResultColumn column : columns) {
            if (!labels.add(column.label)) {
                throw new BPjsRuntimeException(what + " has two result columns named '" + column.label + "'");
            }
            if (column.table != null) {
                selected.computeIfAbsent(column.table, t -> new HashSet<>())
                        .add(column.column.toLowerCase(Locale.ROOT));
            }
        }
        selected.forEach((table, names) -> {
            for (String keyColumn : db.primaryKey(table)) {
                if (!names.contains(keyColumn.toLowerCase(Locale.ROOT))) {
                    throw new BPjsRuntimeException(what + " selects columns of table '" + table
                            + "' but not its primary key column '" + keyColumn + "'");
                }
            }
        });
        query.key = IntStream.range(0, columns.size())
                .filter(i -> isKeyColumn(columns.get(i)))
                .toArray();
        if (query.key.length == 0) {
            throw new BPjsRuntimeException(what + " selects no primary key column, so its results have no"
                    + " identity. Select the primary key of a table directly, not through a view or subquery.");
        }
        query.tables = tablesReadBy(query.sql);
    }

    private boolean isKeyColumn(ContextDatabase.ResultColumn column) {
        return column.table != null
                && db.primaryKey(column.table).stream().anyMatch(column.column::equalsIgnoreCase);
    }

    private Set<String> tablesReadBy(String sql) {
        Set<String> identifiers = SqlText.identifiers(sql);
        // what a view reads is not in the text, and Unicode-escaped names are not decoded
        if (db.viewNames().stream().anyMatch(view -> identifiers.contains(SqlText.foldName(view)))
                || sql.toUpperCase(Locale.ENGLISH).contains("U&\"")) {
            return db.tableNames();
        }
        return db.tableNames().stream()
                .filter(table -> identifiers.contains(SqlText.foldName(table)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Runs the query on what the database holds. */
    private QueryResult evaluate(QueryDef query) {
        String what = "Query '" + query.name + "'";
        Rows rows;
        try {
            rows = wrapped(what, () -> db.select(query.sql, ParamSource.NONE));
        } finally {
            db.rollback();
        }
        List<String> keyColumns = Arrays.stream(query.key)
                .mapToObj(rows.columns()::get).collect(Collectors.toList());
        return new QueryResult(rows.columns(), keyColumns, rows.rows(), byIdentity(query, rows));
    }

    /** The rows of a named query by their identities. Fails if two rows have the same one. */
    private static NavigableMap<List<Object>, Object[]> byIdentity(QueryDef query, Rows rows) {
        NavigableMap<List<Object>, Object[]> byIdentity =
                new TreeMap<>((a, b) -> SqlValues.ROW_ORDER.compare(a.toArray(), b.toArray()));
        for (Object[] row : rows.rows()) {
            // a list that may hold null, which the key of an outer-joined table can be
            List<Object> identity = Collections.unmodifiableList(
                    Arrays.stream(query.key).mapToObj(i -> row[i]).collect(Collectors.toList()));
            if (byIdentity.put(identity, row) != null) {
                throw new BPjsRuntimeException("Query '" + query.name + "': two result rows have the same identity "
                        + identity);
            }
        }
        return byIdentity;
    }

    /** The identities of result that other lacks. */
    private static List<List<Object>> missingFrom(QueryResult other, QueryResult result) {
        return result.identities().stream()
                .filter(identity -> !other.contains(identity))
                .collect(Collectors.toList());
    }
}
