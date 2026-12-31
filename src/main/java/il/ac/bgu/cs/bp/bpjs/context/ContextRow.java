package il.ac.bgu.cs.bp.bpjs.context;

import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;

import java.io.Serializable;

/** A row as JS sees it: its columns are its properties, and it cannot be changed. */
abstract class ContextRow implements Scriptable, Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * A row says it has this property, so that assigning it reaches put() like any assignment, rather than
     * the setter of Object.prototype, which fails on objects that are not Rhino's own.
     */
    private static final String PROTO = "__proto__";

    private Scriptable prototype;
    private Scriptable parentScope;

    /** The value of a column, or NOT_FOUND if the row has no such column. */
    abstract Object column(String name);

    abstract boolean hasColumn(String name);

    @Override
    public Object get(String name, Scriptable start) {
        return PROTO.equals(name) ? prototype : column(name);
    }

    @Override
    public boolean has(String name, Scriptable start) {
        return PROTO.equals(name) || hasColumn(name);
    }

    @Override
    public String getClassName() {
        return "Object";
    }

    @Override
    public Object get(int index, Scriptable start) {
        return get(String.valueOf(index), start);
    }

    @Override
    public boolean has(int index, Scriptable start) {
        return has(String.valueOf(index), start);
    }

    @Override
    public void put(String name, Scriptable start, Object value) {
        throw readOnly(name);
    }

    @Override
    public void put(int index, Scriptable start, Object value) {
        throw readOnly(String.valueOf(index));
    }

    @Override
    public void delete(String name) {
        throw readOnly(name);
    }

    @Override
    public void delete(int index) {
        throw readOnly(String.valueOf(index));
    }

    @Override
    public Scriptable getPrototype() {
        return prototype;
    }

    @Override
    public void setPrototype(Scriptable prototype) {
        this.prototype = prototype;
    }

    @Override
    public Scriptable getParentScope() {
        return parentScope;
    }

    @Override
    public void setParentScope(Scriptable parentScope) {
        this.parentScope = parentScope;
    }

    @Override
    public Object getDefaultValue(Class<?> hint) {
        return toString();
    }

    @Override
    public boolean hasInstance(Scriptable instance) {
        return false;
    }

    private static RuntimeException readOnly(String column) {
        return ScriptRuntime.typeError("Context rows are read-only (column '" + column
                + "'). Change the context by requesting an event that has an effect.");
    }
}