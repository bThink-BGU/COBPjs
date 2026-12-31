package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.BProgramJsProxy;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.MapProxy;

/** Finds the context a read should use on the calling thread. */
final class ContextAccess {

    private static final ThreadLocal<ContextEngine.EffectSession> EFFECT_SESSION = new ThreadLocal<>();

    /** The image after the effect, while the hook removes live copies on this thread. */
    private static final ThreadLocal<ContextImage> REMOVAL_IMAGE = new ThreadLocal<>();

    private ContextAccess() {
    }

    /**
     * The image in the store of the b-thread running on this thread, or, in the interrupt handler of a live
     * copy whose result left the context, the image it left.
     */
    @SuppressWarnings("unchecked")
    static ContextImage currentImage() {
        ContextImage removal = REMOVAL_IMAGE.get();
        if (removal != null) {
            return removal;
        }
        MapProxy<String, Object> store = BProgramJsProxy.getCurrentChanges();
        if (store == null) {
            throw new BPjsRuntimeException("The context can be read only from a b-thread or an effect");
        }
        Object image = store.get(ContextBProgram.STORE_KEY);
        if (!(image instanceof ContextImage)) {
            throw ContextStorageStrategy.reservedKey();
        }
        return (ContextImage) image;
    }

    /** The session of the effect running on this thread, or null. */
    static ContextEngine.EffectSession currentEffectSession() {
        return EFFECT_SESSION.get();
    }

    /** Whether currentImage() would give an image. */
    static boolean hasImage() {
        return REMOVAL_IMAGE.get() != null || BProgramJsProxy.getCurrentChanges() != null;
    }

    /** Removes live copies, whose interrupt handlers then read the given image. */
    static void duringRemovals(ContextImage image, Runnable removals) {
        ContextImage previous = REMOVAL_IMAGE.get();
        REMOVAL_IMAGE.set(image);
        try {
            removals.run();
        } finally {
            if (previous == null) {
                REMOVAL_IMAGE.remove();
            } else {
                REMOVAL_IMAGE.set(previous);
            }
        }
    }

    /** Runs an effect body, during which reads on this thread go to its session. */
    static void duringEffect(ContextEngine.EffectSession session, Runnable body) {
        EFFECT_SESSION.set(session);
        try {
            body.run();
        } finally {
            EFFECT_SESSION.remove();
        }
    }
}