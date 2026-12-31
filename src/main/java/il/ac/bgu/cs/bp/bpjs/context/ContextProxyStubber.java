package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.bprogramio.SerializationStubber;
import il.ac.bgu.cs.bp.bpjs.bprogramio.StreamObjectStub;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;

import java.util.Set;

/**
 * Keeps ctx_proxy out of serialized snapshots. It is part of the global scope, which BPjs copies, and it
 * belongs to the b-program rather than to any of its states.
 */
final class ContextProxyStubber implements SerializationStubber {

    private static final String ID = "cobp-context-proxy";

    private final BProgram bprog;

    ContextProxyStubber(BProgram bprog) {
        this.bprog = bprog;
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    @SuppressWarnings("rawtypes")
    public Set<Class> getClasses() {
        return Set.of(ContextJsProxy.class);
    }

    @Override
    public StreamObjectStub stubFor(Object in) {
        return new StreamObjectStub(ID, null);
    }

    @Override
    public Object objectFor(StreamObjectStub stub) {
        return ContextBProgram.proxyOf(bprog);
    }
}