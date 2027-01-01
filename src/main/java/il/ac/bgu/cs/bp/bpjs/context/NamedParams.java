package il.ac.bgu.cs.bp.bpjs.context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A statement whose {@code :name} parameters were turned into JDBC {@code ?} parameters.
 * A name starts with a letter or {@code _} and may continue with {@code .}-separated segments
 * (e.g. {@code :from.row}).
 */
final class NamedParams {

    private final String jdbcSql;
    private final List<String> paths;

    private NamedParams(String jdbcSql, List<String> paths) {
        this.jdbcSql = jdbcSql;
        this.paths = paths;
    }

    static NamedParams parse(String statement) {
        StringBuilder sql = new StringBuilder();
        List<String> paths = new ArrayList<>();
        for (SqlText.Segment segment : SqlText.segments(statement)) {
            String text = statement.substring(segment.start, segment.end);
            if (segment.kind == SqlText.Kind.CODE) {
                replaceParams(text, sql, paths);
            } else {
                sql.append(text);
            }
        }
        return new NamedParams(sql.toString(), Collections.unmodifiableList(paths));
    }

    private static void replaceParams(String code, StringBuilder sql, List<String> paths) {
        int i = 0;
        while (i < code.length()) {
            if (code.startsWith("::", i)) { // a cast
                sql.append("::");
                i += 2;
            } else if (code.charAt(i) == ':' && i + 1 < code.length() && SqlText.isWordStart(code.charAt(i + 1))) {
                int end = pathEnd(code, i + 1);
                paths.add(code.substring(i + 1, end));
                sql.append('?');
                i = end;
            } else {
                sql.append(code.charAt(i));
                i++;
            }
        }
    }

    /** The position after the parameter name, dots included, that starts at {@code from}. */
    static int pathEnd(String code, int from) {
        int end = SqlText.wordEnd(code, from);
        while (end < code.length() && code.charAt(end) == '.' && SqlText.wordEnd(code, end + 1) > end + 1) {
            end = SqlText.wordEnd(code, end + 1);
        }
        return end;
    }

    /** The statement with every parameter replaced by {@code ?}. */
    String jdbcSql() {
        return jdbcSql;
    }

    /** The parameter names, in order of appearance. */
    List<String> paths() {
        return paths;
    }
}
