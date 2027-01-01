package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.BPjs;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.ResourceBProgram;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** A b-program of JS resources with a context. Closing it releases the context's database. */
public class ContextBProgram extends ResourceBProgram implements AutoCloseable {

    /** The store key that holds the context; b-threads may not write it. */
    public static final String STORE_KEY = "COBP.context";

    private static final List<String> LIBRARIES = List.of("base.js", "context.js");

    /** The ctx_proxy of each installed b-program. */
    private static final Map<BProgram, ContextJsProxy> PROXIES = Collections.synchronizedMap(new WeakHashMap<>());

    /** The storage modification strategy that was installed in each b-program. */
    private static final Map<BProgram, ContextStorageStrategy> STRATEGIES =
            Collections.synchronizedMap(new WeakHashMap<>());

    static {
        BPjs.registerStubberFactory(ContextProxyStubber::new);
        BPjs.registerStubberFactory(ContextImageStubber::forProgram);
    }

    private final ContextEngine engine;

    public ContextBProgram(String aResourceName) {
        this(Collections.singletonList(aResourceName));
    }

    public ContextBProgram(String... resourceNames) {
        this(List.of(resourceNames));
    }

    public ContextBProgram(Collection<String> someResourceNames) {
        this(someResourceNames, String.join("+", someResourceNames));
    }

    public ContextBProgram(Collection<String> someResourceNames, String aName) {
        super(withLibraries(someResourceNames), aName, null);
        engine = install(this, false);
    }

    /**
     * Attaches the context layer to any b-program that has not been set up yet.
     * <p>
     * The context sets a storage modification strategy, which applies the effects, keeps the live copies and
     * keeps b-threads from writing the store key {@value #STORE_KEY}. So a b-program that already has a strategy
     * of its own is refused, and on a plain {@link BProgram} the strategy must not be replaced afterwards. The
     * context starts when the setup has run the program's sources, including those appended before the setup.
     *
     * @param addLibrarySources whether to prepend {@code base.js} and {@code context.js}; false if the program's
     *                          sources include them.
     * @return the engine of the context, which the caller closes.
     * @throws IllegalStateException if the b-program is set up, has the context already, or has a storage
     *                               modification strategy other than BPjs's default.
     */
    public static ContextEngine install(BProgram bprog, boolean addLibrarySources) {
        if (bprog.getGlobalScope() != null) {
            throw new IllegalStateException("The context must be installed before the b-program is set up");
        }
        if (PROXIES.containsKey(bprog)) {
            throw new IllegalStateException("The context is already installed in this b-program");
        }
        if (bprog.getStorageModificationStrategy() != StorageModificationStrategy.PASSTHROUGH) {
            throw new IllegalStateException("The b-program has a StorageModificationStrategy of its own, which"
                    + " the context would replace: the context sets one, which keeps b-threads from writing its"
                    + " store key");
        }
        ContextEngine engine = new ContextEngine();
        ContextStorageStrategy strategy = new ContextStorageStrategy(engine);
        ContextJsProxy proxy = new ContextJsProxy(engine, bprog, strategy);
        PROXIES.put(bprog, proxy);
        STRATEGIES.put(bprog, strategy);
        bprog.setStorageModificationStrategy(strategy);
        bprog.putInGlobalScope("ctx_proxy", proxy);
        if (addLibrarySources) {
            LIBRARIES.forEach(library -> bprog.prependSource(source(library)));
        }
        // the start is appended during the setup, so that it runs after the sources appended until then
        bprog.prependSource("ctx_proxy.startAfterSources()");
        return engine;
    }

    /** The engine of a b-program the context was installed in, or null. */
    static ContextEngine engineOf(BProgram bprog) {
        ContextJsProxy proxy = PROXIES.get(bprog);
        return proxy == null ? null : proxy.engine;
    }

    static ContextJsProxy proxyOf(BProgram bprog) {
        return PROXIES.get(bprog);
    }

    public ContextEngine getEngine() {
        return engine;
    }

    /**
     * Whether serialized snapshots carry the context in full, so that another b-program of the same program
     * can read them, rather than a reference that only this one can resolve. Off by default.
     * <p>
     * A b-program that reads a portable snapshot must be started, with {@code setup().start(...)}, before
     * the snapshot is continued.
     */
    public void setPortableSnapshots(boolean portable) {
        engine.setPortableSnapshots(portable);
    }

    @Override
    public void close() {
        engine.close();
    }

    @Override
    public void setStorageModificationStrategy(StorageModificationStrategy storageModificationStrategy) {
        requireOwnStrategy(this, storageModificationStrategy);
        super.setStorageModificationStrategy(storageModificationStrategy);
    }

    /**
     * Accepts only the strategy that was installed in the b-program: it applies the effects and keeps the
     * context's rules about the store.
     *
     * @throws IllegalStateException         if it is the context's strategy of another b-program.
     * @throws UnsupportedOperationException if it is any other strategy.
     */
    static void requireOwnStrategy(BProgram bprog, StorageModificationStrategy strategy) {
        if (strategy == STRATEGIES.get(bprog)) {
            return;
        }
        if (strategy instanceof ContextStorageStrategy) {
            throw new IllegalStateException("The StorageModificationStrategy is the one of another b-program,"
                    + " and would apply the effects with that b-program's context engine");
        }
        throw new UnsupportedOperationException(
                "Cannot change the StorageModificationStrategy of a contextual b-program");
    }

    private static Collection<String> withLibraries(Collection<String> resourceNames) {
        List<String> all = new ArrayList<>(LIBRARIES);
        all.addAll(resourceNames);
        return all;
    }

    private static String source(String resource) {
        try (InputStream in = ContextBProgram.class.getResourceAsStream("/" + resource)) {
            if (in == null) {
                throw new IllegalStateException("Resource '" + resource + "' not found");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}