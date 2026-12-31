package il.ac.bgu.cs.bp.bpjs.context;

/** Passed to effect functions as db. */
public final class EffectDbProxy {

    private final ContextEngine.EffectSession session;

    EffectDbProxy(ContextEngine.EffectSession session) {
        this.session = session;
    }

    public Object query(String sql, Object jsParamsOrNull) {
        return ContextJsProxy.jsRows(session.query(sql, ContextJsProxy.params(jsParamsOrNull)));
    }

    public int exec(String sql, Object jsParamsOrNull) {
        return session.exec(sql, ContextJsProxy.params(jsParamsOrNull));
    }
}