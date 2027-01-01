package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;

import java.io.Serializable;
import java.util.function.Supplier;

/**
 * Passed to effect functions as db. A program can keep it after its effect, so it can be part of a state
 * that BPjs copies. The copy has no session, and like the original it can no longer be used.
 */
public final class EffectDbProxy implements Serializable {

    private static final long serialVersionUID = 1L;
    private static final String EXPIRED = "db can be used only while its effect runs";

    /** Null in a copy. */
    private final transient ContextEngine.EffectSession session;

    EffectDbProxy(ContextEngine.EffectSession session) {
        this.session = session;
    }

    public Object query(String sql, Object jsParamsOrNull) {
        return ContextJsProxy.jsRows(call(() -> session.query(sql, ContextJsProxy.params(jsParamsOrNull))));
    }

    public int exec(String sql, Object jsParamsOrNull) {
        return call(() -> session.exec(sql, ContextJsProxy.params(jsParamsOrNull)));
    }

    /** Fails a call of db that context.js rejects, as any failed call of db does. */
    public void fail(String message) {
        call(() -> {
            session.fail(new BPjsRuntimeException(message));
            return null;
        });
    }

    /** Using db after its effect is an error of the program, like any other. */
    private <T> T call(Supplier<T> action) {
        if (session == null) {
            throw new BPjsRuntimeException(EXPIRED);
        }
        try {
            return action.get();
        } catch (IllegalStateException e) {
            throw new BPjsRuntimeException(e.getMessage(), e);
        }
    }

    /** States are compared between effects, when no db can be used, so they do not differ by their dbs. */
    @Override
    public boolean equals(Object other) {
        return other instanceof EffectDbProxy;
    }

    @Override
    public int hashCode() {
        return EffectDbProxy.class.hashCode();
    }
}