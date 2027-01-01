package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.BPjs;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.BProgramJsProxy;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.MapProxy;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.StorageConsolidationResult;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Applies the effect of each selected event to the context image in the store, and rejects b-thread writes to
 * the store key that holds it. {@link ContextHook} keeps the live copies in line with the result.
 */
final class ContextStorageStrategy implements StorageModificationStrategy {

    private final ContextEngine engine;
    private final EffectStep step;

    ContextStorageStrategy(ContextEngine engine, EffectStep step) {
        this.engine = engine;
        this.step = step;
    }

    static BPjsRuntimeException reservedKey() {
        return new BPjsRuntimeException("B-threads may not write the store key " + ContextBProgram.STORE_KEY);
    }

    /**
     * The modification that stores the image after the event's effect, or none if that image is the stored one.
     * A failed effect throws and changes nothing; a failed assertion in it is left for the hook to throw.
     */
    @Override
    public StorageConsolidationResult.Success eventSelected(BEvent event, BProgramSyncSnapshot bpss) {
        step.clear();
        ContextImage stored = (ContextImage) bpss.getDataStore().get(ContextBProgram.STORE_KEY);
        ContextImage before = engine.adopt(stored);
        ContextImage after = before;
        if (engine.hasEffect(event.getName())) {
            try {
                after = applyEffect(before, event, bpss);
            } catch (BPjsRuntimeException e) {
                // a failed bp.ASSERT is a violation of the program's requirements, not an error in the effect
                FailedAssertionException failedAssertion = failedAssertionIn(e);
                if (failedAssertion == null) {
                    throw e;
                }
                step.set(new EffectStep.Outcome(event, before, before, failedAssertion));
                return new StorageConsolidationResult.Success(Map.of());
            }
        }
        step.set(new EffectStep.Outcome(event, before, after, null));
        return new StorageConsolidationResult.Success(after == stored
                ? Map.of()
                : Map.of(ContextBProgram.STORE_KEY, new MapProxy.PutValue<Object>(after)));
    }

    @Override
    public StorageConsolidationResult.Success incomingModifications(StorageConsolidationResult.Success modifications,
            BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
        if (modifications.getUpdates().containsKey(ContextBProgram.STORE_KEY)) {
            throw reservedKey();
        }
        return modifications;
    }

    private static FailedAssertionException failedAssertionIn(Throwable error) {
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof FailedAssertionException) {
                return (FailedAssertionException) cause;
            }
        }
        return null;
    }

    private ContextImage applyEffect(ContextImage image, BEvent selected, BProgramSyncSnapshot bpss) {
        BProgram bprog = bpss.getBProgram();
        try (Context context = BPjs.enterRhinoContext()) {
            Scriptable globalScope = globalScope(bpss);
            // refuses bp.store to the effect; restored, as the effect may run another b-program
            BProgram outer = BProgramJsProxy.setHookedProgram(bprog);
            try {
                // seeds in the event data show the image before the effect, which the engine has the results of
                return ContextAccess.applyingEffectTo(image, () -> engine.applyEffect(image, selected.getName(),
                        ContextJsProxy.params(selected.getData()),
                        session -> ContextAccess.duringEffect(session,
                                () -> callJs(session, selected, globalScope))));
            } finally {
                BProgramJsProxy.setHookedProgram(outer);
            }
        }
    }

    /** The global scope of the b-threads, which for copied b-threads is not the program's. */
    private static Scriptable globalScope(BProgramSyncSnapshot bpss) {
        if (bpss.getBThreadSnapshots().isEmpty()) {
            return bpss.getBProgram().getGlobalScope();
        }
        Scriptable scope = bpss.getBThreadSnapshots().iterator().next().getScope();
        while (scope.getParentScope() != null) {
            scope = scope.getParentScope();
        }
        return scope;
    }

    private static void callJs(ContextEngine.EffectSession session, BEvent selected, Scriptable globalScope) {
        // The effect gets a copy of the event: the event itself is part of b-threads' sync statements and of
        // stored states, which must not change with what the effect does to it.
        Object original = selected.getData();
        Object data = original instanceof NativeObject || original instanceof NativeArray
                ? call(globalScope, "__cobp_copy__", original)
                : original;
        // A subclass of BEvent has members that a copy would lack, so it is passed as it is if its data is.
        BEvent given = data == original && selected.getClass() != BEvent.class
                ? selected
                : new BEvent(selected.getName(), data);
        call(globalScope, "__cobp_effect__",
                selected.getName(),
                Context.javaToJS(new EffectDbProxy(session), globalScope),
                Context.javaToJS(given, globalScope));
    }

    private static Object call(Scriptable globalScope, String function, Object... arguments) {
        Function dispatcher = (Function) ScriptableObject.getProperty(globalScope, function);
        return dispatcher.call(Context.getCurrentContext(), globalScope, globalScope, arguments);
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
