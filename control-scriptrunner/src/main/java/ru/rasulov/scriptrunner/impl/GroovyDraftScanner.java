package ru.rasulov.scriptrunner.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Iterative, linear-time Groovy lexical scanner for static draft verification.
 * No Groovy runtime, no recursion, no quadratic rescanning.
 */
final class GroovyDraftScanner {
    private static final Set<String> EXPR_PREFIX_KEYWORDS = Set.of(
            "return", "throw", "case", "in", "instanceof", "new", "assert", "def", "var", "else", "do"
    );

    enum Kind {
        IDENT, NUMBER, STRING,
        GSTRING_START, GSTRING_PART, GSTRING_EXPR_START, GSTRING_EXPR_END, GSTRING_END,
        OP, DELIM, NEWLINE
    }

    record Token(Kind kind, String text, boolean plainDecimalInt) {
        static Token of(Kind kind, String text) {
            return new Token(kind, text, false);
        }

        boolean isIdent(String value) {
            return kind == Kind.IDENT && text.equals(value);
        }

        boolean isOp(String value) {
            return kind == Kind.OP && text.equals(value);
        }

        boolean isDelim(String value) {
            return kind == Kind.DELIM && text.equals(value);
        }

        boolean isBoundary() {
            return kind == Kind.NEWLINE || (kind == Kind.DELIM && text.equals(";"));
        }
    }

    static final class ImportTable {
        private final Map<String, String> classByShortName = new HashMap<>();
        private final Set<String> wildcardPackages = new HashSet<>();
        private final Map<String, String> staticMemberByName = new HashMap<>();
        private final Set<String> staticWildcardClasses = new HashSet<>();

        void addClass(String fqcn, String alias) {
            int lastDot = fqcn.lastIndexOf('.');
            String shortName = alias != null ? alias : (lastDot >= 0 ? fqcn.substring(lastDot + 1) : fqcn);
            classByShortName.put(shortName, fqcn);
        }

        void addWildcardPackage(String pkg) {
            wildcardPackages.add(pkg);
        }

        void addStaticMember(String fqcnAndMember, String alias) {
            int lastDot = fqcnAndMember.lastIndexOf('.');
            String shortName = alias != null ? alias : (lastDot >= 0 ? fqcnAndMember.substring(lastDot + 1) : fqcnAndMember);
            staticMemberByName.put(shortName, fqcnAndMember);
        }

        void addStaticWildcardClass(String fqcn) {
            staticWildcardClasses.add(fqcn);
        }

        boolean matchesClassName(String ident, String canonicalFqcn, boolean autoImported) {
            String mapped = classByShortName.get(ident);
            if (mapped != null) {
                return mapped.equals(canonicalFqcn);
            }
            int lastDot = canonicalFqcn.lastIndexOf('.');
            String simple = lastDot >= 0 ? canonicalFqcn.substring(lastDot + 1) : canonicalFqcn;
            String pkg = lastDot >= 0 ? canonicalFqcn.substring(0, lastDot) : "";
            if (!ident.equals(simple)) {
                return false;
            }
            return autoImported || wildcardPackages.contains(pkg);
        }

        boolean matchesStaticMember(String ident, String canonicalFqcn, String memberName) {
            String full = canonicalFqcn + "." + memberName;
            String mapped = staticMemberByName.get(ident);
            if (mapped != null) {
                return mapped.equals(full);
            }
            return ident.equals(memberName) && staticWildcardClasses.contains(canonicalFqcn);
        }

        /** True if ident may resolve to a statically imported member (explicit or via a static wildcard import). */
        boolean mayBeStaticMember(String ident) {
            return staticMemberByName.containsKey(ident) || !staticWildcardClasses.isEmpty();
        }
    }

    record ScanResult(boolean ok, List<Token> tokens, ImportTable imports, boolean hasComments) {
        static ScanResult unparseable() {
            return new ScanResult(false, List.of(), new ImportTable(), false);
        }
    }

    private enum StringMode {
        DOUBLE, TRIPLE_DOUBLE, SLASHY, DOLLAR_SLASHY
    }

    private static final class Frame {
        final char openDelim; // '(', '[', '{', or '$' for GString ${...}
        final StringMode resumeString; // non-null when openDelim == '$'

        Frame(char openDelim, StringMode resumeString) {
            this.openDelim = openDelim;
            this.resumeString = resumeString;
        }
    }

    private GroovyDraftScanner() {
    }

    static ScanResult scan(String source) {
        int len = source.length();
        List<Token> raw = new ArrayList<>(Math.min(len / 3 + 16, 65536));
        Deque<Frame> stack = new ArrayDeque<>();
        int i = 0;

        // Optional shebang strictly at offset 0
        if (len >= 2 && source.charAt(0) == '#' && source.charAt(1) == '!') {
            i = 2;
            while (i < len && source.charAt(i) != '\n' && source.charAt(i) != '\r') {
                i++;
            }
        }

        boolean lastWasOperand = false;
        boolean lastWasCloseBraceSameLine = false;
        boolean hasComments = false;
        StringMode activeString = null;
        boolean activeStringHadInterpolation = false;
        StringBuilder strBuf = new StringBuilder();

        while (i < len || activeString != null) {
            if (activeString != null) {
                // Continue scanning GString / double / triple-double / slashy / dollar-slashy
                if (i >= len) {
                    return ScanResult.unparseable();
                }
                int next = scanStringSegment(source, i, activeString, strBuf);
                if (next < 0) {
                    return ScanResult.unparseable();
                }
                i = next;
                // Check why segment stopped: end of string OR interpolation
                if (isStringEnd(source, i, activeString)) {
                    i += closingLength(activeString);
                    if (activeStringHadInterpolation) {
                        if (strBuf.length() > 0) {
                            raw.add(Token.of(Kind.GSTRING_PART, strBuf.toString()));
                            strBuf.setLength(0);
                        }
                        raw.add(Token.of(Kind.GSTRING_END, ""));
                    } else {
                        raw.add(Token.of(Kind.STRING, strBuf.toString()));
                        strBuf.setLength(0);
                    }
                    activeString = null;
                    activeStringHadInterpolation = false;
                    lastWasOperand = true;
                    lastWasCloseBraceSameLine = false;
                } else if (i < len && source.charAt(i) == '$') {
                    // Interpolation: ${...} or $ident(.prop)*
                    if (!activeStringHadInterpolation) {
                        raw.add(Token.of(Kind.GSTRING_START, ""));
                        activeStringHadInterpolation = true;
                    }
                    if (strBuf.length() > 0) {
                        raw.add(Token.of(Kind.GSTRING_PART, strBuf.toString()));
                        strBuf.setLength(0);
                    }
                    if (i + 1 < len && source.charAt(i + 1) == '{') {
                        raw.add(Token.of(Kind.GSTRING_EXPR_START, "${"));
                        stack.push(new Frame('$', activeString));
                        activeString = null;
                        i += 2;
                        lastWasOperand = false;
                        lastWasCloseBraceSameLine = false;
                    } else if (i + 1 < len && isIdentStart(source.charAt(i + 1))) {
                        raw.add(Token.of(Kind.GSTRING_EXPR_START, "$"));
                        i++;
                        int start = i;
                        i++;
                        while (i < len && isIdentPart(source.charAt(i))) i++;
                        raw.add(Token.of(Kind.IDENT, source.substring(start, i)));
                        while (i + 1 < len && source.charAt(i) == '.' && isIdentStart(source.charAt(i + 1))) {
                            raw.add(Token.of(Kind.OP, "."));
                            i++;
                            int pStart = i;
                            i++;
                            while (i < len && isIdentPart(source.charAt(i))) i++;
                            raw.add(Token.of(Kind.IDENT, source.substring(pStart, i)));
                        }
                        raw.add(Token.of(Kind.GSTRING_EXPR_END, ""));
                    } else {
                        // Standalone $ (e.g. in slashy or dollar-slashy or before non-ident): treat as literal $
                        strBuf.append('$');
                        i++;
                    }
                } else {
                    return ScanResult.unparseable();
                }
                continue;
            }

            char c = source.charAt(i);

            // Whitespace
            if (c == ' ' || c == '\t' || c == '\f') {
                i++;
                continue;
            }
            if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < len && source.charAt(i + 1) == '\n') {
                    i += 2;
                } else {
                    i++;
                }
                if (raw.isEmpty() || raw.get(raw.size() - 1).kind() != Kind.NEWLINE) {
                    raw.add(Token.of(Kind.NEWLINE, "\n"));
                }
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Comments or division or slashy string
            if (c == '/') {
                if (i + 1 < len && source.charAt(i + 1) == '/') {
                    hasComments = true;
                    i += 2;
                    while (i < len && source.charAt(i) != '\n' && source.charAt(i) != '\r') {
                        i++;
                    }
                    continue;
                }
                if (i + 1 < len && source.charAt(i + 1) == '*') {
                    hasComments = true;
                    i += 2;
                    boolean closed = false;
                    while (i + 1 < len) {
                        if (source.charAt(i) == '*' && source.charAt(i + 1) == '/') {
                            i += 2;
                            closed = true;
                            break;
                        }
                        i++;
                    }
                    if (!closed) {
                        return ScanResult.unparseable();
                    }
                    continue;
                }
                if (lastWasCloseBraceSameLine) {
                    // Ambiguous '/' immediately after '}' on same line
                    return ScanResult.unparseable();
                }
                if (lastWasOperand) {
                    if (i + 1 < len && source.charAt(i + 1) == '=') {
                        raw.add(Token.of(Kind.OP, "/="));
                        i += 2;
                    } else {
                        raw.add(Token.of(Kind.OP, "/"));
                        i++;
                    }
                    lastWasOperand = false;
                    lastWasCloseBraceSameLine = false;
                    continue;
                } else {
                    // Slashy string /.../
                    activeString = StringMode.SLASHY;
                    activeStringHadInterpolation = false;
                    strBuf.setLength(0);
                    i++;
                    continue;
                }
            }

            // Dollar-slashy string $/.../$
            if (c == '$' && i + 1 < len && source.charAt(i + 1) == '/') {
                activeString = StringMode.DOLLAR_SLASHY;
                activeStringHadInterpolation = false;
                strBuf.setLength(0);
                i += 2;
                continue;
            }

            // Single or triple-single string
            if (c == '\'') {
                boolean triple = i + 2 < len && source.charAt(i + 1) == '\'' && source.charAt(i + 2) == '\'';
                i += triple ? 3 : 1;
                strBuf.setLength(0);
                int next = scanSingleQuoted(source, i, triple, strBuf);
                if (next < 0) {
                    return ScanResult.unparseable();
                }
                i = next;
                raw.add(Token.of(Kind.STRING, strBuf.toString()));
                strBuf.setLength(0);
                lastWasOperand = true;
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Double or triple-double string
            if (c == '"') {
                boolean triple = i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"';
                activeString = triple ? StringMode.TRIPLE_DOUBLE : StringMode.DOUBLE;
                activeStringHadInterpolation = false;
                strBuf.setLength(0);
                i += triple ? 3 : 1;
                continue;
            }

            // Identifiers
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < len && isIdentPart(source.charAt(i))) {
                    i++;
                }
                String ident = source.substring(start, i);
                raw.add(Token.of(Kind.IDENT, ident));
                lastWasOperand = !EXPR_PREFIX_KEYWORDS.contains(ident);
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Numbers
            if (c >= '0' && c <= '9') {
                int start = i;
                boolean plainInt = true;
                if (c == '0' && i + 1 < len && (source.charAt(i + 1) == 'x' || source.charAt(i + 1) == 'X')) {
                    plainInt = false;
                    i += 2;
                    int hexStart = i;
                    while (i < len && isHexOrUnderscore(source.charAt(i))) i++;
                    if (i == hexStart) return ScanResult.unparseable();
                } else {
                    while (i < len && (Character.isDigit(source.charAt(i)) || source.charAt(i) == '_')) {
                        if (source.charAt(i) == '_') plainInt = false;
                        i++;
                    }
                    if (i + 1 < len && source.charAt(i) == '.' && Character.isDigit(source.charAt(i + 1))) {
                        plainInt = false;
                        i++;
                        while (i < len && (Character.isDigit(source.charAt(i)) || source.charAt(i) == '_')) i++;
                    }
                    if (i < len && (source.charAt(i) == 'e' || source.charAt(i) == 'E')) {
                        plainInt = false;
                        i++;
                        if (i < len && (source.charAt(i) == '+' || source.charAt(i) == '-')) i++;
                        int expStart = i;
                        while (i < len && (Character.isDigit(source.charAt(i)) || source.charAt(i) == '_')) i++;
                        if (i == expStart) return ScanResult.unparseable();
                    }
                }
                if (i < len && isNumberSuffix(source.charAt(i))) {
                    plainInt = false;
                    i++;
                }
                raw.add(new Token(Kind.NUMBER, source.substring(start, i), plainInt));
                lastWasOperand = true;
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Delimiters
            if (c == '(' || c == '[' || c == '{') {
                stack.push(new Frame(c, null));
                raw.add(Token.of(Kind.DELIM, String.valueOf(c)));
                i++;
                lastWasOperand = false;
                lastWasCloseBraceSameLine = false;
                continue;
            }
            if (c == ')' || c == ']' || c == '}') {
                if (stack.isEmpty()) {
                    return ScanResult.unparseable();
                }
                Frame top = stack.pop();
                if (c == '}' && top.openDelim == '$') {
                    raw.add(Token.of(Kind.GSTRING_EXPR_END, "}"));
                    activeString = top.resumeString;
                    activeStringHadInterpolation = true;
                    strBuf.setLength(0);
                    i++;
                    continue;
                }
                char expected = top.openDelim == '(' ? ')' : (top.openDelim == '[' ? ']' : '}');
                if (c != expected) {
                    return ScanResult.unparseable();
                }
                raw.add(Token.of(Kind.DELIM, String.valueOf(c)));
                i++;
                lastWasOperand = (c == ')' || c == ']');
                lastWasCloseBraceSameLine = (c == '}');
                continue;
            }
            if (c == ',' || c == ';') {
                raw.add(Token.of(Kind.DELIM, String.valueOf(c)));
                i++;
                lastWasOperand = false;
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Operators (multi-char first)
            String op = matchOperator(source, i, len);
            if (op != null) {
                raw.add(Token.of(Kind.OP, op));
                i += op.length();
                lastWasOperand = op.equals("++") || op.equals("--");
                lastWasCloseBraceSameLine = false;
                continue;
            }

            // Unrecognized character
            return ScanResult.unparseable();
        }

        if (!stack.isEmpty()) {
            return ScanResult.unparseable();
        }

        return extractImports(raw, hasComments);
    }

    private static ScanResult extractImports(List<Token> raw, boolean hasComments) {
        ImportTable imports = new ImportTable();
        List<Token> filtered = new ArrayList<>(raw.size());
        int depth = 0;
        boolean stmtStart = true;
        int i = 0;
        int n = raw.size();
        while (i < n) {
            Token t = raw.get(i);
            if (t.isDelim("(") || t.isDelim("[") || t.isDelim("{") || t.kind() == Kind.GSTRING_EXPR_START) {
                depth++;
                filtered.add(t);
                stmtStart = t.isDelim("{");
                i++;
                continue;
            }
            if (t.isDelim(")") || t.isDelim("]") || t.isDelim("}") || t.kind() == Kind.GSTRING_EXPR_END) {
                depth = Math.max(0, depth - 1);
                filtered.add(t);
                stmtStart = t.isDelim("}");
                i++;
                continue;
            }
            if (t.isBoundary()) {
                filtered.add(t);
                stmtStart = true;
                i++;
                continue;
            }
            if (depth == 0 && stmtStart && t.isIdent("import")) {
                i++;
                boolean isStatic = false;
                if (i < n && raw.get(i).isIdent("static")) {
                    isStatic = true;
                    i++;
                }
                if (i >= n || raw.get(i).kind() != Kind.IDENT) {
                    return ScanResult.unparseable();
                }
                StringBuilder path = new StringBuilder(raw.get(i).text());
                i++;
                boolean wildcard = false;
                while (i < n && raw.get(i).isOp(".")) {
                    i++;
                    if (i >= n) return ScanResult.unparseable();
                    if (raw.get(i).isOp("*")) {
                        wildcard = true;
                        i++;
                        break;
                    }
                    if (raw.get(i).kind() != Kind.IDENT) return ScanResult.unparseable();
                    path.append('.').append(raw.get(i).text());
                    i++;
                }
                String alias = null;
                if (!wildcard && i < n && raw.get(i).isIdent("as")) {
                    i++;
                    if (i >= n || raw.get(i).kind() != Kind.IDENT) return ScanResult.unparseable();
                    alias = raw.get(i).text();
                    i++;
                }
                if (i < n && !raw.get(i).isBoundary()) {
                    return ScanResult.unparseable();
                }
                if (i < n && raw.get(i).isBoundary()) {
                    i++;
                }
                if (isStatic) {
                    if (wildcard) imports.addStaticWildcardClass(path.toString());
                    else imports.addStaticMember(path.toString(), alias);
                } else {
                    if (wildcard) imports.addWildcardPackage(path.toString());
                    else imports.addClass(path.toString(), alias);
                }
                stmtStart = true;
                continue;
            }
            filtered.add(t);
            stmtStart = false;
            i++;
        }
        return new ScanResult(true, Collections.unmodifiableList(filtered), imports, hasComments);
    }

    private static int scanSingleQuoted(String s, int i, boolean triple, StringBuilder out) {
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (!triple && (c == '\n' || c == '\r')) {
                return -1;
            }
            if (c == '\\') {
                int next = decodeEscape(s, i, out);
                if (next < 0) return -1;
                i = next;
                continue;
            }
            if (c == '\'') {
                if (!triple) return i + 1;
                if (i + 2 < len && s.charAt(i + 1) == '\'' && s.charAt(i + 2) == '\'') {
                    return i + 3;
                }
            }
            out.append(c);
            i++;
        }
        return -1;
    }

    private static int scanStringSegment(String s, int i, StringMode mode, StringBuilder out) {
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (mode == StringMode.DOUBLE && (c == '\n' || c == '\r')) {
                return -1;
            }
            if (isStringEnd(s, i, mode)) {
                return i;
            }
            if (mode == StringMode.DOLLAR_SLASHY) {
                if (c == '$') {
                    if (i + 1 < len && s.charAt(i + 1) == '$') {
                        out.append('$');
                        i += 2;
                        continue;
                    }
                    if (i + 1 < len && s.charAt(i + 1) == '/') {
                        out.append('/');
                        i += 2;
                        continue;
                    }
                    if (i + 1 < len && (s.charAt(i + 1) == '{' || isIdentStart(s.charAt(i + 1)))) {
                        return i;
                    }
                }
                out.append(c);
                i++;
                continue;
            }
            if (mode == StringMode.SLASHY) {
                if (c == '\\') {
                    if (i + 1 >= len) return -1;
                    char nextChar = s.charAt(i + 1);
                    if (nextChar == '/') {
                        out.append('/');
                        i += 2;
                        continue;
                    }
                    // In Groovy slashy strings, '\' does NOT escape '$' interpolation; keep '\' as literal
                    // and let the next iteration inspect '$' for interpolation.
                    out.append('\\');
                    i++;
                    continue;
                }
                if (c == '$' && i + 1 < len && (s.charAt(i + 1) == '{' || isIdentStart(s.charAt(i + 1)))) {
                    return i;
                }
                out.append(c);
                i++;
                continue;
            }
            // DOUBLE or TRIPLE_DOUBLE
            if (c == '\\') {
                int next = decodeEscape(s, i, out);
                if (next < 0) return -1;
                i = next;
                continue;
            }
            if (c == '$' && i + 1 < len && (s.charAt(i + 1) == '{' || isIdentStart(s.charAt(i + 1)))) {
                return i;
            }
            out.append(c);
            i++;
        }
        return -1;
    }

    private static boolean isStringEnd(String s, int i, StringMode mode) {
        int len = s.length();
        if (i >= len) return false;
        return switch (mode) {
            case DOUBLE -> s.charAt(i) == '"';
            case TRIPLE_DOUBLE -> i + 2 < len && s.charAt(i) == '"' && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"';
            case SLASHY -> s.charAt(i) == '/';
            case DOLLAR_SLASHY -> i + 1 < len && s.charAt(i) == '/' && s.charAt(i + 1) == '$';
        };
    }

    private static int closingLength(StringMode mode) {
        return switch (mode) {
            case DOUBLE, SLASHY -> 1;
            case DOLLAR_SLASHY -> 2;
            case TRIPLE_DOUBLE -> 3;
        };
    }

    private static int decodeEscape(String s, int i, StringBuilder out) {
        int len = s.length();
        if (i + 1 >= len) return -1;
        char e = s.charAt(i + 1);
        switch (e) {
            case 'n' -> { out.append('\n'); return i + 2; }
            case 'r' -> { out.append('\r'); return i + 2; }
            case 't' -> { out.append('\t'); return i + 2; }
            case 'b' -> { out.append('\b'); return i + 2; }
            case 'f' -> { out.append('\f'); return i + 2; }
            case '\\' -> { out.append('\\'); return i + 2; }
            case '\'' -> { out.append('\''); return i + 2; }
            case '"' -> { out.append('"'); return i + 2; }
            case '$' -> { out.append('$'); return i + 2; }
            case '\n' -> { return i + 2; } // line continuation
            case '\r' -> { return (i + 2 < len && s.charAt(i + 2) == '\n') ? i + 3 : i + 2; }
            case 'u' -> {
                if (i + 5 >= len) return -1;
                int val = 0;
                for (int k = 2; k <= 5; k++) {
                    int digit = Character.digit(s.charAt(i + k), 16);
                    if (digit < 0) return -1;
                    val = (val << 4) | digit;
                }
                out.append((char) val);
                return i + 6;
            }
            default -> {
                out.append(e);
                return i + 2;
            }
        }
    }

    private static String matchOperator(String s, int i, int len) {
        char c = s.charAt(i);
        char c1 = i + 1 < len ? s.charAt(i + 1) : 0;
        char c2 = i + 2 < len ? s.charAt(i + 2) : 0;

        // 3-char operators
        if (c == '=' && c1 == '=' && c2 == '=') return "===";
        if (c == '!' && c1 == '=' && c2 == '=') return "!==";
        if (c == '<' && c1 == '=' && c2 == '>') return "<=>";
        if (c == '=' && c1 == '=' && c2 == '~') return "==~";
        if (c == '.' && c1 == '.' && c2 == '<') return "..<";
        if (c == '>' && c1 == '>' && c2 == '>') return ">>>";
        if (c == '<' && c1 == '<' && c2 == '=') return "<<=";
        if (c == '>' && c1 == '>' && c2 == '=') return ">>=";

        // 2-char operators
        if (c == '?' && c1 == '.') return "?.";
        if (c == '?' && c1 == ':') return "?:";
        if (c == '?' && c1 == '=') return "?=";
        if (c == '=' && c1 == '=') return "==";
        if (c == '!' && c1 == '=') return "!=";
        if (c == '<' && c1 == '=') return "<=";
        if (c == '>' && c1 == '=') return ">=";
        if (c == '&' && c1 == '&') return "&&";
        if (c == '|' && c1 == '|') return "||";
        if (c == '-' && c1 == '>') return "->";
        if (c == '+' && c1 == '+') return "++";
        if (c == '-' && c1 == '-') return "--";
        if (c == '+' && c1 == '=') return "+=";
        if (c == '-' && c1 == '=') return "-=";
        if (c == '*' && c1 == '=') return "*=";
        if (c == '%' && c1 == '=') return "%=";
        if (c == '&' && c1 == '=') return "&=";
        if (c == '|' && c1 == '=') return "|=";
        if (c == '^' && c1 == '=') return "^=";
        if (c == '=' && c1 == '~') return "=~";
        if (c == '*' && c1 == '.') return "*.";
        if (c == '*' && c1 == '*') return "**";
        if (c == '.' && c1 == '&') return ".&";
        if (c == '.' && c1 == '@') return ".@";
        if (c == '.' && c1 == '.') return "..";
        if (c == '<' && c1 == '<') return "<<";
        if (c == '>' && c1 == '>') return ">>";
        if (c == ':' && c1 == ':') return "::";

        // 1-char operators
        return switch (c) {
            case '.', '=', '!', '<', '>', '+', '-', '*', '%', '&', '|', '^', '~', '?', ':', '@' -> String.valueOf(c);
            default -> null;
        };
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isHexOrUnderscore(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '_';
    }

    private static boolean isNumberSuffix(char c) {
        return c == 'l' || c == 'L' || c == 'g' || c == 'G' || c == 'd' || c == 'D' || c == 'f' || c == 'F' || c == 'i' || c == 'I';
    }
}
