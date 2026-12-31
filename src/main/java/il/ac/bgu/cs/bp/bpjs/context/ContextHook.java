package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.HookContext;
import il.ac.bgu.cs.bp.bpjs.model.SyncSnapshotHook;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

/** Keeps the context image in the store, and applies the effect of each selected event to it. */
final class ContextHook implements SyncSnapshotHook {

    private final ContextEngine engine;

    ContextHook(ContextEngine engine) {
        this.engine = engine;
    }

    @Override
    public void beforeStart(HookContext hc) {
        hc.putInStore(ContextBProgram.STORE_KEY, engine.start());
    }

    @Override
    public void afterEventSelected(BEvent selected, HookContext hc) {
        ContextImage stored = (ContextImage) hc.getStore().get(ContextBProgram.STORE_KEY);
        ContextImage image = engine.adopt(stored);
        if (engine.hasEffect(selected.getName())) {
            image = applyEffect(image, selected, hc.getGlobalScope());
        }
        if (image != stored) {
            hc.putInStore(ContextBProgram.STORE_KEY, image);
        }
    }

    private ContextImage applyEffect(ContextImage image, BEvent selected, Scriptable globalScope) {
        try {
            return engine.applyEffect(image, selected.getName(), ContextJsProxy.params(selected.getData()),
                    session -> ContextAccess.duringEffect(session, () -> callJs(session, selected, globalScope)));
        } catch (BPjsRuntimeException e) {
            // a failed bp.ASSERT is a violation of the program's requirements, not an error in the effect
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof FailedAssertionException) {
                    throw (FailedAssertionException) cause;
                }
            }
            throw e;
        }
    }

    private static void callJs(ContextEngine.EffectSession session, BEvent selected, Scriptable globalScope) {
        Function dispatcher = (Function) ScriptableObject.getProperty(globalScope, "__cobp_effect__");
        dispatcher.call(Context.getCurrentContext(), globalScope, globalScope, new Object[]{
                selected.getName(),
                Context.javaToJS(new EffectDbProxy(session), globalScope),
                Context.javaToJS(selected, globalScope)});
    }
}