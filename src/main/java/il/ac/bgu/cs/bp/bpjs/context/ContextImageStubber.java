package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.bprogramio.SerializationStubber;
import il.ac.bgu.cs.bp.bpjs.bprogramio.StreamObjectStub;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;

import java.util.Set;
import java.util.UUID;

/**
 * Passes context images by reference through the copies BPjs makes of its states: the stream holds the
 * image's id in the engine's registry, so a copy costs the same however large the context is, and equal
 * contexts are written as equal bytes. With portable snapshots on, images are written in full instead.
 * <p>
 * Ids are positions in one engine's registry, so a stub also names its engine, and no other engine resolves
 * it to an image of its own.
 */
final class ContextImageStubber implements SerializationStubber {

    private static final String ID = "cobp-context-image";

    /** What a stub holds. */
    private static final class Reference implements java.io.Serializable {

        private static final long serialVersionUID = 1L;

        private final UUID engine;
        private final long image;

        private Reference(UUID engine, long image) {
            this.engine = engine;
            this.image = image;
        }
    }

    /** Null if the b-program has no context, in which case there is nothing to stub. */
    private final ContextEngine engine;

    private ContextImageStubber(ContextEngine engine) {
        this.engine = engine;
    }

    /** The stubber of one b-program; without a context it stubs no class. */
    static SerializationStubber forProgram(BProgram bprog) {
        return new ContextImageStubber(bprog == null ? null : ContextBProgram.engineOf(bprog));
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    @SuppressWarnings("rawtypes")
    public Set<Class> getClasses() {
        return engine == null ? Set.of() : Set.of(ContextImage.class);
    }

    @Override
    public boolean canStub(Object in) {
        return !engine.isPortableSnapshots();
    }

    @Override
    public StreamObjectStub stubFor(Object in) {
        // adopted first: an image that was read in full may not have been used yet
        long id = engine.idOf(engine.adopt((ContextImage) in));
        return new StreamObjectStub(ID, new Reference(engine.identity(), id));
    }

    @Override
    public Object objectFor(StreamObjectStub stub) {
        Reference reference = (Reference) stub.getData();
        if (engine == null || !engine.identity().equals(reference.engine)) {
            throw new BPjsRuntimeException("The snapshot refers to a context image that this b-program does not"
                    + " have. A snapshot that another b-program reads must be written after"
                    + " setPortableSnapshots(true).");
        }
        return engine.byId(reference.image);
    }
}
