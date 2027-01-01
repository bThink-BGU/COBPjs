/*
 * The MIT License
 *
 * Copyright 2018 michael.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package il.ac.bgu.cs.bp.bpjs.context;

import il.ac.bgu.cs.bp.bpjs.analysis.*;
import il.ac.bgu.cs.bp.bpjs.analysis.listeners.PrintDfsVerifierListener;
import il.ac.bgu.cs.bp.bpjs.analysis.violations.Violation;
import il.ac.bgu.cs.bp.bpjs.exceptions.BPjsCodeEvaluationException;
import il.ac.bgu.cs.bp.bpjs.model.BProgram;
import il.ac.bgu.cs.bp.bpjs.execution.BProgramRunner;
import il.ac.bgu.cs.bp.bpjs.execution.listeners.PrintBProgramRunnerListener;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.EventSelectionStrategy;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.LoggingEventSelectionStrategyDecorator;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.PrioritizedBSyncEventSelectionStrategy;
import il.ac.bgu.cs.bp.bpjs.model.eventselection.SimpleEventSelectionStrategy;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Scriptable;

/**
 * This is a console application for running BPjs files. Source files are passed
 * as arguments at the command line. Program events and log are printed to
 * {@link java.lang.System#out}.
 *
 * @author michael
 */
public class CliRunner {

    /** The switches that the parser knows; the usage text lists each of them. */
    enum Option {
        STDIN("-"),
        VERBOSE("-v"),
        VERIFY("--verify"),
        LIVENESS("--liveness"),
        FULL_STATE_STORAGE("--full-state-storage"),
        MAX_TRACE_LENGTH("--max-trace-length", true),
        SYNC_PRIORITY_ESS("--use_sync_priority_ess");

        private final String flag;
        private final boolean takesValue;

        Option(String flag) {
            this(flag, false);
        }

        Option(String flag, boolean takesValue) {
            this.flag = flag;
            this.takesValue = takesValue;
        }

        /** The option as the usage text writes it. */
        String usageName() {
            return takesValue ? flag + "=<value>" : flag;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printUsageAndExit();
        }
        BProgram bpp = new BProgram("BPjs") {
            @Override
            protected void setupProgramScope(Scriptable scope) {
                for (String arg : args) {
                    if (arg.equals(Option.STDIN.flag)) {
                        println(" [READ] stdin");
                        try {
                            evaluate(System.in, "stdin", Context.getCurrentContext());
                        } catch (RhinoException ee) {
                            logScriptExceptionAndQuit(ee, arg);
                        } catch (BPjsCodeEvaluationException ee) {
                            logScriptExceptionAndQuit(ee, arg);
                        }
                    } else {
                        if (!arg.startsWith("-")) {
                            Path inFile = Paths.get(arg);
                            println(" [READ] %s", inFile.toAbsolutePath().toString());
                            if (!Files.exists(inFile)) {
                                println("File %s does not exit", inFile.toAbsolutePath().toString());
                                System.exit(-2);
                            }
                            try (InputStream in = Files.newInputStream(inFile)) {
                                evaluate(in, arg, Context.getCurrentContext());
                            } catch (RhinoException ee) {
                                logScriptExceptionAndQuit(ee, arg);
                            } catch (BPjsCodeEvaluationException ee) {
                                logScriptExceptionAndQuit(ee, arg);
                            } catch (IOException ex) {
                                println("Exception while processing " + arg + ": " + ex.getMessage());
                                Logger.getLogger(CliRunner.class.getName()).log(Level.SEVERE, null, ex);
                            }
                        }
                    }
                    println(" [ OK ] %s", arg);
                }
            }

            private void logScriptExceptionAndQuit(RhinoException ee, String arg) {
                println("Error in source %s:", arg);
                println(ee.details());
                println("line: " + ee.lineNumber() + ":" + ee.columnNumber());
                println("source: " + ee.lineSource());
                System.exit(-3);
            }

            private void logScriptExceptionAndQuit(BPjsCodeEvaluationException ee, String arg) {
                println("Error in source %s:", arg);
                if (ee.getCause() instanceof RhinoException) {
                    logScriptExceptionAndQuit((RhinoException) ee.getCause(), arg);
                } else {
                    println(ee.getMessage());
                }
                System.exit(-3);
            }
        };

        ContextEngine engine = ContextBProgram.install(bpp, true);
        try {
            EventSelectionStrategy ess = new SimpleEventSelectionStrategy();
            if (switchPresent(Option.SYNC_PRIORITY_ESS, args)) {
                ess = new PrioritizedBSyncEventSelectionStrategy();
            }
            if (switchPresent(Option.VERIFY, args)) {
                bpp.setEventSelectionStrategy(ess);
                DfsBProgramVerifier vfr = new DfsBProgramVerifier();
                vfr.setDebugMode(switchPresent(Option.VERBOSE, args));
                vfr.setProgressListener(new PrintDfsVerifierListener());

                if (switchPresent(Option.FULL_STATE_STORAGE, args)) {
                    println("Using full state storage");
                    vfr.setVisitedStateStore(new BThreadSnapshotVisitedStateStore());
                } else {
                    vfr.setVisitedStateStore(new BProgramSnapshotVisitedStateStore());
                }
                if (switchPresent(Option.LIVENESS, args)) {
                    vfr.addInspection(ExecutionTraceInspections.HOT_SYSTEM);
                    vfr.addInspection(ExecutionTraceInspections.HOT_BTHREADS);
                    vfr.addInspection(ExecutionTraceInspections.HOT_TERMINATIONS);
                }
                String maxDepthStr = keyForValue(Option.MAX_TRACE_LENGTH, args);
                if (maxDepthStr != null) {
                    try {
                        long maxDepth = Long.parseLong(maxDepthStr.trim());
                        vfr.setMaxTraceLength(maxDepth);
                    } catch (NumberFormatException nfe) {
                        println("Illegal max trace length value: '" + maxDepthStr + "'.");
                        System.exit(-5);
                    }
                }
                println("Max trace length: " + vfr.getMaxTraceLength());

                if (vfr.getInspections().isEmpty()) {
                    ExecutionTraceInspections.DEFAULT_SET.forEach(vfr::addInspection);
                }
                println("Inspections:");
                vfr.getInspections().forEach(ins -> println(" * " + ins.title()));

                try {
                    println("Starting verification");
                    VerificationResult res = vfr.verify(bpp);
                    println("Verification completed.");

                    if (res.getViolation().isPresent()) {
                        Violation vio = res.getViolation().get();
                        println("Found Violation:");
                        println(vio.describe());

                        println("Counter example trace:");
                        vio.getCounterExampleTrace().getNodes().stream()
                                .map(n -> n.getEvent())
                                .filter(Optional::isPresent)
                                .map(Optional::get)
                                .forEach(evt -> println(evt.toString()));

                    } else {
                        println("No violations found");
                    }

                    println("General statistics:");
                    println(String.format("Time:\t%,d (msec)", res.getTimeMillies()));
                    println(String.format("States scanned:\t%,d", res.getScannedStatesCount()));
                    println(String.format("Edges scanned:\t%,d", res.getScannedEdgesCount()));


                } catch (Exception e) {
                    println("!! Exception during verifying the program: " + e.getMessage());
                    println("!! Stack trace:");
                    e.printStackTrace(System.out);
                }

            } else {
                if (switchPresent(Option.VERBOSE, args))
                    ess = new LoggingEventSelectionStrategyDecorator(ess);
                bpp.setEventSelectionStrategy(ess);
                BProgramRunner bpr = new BProgramRunner(bpp);
                if (!switchPresent(Option.VERBOSE, args)) {
                    bpr.addListener(new PrintBProgramRunnerListener());
                }

                bpr.run();
            }
        } finally {
            engine.close();
        }
    }

    /**
     * @return {@code true} iff the passed switch is present in args.
     */
    private static boolean switchPresent(Option aSwitch, String[] args) {
        return Arrays.stream(args).anyMatch(s -> s.trim().equals(aSwitch.flag));
    }

    private static String keyForValue(Option option, String args[]) {
        String aKey = option.flag;
        for (int idx = 0; idx < args.length; idx++) {
            if (args[idx].startsWith(aKey + "=")) {
                String[] comps = args[idx].split("=", 2);
                return comps.length == 2 ? comps[1] : null;
            }
        }
        return null;
    }

    private static void println(String template, String... params) {
        print(template + "\n", params);
    }

    private static void print(String template, String... params) {
        if (params.length == 0) {
            System.out.print(template);
        } else {
            System.out.printf(template, (Object[]) params);
        }
    }

    private static void printUsageAndExit() {
        System.out.print(usage());
        System.exit(-1);
    }

    /** The usage text. It is looked up next to this class, since the BPjs jar has one of its own at the root. */
    static String usage() {
        try (InputStream in = CliRunner.class.getResourceAsStream("RunFile-usage.txt")) {
            if (in == null) {
                throw new IllegalStateException("Cannot find 'RunFile-usage.txt'");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

}
