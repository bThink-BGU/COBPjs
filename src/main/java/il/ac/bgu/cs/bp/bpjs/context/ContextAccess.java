package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.BProgramJsProxy;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.MapProxy;

/** Finds the context a read should use on the calling thread. */
final class ContextAccess {

    private static final ThreadLocal<ContextEngine.EffectSession> EFFECT_SESSION = new ThreadLocal<>();

    private ContextAccess() {
    }

    /** The image in the store of the b-thread running on this thread. */
    @SuppressWarnings("unchecked")
    static ContextImage currentImage() {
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

    /** Whether currentImage() or currentEffectSession() would give something. */
    static boolean canRead() {
        return currentEffectSession() != null || BProgramJsProxy.getCurrentChanges() != null;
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