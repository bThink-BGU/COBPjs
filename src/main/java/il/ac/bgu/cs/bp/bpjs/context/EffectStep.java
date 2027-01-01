package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.execution.tasks.FailedAssertionException;
import il.ac.bgu.cs.bp.bpjs.model.BEvent;

/** Hands what the storage strategy's step of a selected event did over to the hook's step of the same event. */
final class EffectStep {

    /**
     * The images before and after the event's effect, which are the same object if it changed nothing, and the
     * assertion that failed in the effect, or null.
     */
    record Outcome(BEvent event, ContextImage before, ContextImage after,
            FailedAssertionException failedAssertion) {
    }

    private Outcome outcome;

    /** Drops what an earlier step left. */
    void clear() {
        outcome = null;
    }

    void set(Outcome stepOutcome) {
        outcome = stepOutcome;
    }

    /**
     * The outcome for this very event object, which is taken only once.
     *
     * @throws IllegalStateException if the strategy's step did not run for the event.
     */
    Outcome take(BEvent event) {
        Outcome taken = outcome;
        outcome = null;
        if (taken == null || taken.event() != event) {
            throw new IllegalStateException("The storage strategy's step did not run for event " + event.getName()
                    + ": the context's StorageModificationStrategy was replaced or not called");
        }
        return taken;
    }
}