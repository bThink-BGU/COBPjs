package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.BProgramJsProxy;
import il.ac.bgu.cs.bp.bpjs.execution.jsproxy.MapProxy;

import java.util.function.Supplier;

/** Finds the context image or effect session that a read on the calling thread should use. */
final class ContextAccess {

    private static final ThreadLocal<ContextEngine.EffectSession> EFFECT_SESSION = new ThreadLocal<>();

    /** The image an effect is applied to, while it is applied on this thread. */
    private static final ThreadLocal<ContextImage> EFFECT_IMAGE = new ThreadLocal<>();

    private ContextAccess() {
    }

    /**
     * The image in the store of the b-thread or interrupt handler running on this thread; a handler's store has
     * the image after the event's effect. While an effect is applied, it is the image before the effect, which is
     * what a seed shows then. During an effect, ctx.runQuery does not read it: in a function effect it reads the
     * effect's session, and in an SQL effect it is refused.
     */
    @SuppressWarnings("unchecked")
    static ContextImage currentImage() {
        ContextImage beforeEffect = EFFECT_IMAGE.get();
        if (beforeEffect != null) {
            return beforeEffect;
        }
        MapProxy<String, Object> store = BProgramJsProxy.getCurrentChanges();
        if (store == null) {
            throw new BPjsRuntimeException("The context can be read only from a b-thread, an interrupt handler or an effect");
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

    /** Whether an SQL effect is being applied on this thread: an effect that has no session. */
    static boolean isApplyingSqlEffect() {
        return EFFECT_IMAGE.get() != null && EFFECT_SESSION.get() == null;
    }

    /** Whether currentImage() would give an image. */
    static boolean hasImage() {
        return EFFECT_IMAGE.get() != null || BProgramJsProxy.getCurrentChanges() != null;
    }

    /** Applies an effect to an image; see {@link #currentImage()}. */
    static <T> T applyingEffectTo(ContextImage image, Supplier<T> effect) {
        EFFECT_IMAGE.set(image);
        try {
            return effect.get();
        } finally {
            EFFECT_IMAGE.remove();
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