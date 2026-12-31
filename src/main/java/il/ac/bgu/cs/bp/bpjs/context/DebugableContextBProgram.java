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
public class DebugableContextBProgram extends ResourceBProgram {

    public DebugableContextBProgram(String aResourceName) {
        this(Collections.singletonList(aResourceName));
    }

    public DebugableContextBProgram(String... resourceNames) {
        this(List.of(resourceNames));
    }

    public DebugableContextBProgram(Collection<String> someResourceNames) {
        this(someResourceNames, String.join("+", someResourceNames));
    }

    public DebugableContextBProgram(Collection<String> someResourceNames, String aName) {
        super(someResourceNames, aName, null);
        ContextBProgram.install(this, false);
    }

    @Override
    public void setStorageModificationStrategy(StorageModificationStrategy storageModificationStrategy) {
        // the context has rules about the store, which another strategy would not keep
        if (!(storageModificationStrategy instanceof ContextStorageStrategy)) {
            throw new UnsupportedOperationException(
                    "Cannot change the StorageModificationStrategy in DebugableContextBProgram");
        }
        super.setStorageModificationStrategy(storageModificationStrategy);
    }
}
