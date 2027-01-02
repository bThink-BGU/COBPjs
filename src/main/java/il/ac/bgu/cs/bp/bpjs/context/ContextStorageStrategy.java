package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.MapProxy;
import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.StorageConsolidationResult;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;
import il.ac.bgu.cs.bp.bpjs.model.SyncStatement;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Applies the effect of each selected event to the context image in the store and keeps a live copy of each
 * contextual b-thread for every result of its query. A live copy ends by being interrupted: its sync statements
 * get a {@link LiveCopyInterrupt}. Rejects b-thread writes to the store key of the image.
 */
final class ContextStorageStrategy implements StorageModificationStrategy {

    /** BPjs names the fork of a b-thread f, a number, $ and the name of the forking b-thread. */
    private static final Pattern FORK_PREFIXES = Pattern.compile("^(?:f\\d+\\$)+");

    private static final String LIVE_COPY_PREFIX = "Live copy: ";

    private final ContextEngine engine;

    /** Whether the b-program has reached the first synchronization of its b-threads. */
    private volatile boolean programStarted;

    ContextStorageStrategy(ContextEngine engine) {
        this.engine = engine;
    }

    /** Puts the first image into the store and starts a live copy for every result it has. */
    void start(BProgram bprog) {
        ContextImage image = engine.start();
        bprog.getStore().put(ContextBProgram.STORE_KEY, image);
        for (ContextEngine.CbtDef cbt : engine.cbts()) {
            QueryResult result = engine.results(image, cbt.query);
            spawn(cbt, result, result.identities(), bprog.getGlobalScope());
        }
    }

    static BPjsRuntimeException reservedKey() {
        return new BPjsRuntimeException("B-threads may not write the store key " + ContextBProgram.STORE_KEY);
    }

    /**
     * Applies the event's effect and, if it changed the context, ends and starts live copies; returns the
     * modification that stores the new image, or none if that image is the stored one. A failed
     * {@code bp.ASSERT} that fails the effect is thrown as it is if the effect was undone, which BPjs reports
     * as a failed assertion, and any other failure of the effect as an error.
     */
    @Override
    public StorageConsolidationResult.Success eventSelected(BEvent event, BProgramSyncSnapshot bpss) {
        // first, so that a step that throws ends no live copy
        LiveCopyInterrupt.clearEnding();
        // setup() alone leaves the b-threads queued in BPjs, and they would start as new ones in this step
        if (!programStarted) {
            throw new IllegalStateException("The b-program was not started. A b-program that continues a snapshot"
                    + " which another b-program wrote must be started first: setup().start(...)");
        }
        ContextImage stored = (ContextImage) bpss.getDataStore().get(ContextBProgram.STORE_KEY);
        ContextImage before = engine.adopt(stored);
        ContextImage after = before;
        if (engine.hasEffect(event.getName())) {
            try {
                after = applyEffect(before, event, bpss);
            } catch (BPjsRuntimeException e) {
                // a suppressed exception tells that undoing the effect failed
                for (Throwable cause = e; cause != null && cause.getSuppressed().length == 0;
                        cause = cause.getCause()) {
                    if (cause instanceof FailedAssertionException) {
                        throw (FailedAssertionException) cause;
                    }
                }
                throw e;
            }
        }
        if (after != before) {
            Set<String> ending = updateLiveCopies(before, after, bpss);
            if (!ending.isEmpty()) {
                // last, as JS that the step runs may run the step of another b-program on this thread
                LiveCopyInterrupt.end(event, ending);
            }
        }
        return new StorageConsolidationResult.Success(after == stored
                ? Map.of()
                : Map.of(ContextBProgram.STORE_KEY, new MapProxy.PutValue<Object>(after)));
    }

    /** Starts the live copies of the new results, and returns the names of those that end. */
    private Set<String> updateLiveCopies(ContextImage before, ContextImage after, BProgramSyncSnapshot bpss) {
        Set<String> ending = new HashSet<>();
        for (ContextEngine.QueryChange change : engine.changes(before, after)) {
            for (ContextEngine.CbtDef cbt : engine.cbtsOf(change.query)) {
                if (cbt.endWithContext) {
                    change.removed.forEach(identity -> ending.add(liveCopyName(cbt.name, identity)));
                }
                spawn(cbt, engine.results(after, cbt.query), change.added, globalScope(bpss));
            }
        }
        return ending;
    }

    private static void spawn(ContextEngine.CbtDef cbt, QueryResult result, List<List<Object>> identities,
            Scriptable globalScope) {
        String[] keyColumns = result.keyColumns().toArray(String[]::new);
        for (List<Object> identity : identities) {
            SeedRow seed = new SeedRow(cbt.query, keyColumns, identity.toArray());
            seed.attach(globalScope);
            call(globalScope, "__cobp_spawn__", liveCopyName(cbt.name, identity), cbt.name, seed);
        }
    }

    @Override
    public StorageConsolidationResult.Success incomingModifications(StorageConsolidationResult.Success modifications,
            BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
        // BPjs calls this or resolve at the end of a start, and of every step after it
        programStarted = true;
        if (modifications.getUpdates().containsKey(ContextBProgram.STORE_KEY)) {
            throw reservedKey();
        }
        // BPjs has checked the interrupt sets for the last step's event; the event is not kept
        LiveCopyInterrupt.clearEnding();
        interruptibleLiveCopies(nextRoundBThreads);
        return modifications;
    }

    /** Called instead of {@link #incomingModifications} if the b-threads' writes conflict; leaves the conflict. */
    @Override
    public StorageConsolidationResult resolve(StorageConsolidationResult.Conflict conflict,
            BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
        programStarted = true;
        LiveCopyInterrupt.clearEnding();
        // the snapshot of a conflict can still be triggered
        interruptibleLiveCopies(nextRoundBThreads);
        return conflict;
    }

    /** Gives every live copy whose sync statement lacks it the interrupt set through which it ends. */
    private static void interruptibleLiveCopies(Set<BThreadSyncSnapshot> bthreads) {
        // this changes the hashes of b-threads in the set; BPjs makes a new set of them
        for (BThreadSyncSnapshot bthread : bthreads) {
            SyncStatement statement = bthread.getSyncStatement();
            // a b-thread that ended, and is here for its store changes, has no statement
            if (statement == null || statement.getInterrupt() instanceof LiveCopyInterrupt) {
                continue;
            }
            String name = bthread.getName();
            if (name.startsWith("f")) {
                name = FORK_PREFIXES.matcher(name).replaceFirst("");
            }
            if (name.startsWith(LIVE_COPY_PREFIX)) {
                bthread.setSyncStatement(statement.interrupt(new LiveCopyInterrupt(name, statement.getInterrupt())));
            }
        }
    }

    private ContextImage applyEffect(ContextImage image, BEvent selected, BProgramSyncSnapshot bpss) {
        Scriptable globalScope = globalScope(bpss);
        // seeds in the event data show the image before the effect, which the engine has the results of
        return ContextAccess.applyingEffectTo(image, () -> engine.applyEffect(image, selected.getName(),
                ContextJsProxy.params(selected.getData()),
                session -> ContextAccess.duringEffect(session, () -> callJs(session, selected, globalScope))));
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
     * The name of the live copy of a contextual b-thread for one result. Live copies are ended by name, so no
     * two may get the same one: a backslash, {@code [} and, in identity values, a comma are escaped with a
     * backslash, and SQL NULL is written {@code \N}, unlike any string.
     */
    static String liveCopyName(String cbtName, List<Object> identity) {
        return LIVE_COPY_PREFIX + escaped(cbtName) + " [" + identity.stream()
                .map(value -> value == null ? "\\N" : escaped(value.toString()).replace(",", "\\,"))
                .collect(Collectors.joining(",")) + "]";
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("[", "\\[");
    }
}
