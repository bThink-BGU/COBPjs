package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.AbstractList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** In the global scope as ctx_proxy: what context.js calls. */
public final class ContextJsProxy {

    final ContextEngine engine;

    ContextJsProxy(ContextEngine engine) {
        this.engine = engine;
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

    public Object runQuery(String nameOrSql, Object jsParamsOrNull) {
        if (jsParamsOrNull != null && engine.isQuery(nameOrSql)) {
            throw new BPjsRuntimeException("ctx.runQuery: named queries take no parameters, but some were given"
                    + " for query '" + nameOrSql + "'");
        }
        ContextEngine.EffectSession session = ContextAccess.currentEffectSession();
        if (session != null) {
            String sql = engine.isQuery(nameOrSql) ? engine.querySql(nameOrSql) : nameOrSql;
            return jsRows(session.query(sql, params(jsParamsOrNull)));
        }
        ContextImage image = engine.adopt(ContextAccess.currentImage());
        if (engine.isQuery(nameOrSql)) {
            QueryResult result = engine.results(image, nameOrSql);
            return jsRows(result.columns(),
                    result.identities().stream().map(result::row).collect(Collectors.toList()));
        }
        return jsRows(engine.select(image, nameOrSql, params(jsParamsOrNull)));
    }

    /**
     * The parameters given by a JS value: the properties of an object, where a dotted path goes through
     * nested objects, and any other value as the parameter {@code data}.
     */
    static ParamSource params(Object value) {
        return path -> {
            Object current = value;
            if (value instanceof Scriptable) {
                for (String property : path.split("\\.")) {
                    current = current instanceof Scriptable
                            ? ScriptableObject.getProperty((Scriptable) current, property)
                            : Scriptable.NOT_FOUND;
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

    /** A JS array of rows. */
    private static Object jsRows(List<String> columns, List<Object[]> values) {
        Context cx = Context.getCurrentContext();
        Scriptable scope = ScriptableObject.getTopLevelScope(ScriptRuntime.getTopCallScope(cx));
        Scriptable prototype = ScriptableObject.getObjectPrototype(scope);
        String[] names = columns.toArray(String[]::new);
        Object[] rows = values.stream().map(row -> {
            ValueRow jsRow = new ValueRow(names, row);
            jsRow.setParentScope(scope);
            jsRow.setPrototype(prototype);
            return jsRow;
        }).toArray();
        return cx.newArray(scope, rows);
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

    private void checkDefining(String call) {
        if (engine.isStarted()) {
            throw new BPjsRuntimeException(call
                    + " can be called only from top-level program code, before the program starts");
        }
    }
}