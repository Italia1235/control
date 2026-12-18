package ru.rasulov.common.impl;

import java.util.regex.Pattern;

/** Heuristic secret redaction for script sources and previews. Treat the result as sensitive data. */
public final class ScriptRedaction {
    public static final String REDACTED = "[REDACTED]";

    private static final String SECRET_ASSIGN_KEYS =
            "password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|bearer[_-]?token";

    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)(Authorization\\s*[:=]\\s*['\"]?(?:Bearer|Basic|Token)\\s+)(?!\\[REDACTED\\])[^\\s'\"\\r\\n,;]+");
    private static final Pattern BEARER_OR_BASIC = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+(?!\\[REDACTED\\])[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
            "(https?://[^/\\s:@'\"]+:)(?!\\[REDACTED\\])[^/\\s@'\"]+(@)");
    private static final Pattern TOKEN_PREFIX = Pattern.compile(
            "\\b(?:ghp_|gho_|github_pat_|xox[baprs]-|glpat-|AKIA|sk-|AIza)[A-Za-z0-9_-]+");
    private static final Pattern ASSIGN_DOUBLE_QUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*\")(?!\\[REDACTED\\]\")[^\"]+(\")");
    private static final Pattern ASSIGN_SINGLE_QUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*')(?!\\[REDACTED\\]')[^']+(')");
    private static final Pattern ASSIGN_UNQUOTED = Pattern.compile(
            "(?i)(\\b(?:" + SECRET_ASSIGN_KEYS + ")\\b\\s*[:=]\\s*)(?!\\[REDACTED\\])(?![\"'])[^\\s;,)}\\]\\r\\n]+");

    private ScriptRedaction() { }

    public record Redacted(String text, boolean redacted) { }

    /** Redact the whole value before truncating it for display. */
    public static Redacted redactValue(String input) {
        String current = input;
        current = PEM_PRIVATE_KEY.matcher(current).replaceAll(REDACTED);
        current = AUTH_HEADER.matcher(current).replaceAll("$1" + REDACTED);
        current = BEARER_OR_BASIC.matcher(current).replaceAll("$1 " + REDACTED);
        current = URL_CREDENTIALS.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = TOKEN_PREFIX.matcher(current).replaceAll(REDACTED);
        current = ASSIGN_DOUBLE_QUOTED.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = ASSIGN_SINGLE_QUOTED.matcher(current).replaceAll("$1" + REDACTED + "$2");
        current = ASSIGN_UNQUOTED.matcher(current).replaceAll("$1" + REDACTED);
        return new Redacted(current, !current.equals(input));
    }
}
