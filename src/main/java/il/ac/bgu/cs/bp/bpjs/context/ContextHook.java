package il.ac.bgu.cs.bp.bpjs.context;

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
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Puts the first context image into the store and keeps a live copy of each contextual b-thread for every
 * result of its query. {@link ContextStorageStrategy} applies the effects of selected events to the image.
 */
final class ContextHook implements SyncSnapshotHook {

    /** BPjs names the fork of a b-thread f, a number, $ and the name of the forking b-thread. */
    private static final Pattern FORK_PREFIXES = Pattern.compile("^(?:f\\d+\\$)+");

    private final ContextEngine engine;

    private final EffectStep step;

    ContextHook(ContextEngine engine, EffectStep step) {
        this.engine = engine;
        this.step = step;
    }

    /** Puts the first image into the store and starts a live copy for every result it has. */
    @Override
    public void beforeStart(HookContext hc) {
        ContextImage image = engine.start();
        hc.getBProgram().getStore().put(ContextBProgram.STORE_KEY, image);
        for (ContextEngine.CbtDef cbt : engine.cbts()) {
            QueryResult result = engine.results(image, cbt.query);
            spawn(cbt, result, result.identities(), hc.getGlobalScope());
        }
    }

    /**
     * Ends the live copies whose result the event's effect removed and starts those of new results, or throws
     * the assertion that failed in the effect.
     */
    @Override
    public void afterEventSelected(BEvent selected, HookContext hc) {
        EffectStep.Outcome outcome = step.take(selected);
        if (outcome.failedAssertion() != null) {
            throw outcome.failedAssertion();
        }
        if (outcome.after() != outcome.before()) {
            updateLiveCopies(outcome.before(), outcome.after(), hc);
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
                .filter(bthread -> names.contains(FORK_PREFIXES.matcher(bthread.getName()).replaceFirst("")))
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
     * The name of the live copy of a contextual b-thread for one result. Live copies are removed by name, so no
     * two may get the same one: a backslash, {@code [} and, in identity values, a comma are escaped with a
     * backslash, and SQL NULL is written {@code \N}, unlike any string.
     */
    static String liveCopyName(String cbtName, List<Object> identity) {
        return "Live copy: " + escaped(cbtName) + " [" + identity.stream()
                .map(value -> value == null ? "\\N" : escaped(value.toString()).replace(",", "\\,"))
                .collect(Collectors.joining(",")) + "]";
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("[", "\\[");
    }
}
