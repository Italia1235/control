package ru.rasulov.scriptrunner.impl;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offline extraction, classpath verification, static wrapping, and compiler output checking for ScriptRunner KB snippets. */
final class ScriptRunnerCorpusCompileSupport {
    static final String ENV_TARGET_CLASSPATH = "SCRIPTRUNNER_TARGET_CLASSPATH";
    static final String TARGET_JIRA = "10.3.24";
    static final String TARGET_SR = "9.47.0";
    static final String TARGET_GROOVY = "4.0.29";
    static final Path DEFAULT_LAUNCHER = Path.of("evals", "offline", "listener-authoring-compile.java");
    static final List<String> PRIORITY_KINDS = List.of(
            "listener", "post_function", "validator", "condition", "behaviour", "scheduled_job", "script_field");
    static final List<String> STATIC_TYPED_CONTRACT_KINDS = List.of(
            "post_function", "validator", "condition", "behaviour", "scheduled_job", "script_field");
    static final List<AllowlistEntry> CORPUS_ALLOWLIST = List.of();

    private static final String ISSUE_EVENT_ENTRY = "com/atlassian/jira/event/issue/IssueEvent.class";
    private static final String JIRA_API_POM_PROPERTIES = "META-INF/maven/com.atlassian.jira/jira-api/pom.properties";
    private static final Pattern FENCE_OPEN = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
    private static final Pattern GROOVY_INFO = Pattern.compile("^groovy(?:\\s.*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ARGFILE_CP = Pattern.compile("^\\uFEFF?-cp\\r?\\n\"([^\"\\r\\n]+)\"\\r?\\n?$");

    private ScriptRunnerCorpusCompileSupport() { }

    record Snippet(String cardId, String cardType, int blockIndex, String code) { }

    record AllowlistEntry(String cardId, int blockIndex, String expectedAnnotation, String reason) {
        AllowlistEntry {
            if (cardId == null || cardId.isBlank() || blockIndex <= 0
                    || expectedAnnotation == null || expectedAnnotation.isBlank()
                    || reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("Invalid allowlist entry");
            }
        }

        String expectedDiagnostic() {
            return "Compile-time behavior not allowed in offline calibration: @" + expectedAnnotation;
        }
    }

    record BlockResult(String cardId, int blockIndex, String status, String diagnostics) { }

    record CompileRun(String javaVersion, String groovyVersion, String scriptRunnerVersion,
                      String jiraVersion, List<BlockResult> results) { }

    @FunctionalInterface
    interface ThrowingAction {
        void run() throws Throwable;
    }

    static <T extends Throwable> T expectThrows(Class<T> expectedType, ThrowingAction action) {
        Throwable caught = null;
        try {
            action.run();
        } catch (Throwable t) {
            caught = t;
        }
        if (caught == null) {
            throw new AssertionError("Expected " + expectedType.getSimpleName() + " to be thrown, but action succeeded");
        }
        if (!expectedType.isInstance(caught)) {
            throw new AssertionError("Expected " + expectedType.getSimpleName() + " but caught " + caught, caught);
        }
        return expectedType.cast(caught);
    }

    static List<Snippet> extractGroovyBlocks(String cardId, String cardType, String body) {
        String normalized = body.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);
        List<Snippet> blocks = new ArrayList<>();
        char openChar = 0;
        int openLen = 0;
        boolean inGroovy = false;
        int groovyIndex = 0;
        int blockLines = 0;
        StringBuilder current = null;

        for (String line : lines) {
            if (openChar == 0) {
                Matcher open = FENCE_OPEN.matcher(line);
                if (!open.matches()) continue;
                String fence = open.group(1);
                String info = open.group(2);
                if (fence.charAt(0) == '`' && info.indexOf('`') >= 0) continue;
                openChar = fence.charAt(0);
                openLen = fence.length();
                inGroovy = GROOVY_INFO.matcher(info.trim()).matches();
                if (inGroovy) {
                    groovyIndex++;
                    blockLines = 0;
                    current = new StringBuilder();
                }
            } else {
                Matcher close = FENCE_OPEN.matcher(line);
                if (close.matches()
                        && close.group(1).charAt(0) == openChar
                        && close.group(1).length() >= openLen
                        && close.group(2).trim().isEmpty()) {
                    if (inGroovy) {
                        String code = current.toString();
                        if (code.isBlank()) {
                            throw new IllegalStateException("Empty groovy block #" + groovyIndex + " in " + cardId);
                        }
                        blocks.add(new Snippet(cardId, cardType, groovyIndex, code));
                    }
                    openChar = 0;
                    openLen = 0;
                    inGroovy = false;
                    blockLines = 0;
                    current = null;
                } else if (inGroovy) {
                    if (blockLines > 0) current.append('\n');
                    current.append(line);
                    blockLines++;
                }
            }
        }
        if (openChar != 0 && inGroovy) {
            throw new IllegalStateException("Unclosed groovy block #" + groovyIndex + " in " + cardId);
        }
        return List.copyOf(blocks);
    }

    static List<Snippet> collectCorpusSnippets(KnowledgeCorpus corpus) {
        List<Snippet> all = new ArrayList<>();
        for (KnowledgeCorpus.Card card : corpus.cards()) {
            String type = card.text().type();
            if (!type.equals("contract") && !type.equals("reference")) continue;
            all.addAll(extractGroovyBlocks(card.text().id(), type, card.text().body()));
        }
        return List.copyOf(all);
    }

    static Path defaultStandDirectory() {
        return Path.of(System.getProperty("java.io.tmpdir"), "control-local-023-stands", "hapi");
    }

    static List<Path> resolveTargetClasspath(String envValue, Path defaultStandDir) throws IOException {
        if (envValue != null && !envValue.isBlank()) {
            Path explicit = Path.of(envValue.trim());
            if (!Files.exists(explicit)) {
                throw new IllegalStateException(ENV_TARGET_CLASSPATH + " path does not exist: " + explicit);
            }
            if (Files.isRegularFile(explicit)) {
                return parseArgfileClasspath(explicit);
            }
            return resolveDirectoryClasspath(explicit);
        }
        if (defaultStandDir == null || !Files.isDirectory(defaultStandDir)) {
            throw new IllegalStateException("Target Jira " + TARGET_JIRA + " / ScriptRunner " + TARGET_SR
                    + " classpath not found. Set " + ENV_TARGET_CLASSPATH
                    + " to an absolute argfile path, or provide stand directory: " + defaultStandDir);
        }
        return resolveDirectoryClasspath(defaultStandDir);
    }

    static List<Path> parseArgfileClasspath(Path argfile) throws IOException {
        String content = Files.readString(argfile, StandardCharsets.UTF_8);
        Matcher match = ARGFILE_CP.matcher(content);
        if (!match.matches()) {
            throw new IllegalStateException("Invalid Java argfile format (expected -cp and one quoted classpath line): " + argfile);
        }
        String raw = match.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
        String[] parts = raw.split(Pattern.quote(File.pathSeparator));
        Set<Path> resolved = new LinkedHashSet<>();
        for (String part : parts) {
            if (part.isBlank()) continue;
            Path entry = Path.of(part.trim());
            if (!Files.exists(entry)) {
                throw new IllegalStateException("Classpath entry from argfile does not exist: " + entry);
            }
            if (Files.isDirectory(entry) || entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                resolved.add(entry.toRealPath());
            } else {
                throw new IllegalStateException("Unsupported classpath entry in argfile: " + entry);
            }
        }
        if (resolved.isEmpty()) {
            throw new IllegalStateException("No classpath entries found in argfile: " + argfile);
        }
        return List.copyOf(resolved);
    }

    private static List<Path> resolveDirectoryClasspath(Path dir) throws IOException {
        Path standSr = dir.resolve("scriptrunner-" + TARGET_SR + ".jar");
        Path standJira = dir.resolve("amps-standalone-jira-" + TARGET_JIRA).resolve("target").resolve("jira");
        if (Files.isRegularFile(standSr) && Files.isDirectory(standJira)) {
            return resolveStandLayout(standSr, standJira);
        }
        List<Path> entries = new ArrayList<>(jarsIn(dir));
        if (entries.isEmpty()) {
            throw new IllegalStateException("No JAR files found in classpath directory: " + dir);
        }
        entries.add(dir.toRealPath());
        return List.copyOf(new LinkedHashSet<>(entries));
    }

    private static List<Path> resolveStandLayout(Path standSr, Path jiraDir) throws IOException {
        Path webapp = jiraDir.resolve("webapp").resolve("WEB-INF");
        Path felix = jiraDir.resolve("home").resolve("plugins").resolve(".osgi-plugins").resolve("felix").resolve("felix-cache");
        if (!Files.isDirectory(felix)) {
            throw new IllegalStateException("Missing Felix cache in stand directory: " + felix);
        }
        List<Path> embeddedLibs = new ArrayList<>();
        try (var stream = Files.list(felix)) {
            for (Path bundle : stream.sorted().toList()) {
                if (!bundle.getFileName().toString().matches("bundle\\d+")) continue;
                Path lib = bundle.resolve("version0.0").resolve("bundle.jar-embedded").resolve("META-INF").resolve("lib");
                if (Files.isRegularFile(lib.resolve("hapi-jira-common-" + TARGET_SR + ".jar"))) {
                    embeddedLibs.add(lib);
                }
            }
        }
        if (embeddedLibs.size() != 1) {
            throw new IllegalStateException("Expected one ScriptRunner " + TARGET_SR
                    + " embedded lib directory, found " + embeddedLibs.size() + " in " + felix);
        }
        Set<Path> entries = new LinkedHashSet<>();
        entries.add(standSr.toRealPath());
        entries.addAll(jarsIn(embeddedLibs.get(0)));
        Path classes = webapp.resolve("classes");
        if (Files.isDirectory(classes)) entries.add(classes.toRealPath());
        entries.addAll(jarsIn(webapp.resolve("lib")));
        return List.copyOf(entries);
    }

    private static List<Path> jarsIn(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("Expected JAR directory does not exist: " + dir);
        }
        try (var stream = Files.list(dir)) {
            List<Path> jars = new ArrayList<>();
            for (Path entry : stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                if (Files.isRegularFile(entry) && entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    jars.add(entry.toRealPath());
                }
            }
            return jars;
        }
    }

    static void verifyJiraApiMetadata(List<Path> classpath, String expectedJiraVersion) throws IOException {
        List<Path> providers = new ArrayList<>();
        for (Path entry : classpath) {
            if (!Files.isRegularFile(entry)
                    || !entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            try (JarFile jar = new JarFile(entry.toFile())) {
                if (jar.getEntry(ISSUE_EVENT_ENTRY) != null) {
                    providers.add(entry);
                }
            }
        }
        if (providers.size() != 1) {
            throw new IllegalStateException("Expected exactly one JAR providing " + ISSUE_EVENT_ENTRY
                    + ", found " + providers.size() + ": " + providers);
        }
        Path jiraApiJar = providers.get(0);
        try (JarFile jar = new JarFile(jiraApiJar.toFile())) {
            JarEntry pomEntry = jar.getJarEntry(JIRA_API_POM_PROPERTIES);
            if (pomEntry == null) {
                throw new IllegalStateException("Missing " + JIRA_API_POM_PROPERTIES + " in Jira API JAR: " + jiraApiJar);
            }
            Properties props = new Properties();
            try (InputStream in = jar.getInputStream(pomEntry)) {
                props.load(in);
            }
            String groupId = props.getProperty("groupId");
            String artifactId = props.getProperty("artifactId");
            String version = props.getProperty("version");
            if (!"com.atlassian.jira".equals(groupId)
                    || !"jira-api".equals(artifactId)
                    || !expectedJiraVersion.equals(version)) {
                throw new IllegalStateException("Incompatible Jira API JAR metadata in " + jiraApiJar
                        + ": expected com.atlassian.jira:jira-api:" + expectedJiraVersion
                        + ", actual " + groupId + ":" + artifactId + ":" + version);
            }
        }
    }

    static String wrapForStaticCheck(String kind, String rawSnippet) {
        String normalized = rawSnippet.replace("\r\n", "\n").replace("\r", "\n");
        StringBuilder imports = new StringBuilder();
        StringBuilder body = new StringBuilder();
        for (String line : normalized.split("\n", -1)) {
            if (line.trim().startsWith("import ")) {
                imports.append(line).append('\n');
            } else {
                body.append("        ").append(line).append('\n');
            }
        }
        return switch (kind) {
            case "post_function" -> imports
                    + "import com.atlassian.jira.issue.MutableIssue\n"
                    + "import org.apache.log4j.Logger\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class PostFunctionStaticWrapper {\n"
                    + "    Logger log\n"
                    + "    void execute(MutableIssue issue, Map<String, Object> transientVars) {\n"
                    + body
                    + "    }\n"
                    + "}\n";
            case "validator" -> imports
                    + "import com.atlassian.jira.issue.Issue\n"
                    + "import org.apache.log4j.Logger\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class ValidatorStaticWrapper {\n"
                    + "    Logger log\n"
                    + "    Object validate(Issue issue, Issue originalIssue, Map<String, Object> transientVars) {\n"
                    + body
                    + "    }\n"
                    + "}\n";
            case "condition" -> imports
                    + "import com.atlassian.jira.issue.Issue\n"
                    + "import org.apache.log4j.Logger\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class ConditionStaticWrapper {\n"
                    + "    Logger log\n"
                    + "    boolean passesCondition\n"
                    + "    Object evaluate(Issue issue, Map<String, Object> transientVars) {\n"
                    + body
                    + "    }\n"
                    + "}\n";
            case "behaviour" -> imports
                    + "import com.onresolve.jira.groovy.user.FieldBehaviours\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class BehaviourStaticWrapper extends FieldBehaviours {\n"
                    + "    Object run() {\n"
                    + body
                    + "        return null\n"
                    + "    }\n"
                    + "}\n";
            case "scheduled_job" -> imports
                    + "import org.apache.log4j.Logger\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class ScheduledJobStaticWrapper {\n"
                    + "    Logger log\n"
                    + "    void execute() {\n"
                    + body
                    + "    }\n"
                    + "}\n";
            case "script_field" -> imports
                    + "import com.atlassian.jira.issue.Issue\n"
                    + "import org.apache.log4j.Logger\n"
                    + "@groovy.transform.CompileStatic\n"
                    + "class ScriptFieldStaticWrapper {\n"
                    + "    Logger log\n"
                    + "    groovy.lang.Closure<Boolean> enableCache\n"
                    + "    Object compute(Issue issue) {\n"
                    + body
                    + "    }\n"
                    + "}\n";
            default -> throw new IllegalArgumentException("Unsupported static-typed contract kind: " + kind);
        };
    }

    static CompileRun parseAndVerifyCompilerOutput(int exitCode, String stdout, String stderr,
                                                   List<Snippet> snippets, List<AllowlistEntry> allowlist) {
        if (exitCode != 0) {
            throw new IllegalStateException("Offline compiler exited with code " + exitCode
                    + "\nSTDOUT:\n" + stdout + "\nSTDERR:\n" + stderr);
        }
        String trimmed = stdout.replace("\r\n", "\n");
        if (trimmed.endsWith("\n")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        List<String> lines = trimmed.isEmpty() ? List.of() : List.of(trimmed.split("\n", -1));
        if (lines.isEmpty()) {
            throw new IllegalStateException("Offline compiler produced empty output. STDERR:\n" + stderr);
        }
        String[] header = lines.get(0).split("\t", -1);
        if (header.length != 6 || !"TARGET".equals(header[0])
                || !TARGET_GROOVY.equals(header[2])
                || !TARGET_SR.equals(header[3])
                || !TARGET_JIRA.equals(header[4])) {
            throw new IllegalStateException("Unexpected compiler TARGET header: " + lines.get(0));
        }
        int actualCount = lines.size() - 1;
        if (actualCount != snippets.size()) {
            if (actualCount < snippets.size()) {
                List<String> missing = new ArrayList<>();
                for (int i = actualCount; i < snippets.size(); i++) {
                    Snippet s = snippets.get(i);
                    missing.add(s.cardId() + "#" + s.blockIndex());
                }
                throw new IllegalStateException("Compiler result count mismatch: submitted " + snippets.size()
                        + " blocks, received " + actualCount + " lines; missing results for " + missing);
            }
            List<String> extra = new ArrayList<>();
            for (int i = snippets.size(); i < actualCount; i++) {
                String rawLine = lines.get(i + 1);
                String detail = rawLine;
                String[] parts = rawLine.split("\t", -1);
                if (parts.length == 2) {
                    try {
                        detail = parts[0] + ": " + new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                extra.add("line #" + (i + 1) + " [" + detail + "]");
            }
            throw new IllegalStateException("Compiler result count mismatch: submitted " + snippets.size()
                    + " blocks, received " + actualCount + " lines; unexpected extra output: " + String.join(", ", extra));
        }
        Map<String, AllowlistEntry> allowByKey = new LinkedHashMap<>();
        for (AllowlistEntry entry : allowlist) {
            String key = entry.cardId() + "#" + entry.blockIndex();
            if (allowByKey.put(key, entry) != null) {
                throw new IllegalStateException("Duplicate allowlist entry for " + key);
            }
        }
        List<BlockResult> results = new ArrayList<>(snippets.size());
        List<String> failures = new ArrayList<>();
        Set<String> usedAllowKeys = new LinkedHashSet<>();
        for (int i = 0; i < snippets.size(); i++) {
            Snippet snippet = snippets.get(i);
            String[] parts = lines.get(i + 1).split("\t", -1);
            if (parts.length != 2) {
                throw new IllegalStateException("Malformed compiler result line for "
                        + snippet.cardId() + "#" + snippet.blockIndex() + ": " + lines.get(i + 1));
            }
            String status = parts[0];
            String diagnostics = new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            results.add(new BlockResult(snippet.cardId(), snippet.blockIndex(), status, diagnostics));

            String key = snippet.cardId() + "#" + snippet.blockIndex();
            AllowlistEntry allowed = allowByKey.get(key);
            if (allowed == null) {
                if (!"PASS".equals(status)) {
                    failures.add(key + " expected PASS, got " + status + ": " + diagnostics);
                }
            } else {
                usedAllowKeys.add(key);
                if (!"BLOCKED".equals(status) || !allowed.expectedDiagnostic().equals(diagnostics)) {
                    failures.add(key + " (allowlisted for @" + allowed.expectedAnnotation()
                            + ") expected BLOCKED with [" + allowed.expectedDiagnostic()
                            + "], got " + status + " [" + diagnostics + "]");
                }
            }
        }
        for (String unused : allowByKey.keySet()) {
            if (!usedAllowKeys.contains(unused)) {
                failures.add("Unused allowlist entry: " + unused);
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("Offline Groovy compilation failed:\n - " + String.join("\n - ", failures));
        }
        return new CompileRun(header[1], header[2], header[3], header[4], List.copyOf(results));
    }

    static CompileRun runOfflineCompiler(List<Path> classpath, Path launcherJava,
                                         List<Snippet> snippets, List<AllowlistEntry> allowlist) throws Exception {
        if (!Files.isRegularFile(launcherJava)) {
            throw new IllegalStateException("Offline compiler launcher not found: " + launcherJava);
        }
        verifyJiraApiMetadata(classpath, TARGET_JIRA);
        Path scratch = Files.createTempDirectory("sr-corpus-compile-");
        try {
            List<Path> files = new ArrayList<>(snippets.size());
            for (int i = 0; i < snippets.size(); i++) {
                Path file = scratch.resolve("Snippet_" + (i + 1) + ".groovy");
                Files.writeString(file, snippets.get(i).code(), StandardCharsets.UTF_8);
                files.add(file);
            }
            String joinedCp = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
            List<String> argLines = new ArrayList<>();
            argLines.add("-Dfile.encoding=UTF-8");
            argLines.add("-cp");
            argLines.add(quotedArg(joinedCp));
            argLines.add(quotedArg(launcherJava.toAbsolutePath().toString()));
            for (Path file : files) {
                argLines.add(quotedArg(file.toAbsolutePath().toString()));
            }
            Path argfile = scratch.resolve("java.args");
            Files.writeString(argfile, String.join("\n", argLines) + "\n", StandardCharsets.UTF_8);

            Path javaBin = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java");
            ProcessBuilder pb = new ProcessBuilder(javaBin.toString(), "@" + argfile);
            pb.directory(scratch.toFile());
            pb.environment().remove("JAVA_TOOL_OPTIONS");
            pb.environment().remove("JDK_JAVA_OPTIONS");
            pb.environment().remove("_JAVA_OPTIONS");

            Process process = pb.start();
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            Thread outReader = new Thread(() -> readStream(process.getInputStream(), out));
            Thread errReader = new Thread(() -> readStream(process.getErrorStream(), err));
            outReader.start();
            errReader.start();
            boolean finished = process.waitFor(45, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IllegalStateException("Offline Groovy compiler timed out after 45s");
            }
            outReader.join(5000);
            errReader.join(5000);
            return parseAndVerifyCompilerOutput(process.exitValue(), out.toString(), err.toString(), snippets, allowlist);
        } finally {
            deleteRecursively(scratch);
        }
    }

    static String quotedArg(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void readStream(InputStream in, StringBuilder target) {
        try (in) {
            target.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private static void deleteRecursively(Path root) {
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
        }
    }
}
