package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsRuntimeException;
import il.ac.bgu.cs.bp.bpjs.model.BProgramSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.BThreadSyncSnapshot;
import il.ac.bgu.cs.bp.bpjs.model.StorageConsolidationResult;
import il.ac.bgu.cs.bp.bpjs.model.StorageModificationStrategy;

import java.util.Set;

/** Rejects b-thread writes to the store key that holds the context. */
final class ContextStorageStrategy implements StorageModificationStrategy {

    static BPjsRuntimeException reservedKey() {
        return new BPjsRuntimeException("B-threads may not write the store key " + ContextBProgram.STORE_KEY);
    }

    @Override
    public StorageConsolidationResult.Success incomingModifications(StorageConsolidationResult.Success modifications,
            BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
        if (modifications.getUpdates().containsKey(ContextBProgram.STORE_KEY)) {
            throw reservedKey();
        }
        return modifications;
    }

    @Override
    public StorageConsolidationResult resolve(StorageConsolidationResult.Conflict conflict,
            BProgramSyncSnapshot bpss, Set<BThreadSyncSnapshot> nextRoundBThreads) {
        return conflict;
    }
}