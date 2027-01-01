package il.ac.bgu.cs.bp.bpjs.context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Pure functions over SQL text, reading it as H2 does: string literals ({@code '...'} and
 * {@code $$...$$}), quoted identifiers ({@code "..."} and {@code `...`}) and comments
 * ({@code -- ...}, {@code // ...} and nestable {@code /* ... *}{@code /}).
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

    /** What H2 reads as a space: U+001C to U+001F too, which neither {@code \s} nor {@code \p{Z}} covers. */
    private static final String SPACE = "[\\s\\p{Z}\\x1C-\\x1F]";

    private static final Pattern DELTA_TABLE = Pattern.compile(
            "(?<!\\p{javaJavaIdentifierPart})(final|new|old)" + SPACE + "+table" + SPACE + "*\\(",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** The leading words of the statements that may define a schema. */
    private static final Pattern SCHEMA_STATEMENT = Pattern.compile("(CREATE (OR REPLACE )?((CACHED|MEMORY) )?TABLE"
            + "|CREATE (UNIQUE (NULLS ((NOT|ALL) )?DISTINCT )?)?((HASH|SPATIAL) )?INDEX"
            + "|CREATE (OR REPLACE )?(FORCE )?VIEW"
            + "|ALTER (TABLE|INDEX|VIEW))( .*)?");

    /**
     * The leading words of statements that the database checks for itself, with a message that says more. Such a
     * statement is refused all the same if the database's check lets it through.
     */
    private static final Pattern LEFT_TO_THE_DATABASE = Pattern.compile("CREATE (OR REPLACE )?(FORCE )?"
            + "(SEQUENCE|TRIGGER|SYNONYM|ALIAS"
            + "|((CACHED|MEMORY) )?(((GLOBAL|LOCAL) )?(TEMPORARY|TEMP) (LINKED )?|LINKED )TABLE)( .*)?");

    /** Words that may come before the word that names what a statement creates. */
    private static final Set<String> MODIFIERS = Set.of("OR", "REPLACE", "FORCE", "CACHED", "MEMORY", "GLOBAL",
            "LOCAL", "TEMPORARY", "TEMP", "LINKED", "UNIQUE", "NULLS", "NOT", "ALL", "DISTINCT", "HASH", "SPATIAL",
            "MATERIALIZED");

    /** The keywords that the checks of SQL text look for. */
    private static final List<String> KEYWORDS = List.of("_ROWID_", "FINAL", "NEW", "OLD", "TABLE", "ORDER", "BY",
            "CREATE", "ALTER", "OR", "REPLACE", "FORCE", "CACHED", "MEMORY", "GLOBAL", "LOCAL", "TEMPORARY", "TEMP",
            "LINKED", "UNIQUE", "NULLS", "NOT", "ALL", "DISTINCT", "HASH", "SPATIAL", "MATERIALIZED", "INDEX", "VIEW",
            "SEQUENCE", "TRIGGER", "SYNONYM", "ALIAS", "SELECT", "WITH", "VALUES", "INSERT", "UPDATE", "DELETE",
            "MERGE");

    /**
     * A run of decimal digits, which single underscores may separate. The repetitions of groups, here and in
     * {@link #NUMBER}, are possessive: Java's matcher recurses for each repetition it may have to take back, and
     * overflows the stack on a long number. Nothing is lost, since no digit or {@code _} can follow them.
     */
    private static final String DIGITS = "[0-9]++(?:_[0-9]++)*+";

    private static final String EXPONENT = "([eE][+-]?" + DIGITS + ")?";

    /**
     * The shapes of number that H2 has: hexadecimal, binary and octal integers, decimal integers, and decimals
     * with an optional exponent. An integer may end with {@code L}, which for a decimal or hexadecimal one may also be {@code l}. After a leading dot H2 takes an underscore
     * only once two digits have come before it.
     */
    private static final Pattern NUMBER = Pattern.compile(
            "0[xX]_?[0-9a-fA-F]++(?:_[0-9a-fA-F]++)*+[lL]?"
            + "|(0[bB]_?[01]++(?:_[01]++)*+|0[oO]_?[0-7]++(?:_[0-7]++)*+)L?"
            + "|" + DIGITS + "([lL]|(\\.(" + DIGITS + ")?)?" + EXPONENT + ")"
            + "|\\.([0-9]{2,}+(?:_[0-9]++)++|[0-9]+)" + EXPONENT);

    private static final String SCHEMA_KINDS =
            "CREATE TABLE, CREATE INDEX, CREATE VIEW, ALTER TABLE, ALTER INDEX and ALTER VIEW";

    private SqlText() {
    }

    /** Whether the whole text is one number of an accepted shape. */
    static boolean isNumber(String text) {
        return NUMBER.matcher(text).matches();
    }

    /** Cuts the text into consecutive segments that cover it completely. */
    static List<Segment> segments(String sql) {
        List<Segment> result = new ArrayList<>();
        int codeStart = 0;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            Kind kind;
            int end;
            if (c == '\'') {
                kind = Kind.STRING;
                end = endAfter(sql, "'", i + 1);
            } else if (c == '"' || c == '`') {
                kind = Kind.QUOTED;
                end = endOfQuoted(sql, i);
            } else if (sql.startsWith("$$", i) && (i == codeStart || !isWordPart(sql.codePointBefore(i)))) {
                // inside a word, as in a$$b, the dollars are part of the identifier
                kind = Kind.STRING;
                end = endAfter(sql, "$$", i + 2);
            } else if (sql.startsWith("--", i) || sql.startsWith("//", i)) {
                kind = Kind.COMMENT;
                end = endOfLine(sql, i + 2);
            } else if (sql.startsWith("/*", i)) {
                kind = Kind.COMMENT;
                end = endOfBlockComment(sql, i);
            } else {
                i++;
                continue;
            }
            if (codeStart < i) {
                result.add(new Segment(Kind.CODE, codeStart, i));
            }
            // An escaped quote ('') in a string literal simply yields two adjacent STRING segments.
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

    /** The position after the quoted identifier that opens at {@code open}; a doubled quote does not close it. */
    private static int endOfQuoted(String sql, int open) {
        String quote = sql.substring(open, open + 1);
        int end = endAfter(sql, quote, open + 1);
        while (sql.startsWith(quote, end)) {
            end = endAfter(sql, quote, end + 1);
        }
        return end;
    }

    /** The position of the line break that ends a line comment, or the end of the text. */
    private static int endOfLine(String sql, int from) {
        int i = from;
        while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    /** The position after the block comment that opens at {@code open}, counting nested comments. */
    private static int endOfBlockComment(String sql, int open) {
        int depth = 0;
        int i = open;
        while (i < sql.length()) {
            if (sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (sql.startsWith("*/", i)) {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return sql.length();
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
        return words.isEmpty() ? "" : asKeyword(words.get(0));
    }

    /** Whether a CREATE or ALTER statement is of a kind and form that may define a schema. */
    static boolean isSchemaStatement(String statement) {
        return SCHEMA_STATEMENT.matcher(String.join(" ", upperCaseWords(statement))).matches();
    }

    /** Whether the database has a check of its own for a statement that may not define a schema. */
    static boolean isLeftToTheDatabase(String statement) {
        return LEFT_TO_THE_DATABASE.matcher(String.join(" ", upperCaseWords(statement))).matches();
    }

    /** Why a CREATE or ALTER statement may not define a schema, naming it by its leading words. */
    static String schemaRefusal(String statement) {
        List<String> words = upperCaseWords(statement);
        int object = 1;
        while (object < words.size() - 1 && MODIFIERS.contains(words.get(object))) {
            object++;
        }
        List<String> leading = words.subList(0, Math.min(words.size(), object + 1));
        String name = "'" + String.join(" ", leading) + "'";
        String kind = leading.get(leading.size() - 1);
        if (kind.equals("VIEW") && leading.contains("MATERIALIZED")) {
            return name + " is not allowed in ctx.schema: the content of a materialized view does not follow its"
                    + " source tables";
        }
        if (Set.of("TABLE", "INDEX", "VIEW").contains(kind)) {
            return name + " is not a form that ctx.schema accepts. It accepts CREATE [OR REPLACE] [CACHED | MEMORY]"
                    + " TABLE, CREATE [UNIQUE [NULLS [NOT | ALL] DISTINCT]] [HASH | SPATIAL] INDEX,"
                    + " CREATE [OR REPLACE] [FORCE] VIEW, ALTER TABLE, ALTER INDEX and ALTER VIEW.";
        }
        return name + " is not allowed in ctx.schema: only " + SCHEMA_KINDS + " statements are";
    }

    private static List<String> upperCaseWords(String statement) {
        return codeWords(statement).stream()
                .map(SqlText::asKeyword)
                .collect(Collectors.toList());
    }

    /** The upper case of a word as H2 has it, which it compares keywords and names by: a dotless i gives I. */
    private static String upper(String word) {
        return word.toUpperCase(Locale.ENGLISH);
    }

    /**
     * Whether H2 may read a word of SQL code as the keyword, which is given in upper case. It compares some
     * keywords by the upper case of the whole word, which makes FI of the ligature fi, and others character by
     * character, which takes a capital dotted I for an I; either counts.
     */
    private static boolean isKeyword(String word, String keyword) {
        return upper(word).equals(keyword) || word.equalsIgnoreCase(keyword);
    }

    /** The keyword that H2 may read the word as, or else the word in upper case. */
    private static String asKeyword(String word) {
        return KEYWORDS.stream().filter(keyword -> isKeyword(word, keyword)).findFirst().orElseGet(() -> upper(word));
    }

    /** The one spelling of all names that H2 takes for the same, in lower case. */
    static String foldName(String name) {
        return upper(name).toLowerCase(Locale.ROOT);
    }

    /** All identifier tokens (keywords included, quoted identifiers included), as {@link #foldName} gives them. */
    static Set<String> identifiers(String sql) {
        Set<String> result = new LinkedHashSet<>();
        for (Segment segment : segments(sql)) {
            if (segment.kind == Kind.CODE) {
                for (String word : codeWords(sql.substring(segment.start, segment.end))) {
                    result.add(foldName(word));
                }
            } else if (segment.kind == Kind.QUOTED) {
                result.add(foldName(unquoted(sql, segment)));
            }
        }
        return result;
    }

    /**
     * The first character with which the text would not be read as H2 reads it, or -1 if there is none: in code,
     * a control character that H2 skips as a space and Java takes for a part of a word (U+0000 to U+0008 and
     * U+000E to U+001B); and a brace in code, in a {@code $$...$$} string or in a backtick-quoted name. H2's
     * layer for the JDBC escape syntax, which alters the text before H2 reads it, does not read those forms
     * reliably. It leaves the braces of comments, {@code '...'} literals and {@code "..."} names alone, unless a
     * nested block comment misleads it: see {@link #hasBraceAndNestedBlockComment}.
     */
    static int unreadableCharacter(String sql) {
        for (Segment segment : segments(sql)) {
            char opening = sql.charAt(segment.start);
            if (segment.kind == Kind.COMMENT || opening == '\'' || opening == '"') {
                continue;
            }
            for (int i = segment.start; i < segment.end; i++) {
                char c = sql.charAt(i);
                boolean control = c <= 0x08 || c >= 0x0e && c <= 0x1b;
                if (c == '{' || c == '}' || control && segment.kind == Kind.CODE) {
                    return c;
                }
            }
        }
        return -1;
    }

    /**
     * Whether the text has a block comment with a block comment in it, and a brace anywhere. H2's layer for the
     * JDBC escape syntax, which runs if there is a brace, ends a block comment at the first end it finds. It
     * takes the rest of a nested one for code, where a quote makes it take the text that follows for a literal,
     * and so the braces of a later literal for escape syntax: H2 then gives that literal without them.
     */
    static boolean hasBraceAndNestedBlockComment(String sql) {
        return (sql.indexOf('{') >= 0 || sql.indexOf('}') >= 0)
                && segments(sql).stream().anyMatch(segment -> segment.kind == Kind.COMMENT
                        && sql.startsWith("/*", segment.start)
                        && sql.substring(segment.start + 2, segment.end).contains("/*"));
    }

    /**
     * The first number or parameter of the text's code that does not stand alone, with what is glued to it, or
     * null if there is none. H2 ends a number where its digits end, so it reads {@code 2L_ROWID_} as two words,
     * and after a number or a parameter it starts a dollar-quoted string at {@code $$}. A number has one of the
     * shapes of {@link #NUMBER} and no letter, digit, {@code _} or {@code $} follows it; no {@code $} follows a
     * parameter.
     */
    static String gluedToken(String sql) {
        for (Segment segment : segments(sql)) {
            if (segment.kind != Kind.CODE) {
                continue;
            }
            int i = segment.start;
            while (i < segment.end) {
                int c = sql.codePointAt(i);
                if (sql.startsWith("::", i)) { // a cast
                    i += 2;
                } else if (c == ':' && i + 1 < segment.end && isWordStart(sql.charAt(i + 1))) {
                    int end = NamedParams.pathEnd(sql, i + 1);
                    if (sql.startsWith("$", end)) {
                        return sql.substring(i, partsEnd(sql, end));
                    }
                    i = end;
                } else if (c == '?' && sql.startsWith("$", i + 1)) {
                    return sql.substring(i, partsEnd(sql, i + 1));
                } else if (Character.isDigit(c)
                        || c == '.' && i + 1 < segment.end && Character.isDigit(sql.codePointAt(i + 1))) {
                    Matcher number = NUMBER.matcher(sql).region(i, segment.end);
                    int end = number.lookingAt() ? number.end() : i;
                    if (end == i || end < sql.length() && isWordPart(sql.codePointAt(end))) {
                        return sql.substring(i, partsEnd(sql, end));
                    }
                    i = end;
                } else if (Character.isJavaIdentifierStart(c)) {
                    i = partsEnd(sql, i); // the digits of a word are no numbers
                } else {
                    i += Character.charCount(c);
                }
            }
        }
        return null;
    }

    /** The position after the run of characters, starting at {@code from}, that continue a word. */
    private static int partsEnd(String text, int from) {
        int i = from;
        while (i < text.length() && isWordPart(text.codePointAt(i))) {
            i += Character.charCount(text.codePointAt(i));
        }
        return i;
    }

    /**
     * Names what the text uses that would let state which is not part of the context reach a program, or
     * returns null: a session variable, which outlives a transaction; {@code _ROWID_}, which depends on a
     * table's history; or a data change delta table, which changes data in a read.
     */
    static String stateOutsideContext(String sql) {
        StringBuilder code = new StringBuilder();
        for (Segment segment : segments(sql)) {
            if (segment.kind == Kind.CODE) {
                code.append(sql, segment.start, segment.end);
            } else if (segment.kind == Kind.QUOTED && isKeyword(unquoted(sql, segment), "_ROWID_")) {
                return "_ROWID_";
            } else {
                // what is in a literal or a comment is not used, and a comment separates words
                code.append(segment.kind == Kind.COMMENT ? " " : "?");
            }
        }
        int variable = code.indexOf("@");
        if (variable >= 0) {
            return "the session variable @" + code.substring(variable + 1, wordEnd(code.toString(), variable + 1));
        }
        if (codeWords(code.toString()).stream().anyMatch(word -> isKeyword(word, "_ROWID_"))) {
            return "_ROWID_";
        }
        Matcher delta = DELTA_TABLE.matcher(code);
        if (!delta.find()) {
            // the upper case can be longer than the text, so it only serves to tell whether there is a match
            delta = DELTA_TABLE.matcher(upper(code.toString()));
            if (!delta.find()) {
                return null;
            }
        }
        return asKeyword(delta.group(1)) + " TABLE";
    }

    /** The name a quoted identifier segment stands for. */
    private static String unquoted(String sql, Segment segment) {
        String quote = sql.substring(segment.start, segment.start + 1);
        String name = sql.substring(segment.start + 1, segment.end);
        if (name.endsWith(quote)) {
            name = name.substring(0, name.length() - 1);
        }
        return name.replace(quote + quote, quote);
    }

    /** Whether the words ORDER and BY appear one after the other outside literals and comments. */
    static boolean hasOrderBy(String sql) {
        List<String> words = codeWords(sql);
        for (int i = 1; i < words.size(); i++) {
            if (isKeyword(words.get(i - 1), "ORDER") && isKeyword(words.get(i), "BY")) {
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
                    int end = partsEnd(code, i);
                    if (end > i && Character.isJavaIdentifierStart(code.codePointAt(i))) {
                        words.add(code.substring(i, end));
                    }
                    i = Math.max(end, i + 1);
                }
            }
        }
        return words;
    }

    /** Whether the whole text is one unquoted word. */
    static boolean isIdentifier(String text) {
        return !text.isEmpty() && Character.isJavaIdentifierStart(text.codePointAt(0))
                && text.codePoints().allMatch(SqlText::isWordPart);
    }

    /**
     * Whether H2 continues an unquoted identifier with this character ({@code $} included). It does so also
     * with the characters that Java ignores in identifiers, such as a soft hyphen.
     */
    private static boolean isWordPart(int c) {
        return Character.isJavaIdentifierPart(c);
    }

    /** Whether a parameter name may start with this character. */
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
