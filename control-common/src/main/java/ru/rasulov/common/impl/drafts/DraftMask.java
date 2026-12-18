package ru.rasulov.common.impl.drafts;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Best-effort masking of untrusted archive fields, including incomplete Groovy and free text. */
final class DraftMask {
    private static final String REDACTED = "[REDACTED]";

    // Match suffixes (jiraToken, DB_PASSWORD), but not plain 'key': issue and project keys are ordinary data.
    private static final String KEY = "password|passwd|pwd|secret|token|credentials?|authorization|auth|bearer"
            + "|(?:api|access|private|secret|signing|encryption)[_ -]?key|access[_-]?key[_-]?id"
            + "|webhook[_-]?url|signature|jsessionid|cookie|passphrase"
            + "|(?<![a-z0-9])(?:creds?|pw|pat)|(?-i:Creds?|CREDS?|Pw|PW)"
            // A Pat suffix can denote a pattern. Exclude property references and quoted field comparisons.
            + "|(?-i:Pat|PAT)(?!\\h*+[:=]\\s*+(?:\\w++\\.\\w|['\"]\\w++\\h++[=!<>]))"
            + "|(?<!\\w)(?:pass|sig)|(?<=[?&])key";
    private static final String ASSIGNMENT =
            // Basic auth clients take the password as their second argument.
            "(?:basicAuth|auth(?:\\(\\))?\\.basic|UsernamePasswordCredentials|PasswordAuthentication)"
            + "\\s*+\\(\\s*+[^,()\\r\\n]++,"
            // Groovy properties/setters, map entries, JSON, properties['token'] and header('name', value).
            + "|(?:" + KEY + ")(?:\\\\?['\"]\\s*+(?:\\]\\s*+)?(?:,|:|=(?![=~>]))|\\s*+(?:[:(]|=(?![=~>])))";
    private static final String PREFIX = "gh[pousr]_|github_pat_|glpat-|xox[baprs]-|A[KS]IA(?=[A-Z0-9]{16})"
            + "|AIza|sk-(?=[A-Za-z0-9_-]{8})|sk_live_|rk_live_|ATATT";
    private static final String PRIVATE_KEY = "[A-Z0-9 ]{0,32}PRIVATE KEY(?: BLOCK)?-----";
    private static final Pattern PEM_END = Pattern.compile("-----END " + PRIVATE_KEY);

    // No repeated groups over arbitrary content. Scan delimited bodies once, resuming after each match.
    private static final Pattern SECRET = Pattern.compile(
            "(?<pem>-----BEGIN " + PRIVATE_KEY + ")"
            + "|(?<=://)[^\\s/'\"?#]+(?=@)"
            + "|(?<=(?i:jdbc:oracle:thin:))[^\\s/'\"@]++/[^\\s'\"@]++(?=@)"
            + "|(?<basic>['\"])[^:'\"\\s]++:(?!\\s)[^'\"\\r\\n]++(?=\\k<basic>\\s*+\\.bytes\\b"
            + "(?:\\s*+\\.(?:encodeBase64|encodeToString)\\b|\\s*+\\)))"
            + "|(?<!\\w)(?:" + PREFIX + ")[A-Za-z0-9_-]++"
            + "|(?<![\\w-])eyJ[\\w-]++\\.[\\w-]++\\.[\\w-]++"
            + "|(?<=hooks\\.slack\\.com/services/)[\\w/-]++"
            // A standalone Basic payload should look like base64, not e.g. 'Basic Authentication'.
            + "|(?<!\\w)(?:(?i:Bearer)|(?i:Basic)(?=\\h++[A-Za-z0-9+/=]{8})"
            + "(?=\\h++[a-zA-Z]?+[a-z]*+[A-Z0-9+/=]))\\h++(?<auth>[A-Za-z0-9._~+/=-]++)"
            + "|(?<assignment>(?i:" + ASSIGNMENT + ")\\s*+(?i:(?:Bearer|Basic|Token|ApiKey)\\h++)?(?!-----BEGIN ))");

    private DraftMask() {}

    static String mask(String text) {
        if (text == null || text.isEmpty()) return text;
        Matcher match = SECRET.matcher(text);
        StringBuilder out = null;
        int copied = 0;
        while (match.find(copied)) {
            if (out == null) out = new StringBuilder(text.length());
            if (match.start("assignment") >= 0) {
                out.append(text, copied, match.end());
                copied = maskValue(text, match.start(), match.end(), out);
                continue;
            }
            int start = match.start("auth") >= 0 ? match.start("auth") : match.start();
            int next = match.end();
            if (match.start("basic") >= 0) start++;
            if (match.start("pem") >= 0) {
                Matcher close = PEM_END.matcher(text);
                next = close.find(next) ? close.end() : text.length();
            }
            out.append(text, copied, start).append(REDACTED);
            copied = next;
        }
        return out == null ? text : out.append(text, copied, text.length()).toString();
    }

    private static int maskValue(String text, int key, int at, StringBuilder out) {
        if (at == text.length()) return at;
        String quote = delimiter(text, at);
        if (quote == null) {
            int end = at;
            while (end < text.length() && !separator(text.charAt(end))) end++;
            // Preserve calls such as System.getenv('JIRA_PASSWORD'); still scan their arguments.
            if (end == at || (end < text.length() && text.charAt(end) == '(')) return at;
            int size = end - at;
            if ((size == 4 && (text.startsWith("null", at) || text.startsWith("true", at)))
                    || (size == 5 && text.startsWith("false", at))) {
                out.append(text, at, end);
            } else {
                out.append(REDACTED);
            }
            return end;
        }
        // In "Invalid password: " + message the quote closes a label, not a credential.
        if (quote.equals("\"") || quote.equals("'")) {
            int after = skipSpaces(text, at + 1);
            if (after > at + 1 && after < text.length() && text.charAt(after) == '+'
                    && insideLabel(text, key, at, quote.charAt(0))) {
                int next = skipSpaces(text, after + 1);
                out.append(text, at, next);
                if (next == text.length() || delimiter(text, next) == null) return next;
                at = next;
                quote = delimiter(text, at);
            }
        }
        // Keep delimiters, including those between concatenated literals, even when quote styles differ.
        int copied = at;
        do {
            int start = at + quote.length();
            int end = quotedEnd(text, start, quote);
            out.append(text, copied, start).append(REDACTED);
            if (!text.startsWith(quote, end)) return end;
            copied = end + quote.length();
            out.append(text, end, copied);
            int plus = skipSpaces(text, copied);
            if (plus == text.length() || text.charAt(plus) != '+') break;
            at = skipSpaces(text, plus + 1);
            if (at == text.length()) break;
            quote = delimiter(text, at);
        } while (quote != null);
        return copied;
    }

    private static boolean insideLabel(String text, int key, int at, char quote) {
        for (int i = key; i < at; i++) {
            if (text.charAt(i) == quote) return false;
        }
        for (int i = key - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == quote) return true;
            if (c == '\n' || c == '\r') break;
        }
        return false;
    }

    private static int skipSpaces(String text, int at) {
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        return at;
    }

    private static boolean separator(char c) {
        return Character.isWhitespace(c) || "'\";,()[]{}&".indexOf(c) >= 0;
    }

    private static String delimiter(String text, int at) {
        return switch (text.charAt(at)) {
            case '\'' -> text.startsWith("'''", at) ? "'''" : "'";
            case '"' -> text.startsWith("\"\"\"", at) ? "\"\"\"" : "\"";
            case '/' -> "/";
            case '$' -> text.startsWith("$/", at) ? "/$" : null;
            case '\\' -> text.startsWith("\\\"", at) ? "\\\"" : null;
            default -> null;
        };
    }

    private static int quotedEnd(String text, int at, String quote) {
        char escape = quote.equals("/$") ? '$' : '\\';
        boolean multiline = quote.length() == 3 || quote.equals("/$");
        boolean slashy = quote.equals("/");
        int firstBreak = text.length();
        while (at < text.length()) {
            if (text.startsWith(quote, at)) return at;
            char c = text.charAt(at++);
            if (c == escape && at < text.length()) {
                if (slashy && text.charAt(at) != '/') continue;
                if (text.startsWith("\r\n", at)) at++;
                at++;
            } else if (!multiline && (c == '\n' || c == '\r')) {
                if (!slashy) return at - 1;
                // A closed slashy spans lines; recover at the first break only if no closing slash exists.
                if (firstBreak == text.length()) firstBreak = at - 1;
            }
        }
        return firstBreak;
    }
}
