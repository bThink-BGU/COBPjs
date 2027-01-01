package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.model.ResourceBProgram;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * A contextual b-program of exactly the given resources. It does not add the libraries itself, so the resources
 * start with {@code base.js} and {@code context.js}, or with copies of them that a debugger can stop in.
 */
public class DebuggableContextBProgram extends ResourceBProgram implements AutoCloseable {

    private final ContextEngine engine;

    public DebuggableContextBProgram(String aResourceName) {
        this(Collections.singletonList(aResourceName));
    }

    public DebuggableContextBProgram(String... resourceNames) {
        this(List.of(resourceNames));
    }

    public DebuggableContextBProgram(Collection<String> someResourceNames) {
        this(someResourceNames, String.join("+", someResourceNames));
    }

    public DebuggableContextBProgram(Collection<String> someResourceNames, String aName) {
        super(someResourceNames, aName, null);
        engine = ContextBProgram.install(this, false);
    }

    public ContextEngine getEngine() {
        return engine;
    }

    /** As {@link ContextBProgram#setPortableSnapshots}. */
    public void setPortableSnapshots(boolean portable) {
        engine.setPortableSnapshots(portable);
    }

    @Override
    public void close() {
        engine.close();
    }

    @Override
    public void setStorageModificationStrategy(StorageModificationStrategy storageModificationStrategy) {
        ContextBProgram.requireOwnStrategy(this, storageModificationStrategy);
        super.setStorageModificationStrategy(storageModificationStrategy);
    }
}
