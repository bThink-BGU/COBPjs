package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.model.BEvent;
import il.ac.bgu.cs.bp.bpjs.model.eventsets.EventSet;

import java.util.Objects;
import java.util.Set;

/**
 * The interrupt set of a live copy: the events its b-thread gave, and the event in whose step the live copy ends.
 * BPjs asks for the latter right after the step, on the thread that ran it.
 */
final class LiveCopyInterrupt implements EventSet {

    private static final long serialVersionUID = 1L;

    /** The event of the last step of this thread and the live copies that end with it, if there are any. */
    private static final ThreadLocal<Ending> ENDING = new ThreadLocal<>();

    private static final class Ending {
        private final BEvent event;
        private final Set<String> liveCopyNames;

        private Ending(BEvent event, Set<String> liveCopyNames) {
            this.event = event;
            this.liveCopyNames = liveCopyNames;
        }
    }

    /** Without BPjs's fork prefixes, so that the forks of a live copy end with it. */
    private final String liveCopyName;

    /** What the b-thread asked to be interrupted by. */
    private final EventSet own;

    LiveCopyInterrupt(String liveCopyName, EventSet own) {
        this.liveCopyName = liveCopyName;
        this.own = own;
    }

    /** No live copy ends until {@link #end} is called. */
    static void clearEnding() {
        ENDING.remove();
    }

    /** Makes the named live copies end with this event: this instance, not an equal one. */
    static void end(BEvent event, Set<String> liveCopyNames) {
        ENDING.set(new Ending(event, liveCopyNames));
    }

    @Override
    public boolean contains(BEvent event) {
        Ending ending = ENDING.get();
        return ending != null && ending.event == event && ending.liveCopyNames.contains(liveCopyName)
                || own.contains(event);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LiveCopyInterrupt)) {
            return false;
        }
        LiveCopyInterrupt set = (LiveCopyInterrupt) other;
        return liveCopyName.equals(set.liveCopyName) && Objects.equals(own, set.own);
    }

    @Override
    public int hashCode() {
        return Objects.hash(liveCopyName, own);
    }

    @Override
    public String toString() {
        return "[LiveCopyInterrupt: " + liveCopyName + ", " + own + "]";
    }
}
