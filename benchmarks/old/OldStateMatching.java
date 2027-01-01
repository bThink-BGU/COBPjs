package il.ac.bgu.cs.bp.bpjs.context.benchmark;

import il.ac.bgu.cs.bp.bpjs.analysis.DfsBProgramVerifier;
import il.ac.bgu.cs.bp.bpjs.analysis.VerificationResult;
import il.ac.bgu.cs.bp.bpjs.context.ContextBProgram;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.model.ResourceBProgram;

/**
 * Whether the verification of the old implementation recognises states it has visited: prints the states and
 * edges of three small programs, and of the first two also without the context layer. Like OldBenchmark, it is
 * compiled and run only in a worktree of the deprecated-master branch; see README.md next to this file.
 */
public final class OldStateMatching {

    private OldStateMatching() {
    }

    public static void main(String[] args) throws Exception {
        String independent = "StateMatching/independent.js";
        String cycle = "StateMatching/cycle.js";
        verify("independent, with the context layer", new ContextBProgram(independent), 50);
        verify("independent, plain BPjs", plain(independent), 50);
        verify("cycle, with the context layer", new ContextBProgram(cycle), 50);
        verify("cycle, plain BPjs", plain(cycle), 50);
        ContextBProgram ring = new ContextBProgram("Benchmark/ring.js");
        ring.putInGlobalScope("ROOMS", 5);
        verify("ring, 5 rooms", ring, 2000);
    }

    /** The program without the context layer, with the functions the programs use defined. */
    private static BProgram plain(String resource) {
        BProgram bprog = new ResourceBProgram(resource);
        bprog.prependSource("function bthread(name, fn) { bp.registerBThread(name, fn) }\n"
                + "function sync(statement) { return bp.sync(statement) }\n"
                + "function Event(name) { return bp.Event(name) }");
        return bprog;
    }

    private static void verify(String name, BProgram bprog, long maxTraceLength) throws Exception {
        DfsBProgramVerifier verifier = new DfsBProgramVerifier();
        verifier.setMaxTraceLength(maxTraceLength);
        VerificationResult result = verifier.verify(bprog);
        System.out.println(name + " (trace limit " + maxTraceLength + "): states " + result.getScannedStatesCount()
                + ", edges " + result.getScannedEdgesCount()
                + (result.isViolationFound() ? ", violation: " + result.getViolation().orElseThrow() : ", no violation"));
    }
}