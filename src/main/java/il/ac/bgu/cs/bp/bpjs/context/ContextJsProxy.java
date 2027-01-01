package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Wrapper;

import java.lang.ref.WeakReference;
import java.util.AbstractList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The {@code ctx_proxy} object of the global scope, through which context.js reaches the engine. */
public final class ContextJsProxy {

    final ContextEngine engine;

    /** Weak, as the proxies are the values of a map that is keyed by b-program. */
    private final WeakReference<BProgram> bprog;

    private final ContextStorageStrategy strategy;

    ContextJsProxy(ContextEngine engine, BProgram bprog, ContextStorageStrategy strategy) {
        this.engine = engine;
        this.bprog = new WeakReference<>(bprog);
        this.strategy = strategy;
    }

    /** Appends the call of {@link #start} to the program, after all the sources it has at setup. */
    public void startAfterSources() {
        checkNotStarted();
        bprog.get().appendSource("ctx_proxy.start()");
    }

    /** Starts the context, once: the program's sources are done, and no b-thread has run. */
    public void start() {
        checkNotStarted();
        strategy.start(bprog.get());
    }

    private void checkNotStarted() {
        if (engine.isStarted()) {
            throw new BPjsRuntimeException("The context was already started; COBPjs starts it");
        }
    }

    public void schema(String sql) {
        checkDefining("ctx.schema");
        engine.schema(sql);
    }

    public void populate(String table, Object jsArrayOfObjects) {
        checkDefining("ctx.populate");
        engine.populate(table, rows((NativeArray) jsArrayOfObjects));
    }

    public void exec(String sql, Object jsParamsOrNull) {
        checkDefining("ctx.exec");
        engine.exec(sql, params(jsParamsOrNull));
    }

    public void defineQuery(String name, String sql) {
        checkDefining("ctx.query");
        engine.defineQuery(name, sql);
    }

    public void defineEffect(String eventName, String sqlOrNull) {
        checkDefining("ctx.effect");
        engine.defineEffect(eventName, sqlOrNull);
    }

    public void defineCbt(String name, String queryName, boolean endWithContext) {
        checkDefining("ctx.bthread");
        engine.defineCbt(name, queryName, endWithContext);
    }

    /** Whether a value is a plain JS object or array, which an effect gets a copy of. */
    public boolean isPlain(Object value) {
        return value instanceof NativeObject || value instanceof NativeArray;
    }

    /** Whether the result a seed stands for is in the context. */
    public boolean isActive(Object seed) {
        if (!(seed instanceof SeedRow)) {
            throw new BPjsRuntimeException("ctx.isActive: the argument must be the seed of a live copy, not "
                    + seed);
        }
        return ((SeedRow) seed).isIn(engine);
    }

    /** A row that keeps the current values of a seed; a row that already keeps its values is returned as is. */
    public Object freeze(Object seedOrRow) {
        if (seedOrRow instanceof ValueRow) {
            return seedOrRow;
        }
        if (!(seedOrRow instanceof SeedRow)) {
            throw new BPjsRuntimeException("ctx.freeze: the argument must be a seed or a row, not " + seedOrRow);
        }
        SeedRow seed = (SeedRow) seedOrRow;
        Object[] values = seed.values(engine);
        return jsRow(currentScope(), seed.columns(engine).toArray(String[]::new), values);
    }

    /**
     * Reads a named query or a statement: through the effect's session in a function effect, and otherwise from
     * the image visible on this thread.
     */
    public Object runQuery(String nameOrSql, Object jsParamsOrNull) {
        // refused even if the result is cached, which depends on what was read before
        if (ContextAccess.isApplyingSqlEffect()) {
            engine.refuseReadInSqlEffect();
        }
        if (jsParamsOrNull != null && engine.isQuery(nameOrSql)) {
            throw new BPjsRuntimeException("ctx.runQuery: named queries take no parameters, but some were given"
                    + " for query '" + nameOrSql + "'");
        }
        // a single word is meant as the name of a query, also if there is none of that name
        boolean named = engine.isQuery(nameOrSql) || SqlText.isIdentifier(nameOrSql);
        ContextEngine.EffectSession session = ContextAccess.currentEffectSession();
        if (session != null) {
            return jsRows(named
                    ? session.named(nameOrSql)
                    : session.query(nameOrSql, params(jsParamsOrNull)));
        }
        ContextImage image = engine.adopt(ContextAccess.currentImage());
        if (named) {
            QueryResult result = engine.results(image, nameOrSql);
            return jsRows(result.columns(), result.rowsInQueryOrder());
        }
        return jsRows(engine.select(image, nameOrSql, params(jsParamsOrNull)));
    }

    /**
     * The parameters given by a JS value: the properties of an object, where a dotted path goes through
     * nested objects, the entries of a Java map likewise, and any other value but null as the parameter {@code data}.
     */
    static ParamSource params(Object value) {
        return path -> {
            Object current = value;
            if (value instanceof Scriptable || value instanceof Map) {
                for (String property : path.split("\\.")) {
                    current = property(current, property);
                }
            } else if (value == null || !path.equals("data")) {
                current = Scriptable.NOT_FOUND;
            }
            if (current == Scriptable.NOT_FOUND) {
                throw new IllegalArgumentException("No value was given for the parameter :" + path);
            }
            return SqlValues.fromJs(current);
        };
    }

    private static Object property(Object object, String name) {
        // a map that JS code was given is wrapped
        Object unwrapped = object instanceof Wrapper ? ((Wrapper) object).unwrap() : object;
        // a plain JS object is a Map too, but only JS lookup sees what it inherits and what is undefined
        if (unwrapped instanceof Map && !(unwrapped instanceof Scriptable)) {
            Map<?, ?> map = (Map<?, ?>) unwrapped;
            return map.containsKey(name) ? map.get(name) : Scriptable.NOT_FOUND;
        }
        return object instanceof Scriptable
                ? ScriptableObject.getProperty((Scriptable) object, name)
                : Scriptable.NOT_FOUND;
    }

    /** A JS array of the rows of a read, whose labels must differ, or a row could not hold all its values. */
    static Object jsRows(Rows rows) {
        Set<String> labels = new HashSet<>();
        for (String column : rows.columns()) {
            if (!labels.add(column)) {
                throw new BPjsRuntimeException("The read has two result columns named '" + column + "'");
            }
        }
        return jsRows(rows.columns(), rows.rows());
    }

    private static Object jsRows(List<String> columns, List<Object[]> values) {
        Scriptable scope = currentScope();
        String[] names = columns.toArray(String[]::new);
        Object[] rows = values.stream().map(row -> jsRow(scope, names, row)).toArray();
        return Context.getCurrentContext().newArray(scope, rows);
    }

    private static Scriptable currentScope() {
        return ScriptableObject.getTopLevelScope(ScriptRuntime.getTopCallScope(Context.getCurrentContext()));
    }

    private static ValueRow jsRow(Scriptable scope, String[] columns, Object[] values) {
        ValueRow row = new ValueRow(columns, values);
        row.setParentScope(scope);
        row.setPrototype(ScriptableObject.getObjectPrototype(scope));
        return row;
    }

    /**
     * The rows to insert. Each is converted only when the engine reads it, so that a row that cannot be
     * converted fails the definition, like any other error in it.
     */
    private static List<Map<String, Object>> rows(NativeArray array) {
        return new AbstractList<>() {
            @Override
            public Map<String, Object> get(int index) {
                Object item = ScriptableObject.getProperty(array, index);
                if (!(item instanceof Scriptable)) {
                    throw new IllegalArgumentException("Row " + index + " is not an object");
                }
                Scriptable object = (Scriptable) item;
                Map<String, Object> row = new LinkedHashMap<>();
                for (Object id : object.getIds()) {
                    row.put(id.toString(),
                            SqlValues.fromJs(ScriptableObject.getProperty(object, id.toString())));
                }
                return row;
            }

            @Override
            public int size() {
                return (int) array.getLength();
            }
        };
    }

    /** Fails a definition call that is not made by top-level program code. */
    public void checkDefining(String call) {
        if (engine.isStarted()) {
            throw new BPjsRuntimeException(call
                    + " can be called only from top-level program code, before the program starts");
        }
    }

    public boolean isInFunctionEffect() {
        return ContextAccess.currentEffectSession() != null;
    }

    /**
     * Makes a call of db or a read of ctx in the function effect that runs; if it throws, what it changed is
     * undone. The call includes reading its arguments, which can run code of the program.
     */
    public void atomically(Function call) {
        Scriptable scope = currentScope();
        ContextAccess.currentEffectSession().atomically(
                () -> call.call(Context.getCurrentContext(), scope, scope, new Object[0]));
    }

    /** Raises a misuse that context.js found. Errors thrown by JS itself would not be reported as violations. */
    public void fail(String message) {
        throw new BPjsRuntimeException(message);
    }
}
