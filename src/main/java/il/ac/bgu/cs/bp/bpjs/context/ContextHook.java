package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.HookContext;
import il.ac.bgu.cs.bp.bpjs.model.SyncSnapshotHook;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Keeps the context image in the store, applies the effect of each selected event to it, and keeps a live
 * copy of each contextual b-thread for every result of its query.
 */
final class ContextHook implements SyncSnapshotHook {

    private final ContextEngine engine;

    ContextHook(ContextEngine engine) {
        this.engine = engine;
    }

    @Override
    public void beforeStart(HookContext hc) {
        ContextImage image = engine.start();
        hc.putInStore(ContextBProgram.STORE_KEY, image);
        for (ContextEngine.CbtDef cbt : engine.cbts()) {
            QueryResult result = engine.results(image, cbt.query);
            spawn(cbt, result, result.identities(), hc.getGlobalScope());
        }
    }

    @Override
    public void afterEventSelected(BEvent selected, HookContext hc) {
        ContextImage stored = (ContextImage) hc.getStore().get(ContextBProgram.STORE_KEY);
        ContextImage before = engine.adopt(stored);
        ContextImage after = engine.hasEffect(selected.getName())
                ? applyEffect(before, selected, hc.getGlobalScope())
                : before;
        if (after != stored) {
            hc.putInStore(ContextBProgram.STORE_KEY, after);
        }
        if (after != before) {
            updateLiveCopies(before, after, hc);
        }
    }

    private void updateLiveCopies(ContextImage before, ContextImage after, HookContext hc) {
        for (ContextEngine.QueryChange change : engine.changes(before, after)) {
            for (ContextEngine.CbtDef cbt : engine.cbtsOf(change.query)) {
                if (cbt.endWithContext) {
                    ContextAccess.duringRemovals(after, () -> remove(cbt, change.removed, hc));
                }
                spawn(cbt, engine.results(after, cbt.query), change.added, hc.getGlobalScope());
            }
        }
    }

    private static void remove(ContextEngine.CbtDef cbt, List<List<Object>> identities, HookContext hc) {
        Set<String> names = identities.stream()
                .map(identity -> liveCopyName(cbt.name, identity))
                .collect(Collectors.toSet());
        // collected first, since the snapshots are a view that removal changes
        List<BThreadSyncSnapshot> departed = hc.getBThreadSnapshots().stream()
                .filter(bthread -> names.contains(bthread.getName()))
                .collect(Collectors.toList());
        departed.forEach(hc::removeBThread);
    }

    private static void spawn(ContextEngine.CbtDef cbt, QueryResult result, List<List<Object>> identities,
            Scriptable globalScope) {
        String[] keyColumns = result.keyColumns().toArray(String[]::new);
        for (List<Object> identity : identities) {
            SeedRow seed = new SeedRow(cbt.query, keyColumns, identity.toArray());
            seed.attach(globalScope);
            Function dispatcher = (Function) ScriptableObject.getProperty(globalScope, "__cobp_spawn__");
            dispatcher.call(Context.getCurrentContext(), globalScope, globalScope,
                    new Object[]{liveCopyName(cbt.name, identity), cbt.name, seed});
        }
    }

    /**
     * The name of the live copy of a contextual b-thread for one result. Live copies are removed by name,
     * so different identities give different names.
     */
    static String liveCopyName(String cbtName, List<Object> identity) {
        return "Live copy: " + cbtName + " ["
                + identity.stream().map(ContextHook::inName).collect(Collectors.joining(",")) + "]";
    }

    /** A backslash is written twice and a comma after a backslash; SQL NULL differs from every string. */
    private static String inName(Object value) {
        return value == null ? "\\N" : value.toString().replace("\\", "\\\\").replace(",", "\\,");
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