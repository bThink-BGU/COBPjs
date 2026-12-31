package il.ac.bgu.cs.bp.bpjs.context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure functions over SQL text. All of them are aware of string literals
 * ({@code '...'}), quoted identifiers ({@code "..."}) and comments
 * ({@code -- ...} and {@code /* ... *}{@code /}).
 */
final class SqlText {

    enum Kind { CODE, STRING, QUOTED, COMMENT }

    /** A stretch of SQL text, from {@code start} (inclusive) to {@code end} (exclusive), delimiters included. */
    static final class Segment {
        final Kind kind;
        final int start;
        final int end;

        private Segment(Kind kind, int start, int end) {
            this.kind = kind;
            this.start = start;
            this.end = end;
        }
    }

    private SqlText() {
    }

    /** Cuts the text into consecutive segments that cover it completely. */
    static List<Segment> segments(String sql) {
        List<Segment> result = new ArrayList<>();
        int codeStart = 0;
        int i = 0;
        while (i < sql.length()) {
            Kind kind;
            int end;
            if (sql.charAt(i) == '\'') {
                kind = Kind.STRING;
                end = endAfter(sql, "'", i + 1);
            } else if (sql.charAt(i) == '"') {
                kind = Kind.QUOTED;
                end = endAfter(sql, "\"", i + 1);
            } else if (sql.startsWith("--", i)) {
                kind = Kind.COMMENT;
                end = endAfter(sql, "\n", i + 2);
            } else if (sql.startsWith("/*", i)) {
                kind = Kind.COMMENT;
                end = endAfter(sql, "*/", i + 2);
            } else {
                i++;
                continue;
            }
            if (codeStart < i) {
                result.add(new Segment(Kind.CODE, codeStart, i));
            }
            // An escaped quote ('' or "") simply yields two adjacent segments of the same kind.
            result.add(new Segment(kind, i, end));
            i = end;
            codeStart = end;
        }
        if (codeStart < sql.length()) {
            result.add(new Segment(Kind.CODE, codeStart, sql.length()));
        }
        return result;
    }

    /** The position after the next {@code terminator}, or the end of the text if there is none. */
    private static int endAfter(String sql, String terminator, int from) {
        int found = sql.indexOf(terminator, from);
        return found < 0 ? sql.length() : found + terminator.length();
    }

    /** Splits on {@code ;} outside literals and comments. Statements are trimmed; empty ones are dropped. */
    static List<String> splitStatements(String sql) {
        List<String> result = new ArrayList<>();
        int start = 0;
        boolean hasContent = false;
        for (Segment segment : segments(sql)) {
            if (segment.kind != Kind.CODE) {
                hasContent |= segment.kind != Kind.COMMENT;
                continue;
            }
            for (int i = segment.start; i < segment.end; i++) {
                char c = sql.charAt(i);
                if (c == ';') {
                    if (hasContent) {
                        result.add(sql.substring(start, i).trim());
                    }
                    start = i + 1;
                    hasContent = false;
                } else {
                    hasContent |= !Character.isWhitespace(c);
                }
            }
        }
        if (hasContent) {
            result.add(sql.substring(start).trim());
        }
        return result;
    }

    /** The first word of the statement in upper case, or {@code ""} if there is none. */
    static String firstKeyword(String statement) {
        List<String> words = codeWords(statement);
        return words.isEmpty() ? "" : words.get(0).toUpperCase(Locale.ROOT);
    }

    /** All identifier tokens (keywords included, quoted identifiers included), in lower case. */
    static Set<String> identifiers(String sql) {
        Set<String> result = new LinkedHashSet<>();
        for (Segment segment : segments(sql)) {
            if (segment.kind == Kind.CODE) {
                for (String word : codeWords(sql.substring(segment.start, segment.end))) {
                    result.add(word.toLowerCase(Locale.ROOT));
                }
            } else if (segment.kind == Kind.QUOTED) {
                String name = sql.substring(segment.start + 1, segment.end);
                if (name.endsWith("\"")) {
                    name = name.substring(0, name.length() - 1);
                }
                result.add(name.toLowerCase(Locale.ROOT));
            }
        }
        return result;
    }

    /** Whether the words ORDER and BY appear one after the other outside literals and comments. */
    static boolean hasOrderBy(String sql) {
        List<String> words = codeWords(sql);
        for (int i = 1; i < words.size(); i++) {
            if (words.get(i - 1).equalsIgnoreCase("order") && words.get(i).equalsIgnoreCase("by")) {
                return true;
            }
        }
        return false;
    }

    /** The unquoted words of the text, in order of appearance, as written. */
    private static List<String> codeWords(String sql) {
        List<String> words = new ArrayList<>();
        for (Segment segment : segments(sql)) {
            if (segment.kind == Kind.CODE) {
                String code = sql.substring(segment.start, segment.end);
                int i = 0;
                while (i < code.length()) {
                    int end = wordEnd(code, i);
                    if (end > i && isWordStart(code.charAt(i))) {
                        words.add(code.substring(i, end));
                    }
                    i = Math.max(end, i + 1);
                }
            }
        }
        return words;
    }

    static boolean isWordStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    /** The position after the run of letters, digits and {@code _} that starts at {@code from}. */
    static int wordEnd(String text, int from) {
        int i = from;
        while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_')) {
            i++;
        }
        return i;
    }
}
