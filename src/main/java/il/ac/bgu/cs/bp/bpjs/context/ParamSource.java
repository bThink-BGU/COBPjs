package il.ac.bgu.cs.bp.bpjs.context;

/** Gives the values of a statement's {@code :name} parameters. */
@FunctionalInterface
interface ParamSource {

    /** @throws IllegalArgumentException if the path cannot be resolved. */
    Object resolve(String path);

    ParamSource NONE = path -> {
        throw new IllegalArgumentException("no parameters given, but SQL uses :" + path);
    };
}
