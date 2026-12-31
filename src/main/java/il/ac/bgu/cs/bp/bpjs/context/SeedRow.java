package il.ac.bgu.cs.bp.bpjs.context;

import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Wrapper;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The row a live copy is given. It stands for one result of a query: it holds the result's identity, and
 * reads the other columns from the context of whoever asks, so it always shows the current values.
 * <p>
 * It is part of states that BPjs copies and compares, so it holds no context and no engine. It finds the
 * engine of the reading b-program through its parent scope.
 */
final class SeedRow extends ContextRow {

    private static final long serialVersionUID = 1L;

    private final String queryName;
    private final String[] keyColumns;
    private final Object[] keyValues;

    SeedRow(String queryName, String[] keyColumns, Object[] keyValues) {
        this.queryName = queryName;
        this.keyColumns = keyColumns.clone();
        this.keyValues = keyValues.clone();
    }

    /** Makes the seed an object of the given global scope. */
    void attach(Scriptable globalScope) {
        setPrototype(ScriptableObject.getObjectPrototype(globalScope));
        // BPjs compares the states of rows by their properties and scopes, not by equals(). The query's name
        // is in a scope of its own, so that equal keys of different queries do not make equal states.
        NativeObject scope = new NativeObject();
        scope.setParentScope(globalScope);
        ScriptableObject.putProperty(scope, "query", queryName);
        setParentScope(scope);
    }

    String queryName() {
        return queryName;
    }

    List<Object> identity() {
        return Collections.unmodifiableList(Arrays.asList(keyValues));
    }

    /** All the columns of the result, in the context visible on this thread. */
    List<String> columns(ContextEngine engine) {
        return result(engine).columns();
    }

    /** The values of the result in the context visible on this thread. */
    Object[] values(ContextEngine engine) {
        Object[] values = result(engine).row(identity());
        if (values == null) {
            throw ScriptRuntime.constructError("Error", "The result " + identity() + " of query '" + queryName
                    + "' is no longer in the context");
        }
        return values;
    }

    boolean isIn(ContextEngine engine) {
        return result(engine).contains(identity());
    }

    private QueryResult result(ContextEngine engine) {
        return engine.results(ContextAccess.currentImage(), queryName);
    }

    @Override
    Object column(String name) {
        int key = Arrays.asList(keyColumns).indexOf(name);
        if (key >= 0) {
            return SqlValues.toJs(keyValues[key]);
        }
        if (!ContextAccess.hasImage()) {
            // JS looks up names like these on any object, for instance when it serializes one
            if (name.equals("toJSON") || ScriptableObject.hasProperty(getPrototype(), name)) {
                return Scriptable.NOT_FOUND;
            }
            if (ContextAccess.currentEffectSession() != null) {
                throw ScriptRuntime.constructError("Error", "Column '" + name + "' of a seed cannot be read in an"
                        + " effect, which has only the seed's key columns. Use db.query.");
            }
        }
        ContextEngine engine = engine();
        int column = columns(engine).indexOf(name);
        return column < 0 ? Scriptable.NOT_FOUND : SqlValues.toJs(values(engine)[column]);
    }

    @Override
    boolean hasColumn(String name) {
        return Arrays.asList(keyColumns).contains(name)
                || ContextAccess.hasImage() && columns(engine()).contains(name);
    }

    @Override
    public Object[] getIds() {
        // BPjs compares and prints states on threads that have no context to read
        return ContextAccess.hasImage()
                ? columns(engine()).toArray()
                : Arrays.copyOf(keyColumns, keyColumns.length, Object[].class);
    }

    private ContextEngine engine() {
        Object proxy = ScriptableObject.getProperty(
                ScriptableObject.getTopLevelScope(getParentScope()), "ctx_proxy");
        return ((ContextJsProxy) ((Wrapper) proxy).unwrap()).engine;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof SeedRow
                && queryName.equals(((SeedRow) other).queryName)
                && Arrays.equals(keyValues, ((SeedRow) other).keyValues);
    }

    @Override
    public int hashCode() {
        return 31 * queryName.hashCode() + Arrays.hashCode(keyValues);
    }

    @Override
    public String toString() {
        return queryName + identity();
    }
}
