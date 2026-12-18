package ru.rasulov.scriptrunner.impl;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.scriptrunner.impl.GroovyDraftScanner.ImportTable;
import ru.rasulov.scriptrunner.impl.GroovyDraftScanner.Kind;
import ru.rasulov.scriptrunner.impl.GroovyDraftScanner.ScanResult;
import ru.rasulov.scriptrunner.impl.GroovyDraftScanner.Token;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 17 deterministic static draft verifier for ScriptRunner Groovy drafts.
 * Read-only, linear-time, no Groovy runtime, no side effects, no input reflection.
 */
final class DraftVerifier {
    static final String STATUS_CHECKED = "CHECKED";
    static final String STATUS_UNPARSEABLE = "UNPARSEABLE";
    static final int MAX_LITERAL_JIRA_IDS = 100;

    private static final String FQCN_EVENT_TYPE = "com.atlassian.jira.event.type.EventType";
    private static final String FQCN_ISSUE_EVENT = "com.atlassian.jira.event.issue.IssueEvent";
    private static final String FQCN_COMPONENT_ACCESSOR = "com.atlassian.jira.component.ComponentAccessor";
    private static final String FQCN_PROJECT_PERMISSIONS = "com.atlassian.jira.permission.ProjectPermissions";
    private static final String FQCN_APPLICATION_USERS = "com.atlassian.jira.user.ApplicationUsers";
    private static final String HARDCODED_ADMIN_MESSAGE =
            "Жёстко заданный логин 'admin' в Users.runAs/getByName/getByKey и userManager.getUserByName/getUserByKey: используй согласованную техническую учётную запись.";
    private static final String FQCN_HAPI_USERS = "com.adaptavist.hapi.jira.users.Users";
    private static final String FQCN_HAPI_ISSUES = "com.adaptavist.hapi.jira.issues.Issues";
    private static final String FQCN_HAPI_MAIL = "com.adaptavist.hapi.jira.mail.Mail";
    private static final String FQCN_SYSTEM = "java.lang.System";
    private static final String FIX_CLOUD_REST = "pitfall.cloud-api-in-dc";
    private static final String FIX_HAPI_BOUNDARY = "reference.matrix.hapi-boundary";

    private static final Pattern CUSTOMFIELD_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_$])customfield_[0-9]+(?![A-Za-z0-9_$])");
    private static final Set<String> COMPARISON_OPS = Set.of("==", "!=", "<", "<=", ">", ">=");
    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");
    private static final Set<String> STDOUT_METHODS = Set.of("print", "println", "printf");
    private static final Set<String> SET_LABELS_BULK_METHODS = Set.of("removeAll", "addAll");
    private static final Set<String> BINARY_KEYWORD_OPS = Set.of("in", "as", "instanceof");
    private static final Set<String> CONTROL_PAREN_KEYWORDS = Set.of("if", "while", "for", "synchronized");
    private static final Set<String> METHOD_DECL_PREFIXES = Set.of(
            "def", "void", "private", "public", "protected", "static", "final");
    private static final Set<String> DECL_KEYWORDS = Set.of("def", "var", "final", "int", "long", "boolean",
            "String", "Object", "List", "Map", "Set", "Collection", "Issue", "MutableIssue",
            "ApplicationUser", "CustomField", "FormField", "Priority");
    private static final Set<String> NON_DECL_FIRST = Set.of("return", "throw", "if", "else", "for", "while",
            "switch", "case", "try", "catch", "finally", "new", "assert", "break", "continue", "in", "as",
            "true", "false", "null");
    private static final Set<String> READONLY_WRITE_KINDS = Set.of("script_field", "condition", "validator");
    private static final Set<String> FOREIGN_BINDING_KINDS = Set.of("scheduled_job", "console");
    private static final Map<String, List<String>> WORKFLOW_BINDINGS = Map.of(
            "post_function", List.of("issue", "transientVars", "log"),
            "validator", List.of("issue", "originalIssue", "transientVars", "log"),
            "condition", List.of("issue", "transientVars", "passesCondition", "log"));
    private static final Map<String, String> WORKFLOW_CONTRACT_CARDS = Map.of(
            "post_function", "contract.post-function",
            "validator", "contract.validator",
            "condition", "contract.condition");
    private static final Set<String> GROOVY_IMPLICIT_NAMES = Set.of("binding", "this", "super", "it", "owner", "delegate");
    private static final Set<String> GROOVY_KEYWORDS = Set.of("as", "assert", "break", "case", "catch", "class",
            "const", "continue", "def", "default", "do", "else", "enum", "extends", "false", "final", "finally", "for",
            "goto", "if", "implements", "import", "in", "instanceof", "interface", "new", "null", "package", "return",
            "static", "switch", "throw", "throws", "trait", "true", "try", "var", "while", "void", "int", "long",
            "boolean", "char", "byte", "short", "float", "double", "public", "private", "protected", "abstract",
            "native", "synchronized", "transient", "volatile", "strictfp");
    private static final Set<String> PACKAGE_ROOTS = Set.of("java", "javax", "groovy", "groovyx", "com", "org", "net", "io", "ru");
    private static final Set<String> BLOCK_KEYWORDS = Set.of("else", "try", "finally", "do");
    private static final Set<String> HEADER_PAREN_KEYWORDS = Set.of("if", "while", "for", "switch", "catch", "synchronized");
    private static final int MAX_UNKNOWN_NAMES = 10;
    private static final Set<String> OPTIONS_OR_CONFIG_MARKERS = Set.of("optionsManager", "getOptionsManager",
            "OptionsManager", "getRelevantConfig", "FieldConfig", "fieldConfigSchemeManager",
            "getFieldConfigSchemeManager", "getConfigurationSchemes");

    public record Finding(
            @JsonProperty("ruleId") String ruleId,
            @JsonProperty("message") String message,
            @JsonProperty("fixCardId") String fixCardId
    ) {
        static Finding of(String ruleId, String message) {
            return new Finding(ruleId, message, null);
        }

        static Finding withFix(String ruleId, String message, String fixCardId) {
            return new Finding(ruleId, message, fixCardId);
        }
    }

    record DraftConfig(
            List<String> events,
            List<String> projects,
            Boolean excludeCreate,
            String position,
            List<String> hooks,
            List<String> controlledFields,
            Boolean viewerDependent,
            String searcher,
            String actor,
            Integer limit
    ) {
        static final DraftConfig EMPTY = new DraftConfig(null, null, null, null, null, null, null, null, null, null);
    }

    record Result(
            String status,
            List<Finding> errors,
            List<Finding> warnings,
            List<Finding> questions,
            List<Finding> notCheckable
    ) { }

    private record Stmt(int start, int end) { }

    private static final Map<String, List<Finding>> NOT_CHECKABLE = Map.ofEntries(
            Map.entry("listener", List.of(
                    Finding.of("NC_ACTOR", "Проверь фактические права исполнителя (actor) на проекте и действиях в Jira."),
                    Finding.of("NC_SCOPE", "Проверь проекцию проекта, типа задачи, события и применимость ID полей и опций."),
                    Finding.of("NC_REPEAT", "Проверь поведение при повторной доставке события и отсутствие лишних записей."),
                    Finding.of("NC_RECURSION", "Проверь защиту от реакции слушателя на собственное обновление задачи."),
                    Finding.of("NC_INDEX", "Проверь индексацию и видимость изменений в поиске Jira."),
                    Finding.of("NC_EFFECTS", "Проверь независимость побочных эффектов при частичных отказах.")
            )),
            Map.entry("post_function", List.of(
                    Finding.of("NC_ORDER", "Проверь порядок относительно системных post-functions (создание/сохранение задачи)."),
                    Finding.of("NC_ACTOR", "Проверь права исполнителя на переходе и изменениях."),
                    Finding.of("NC_EFFECTS", "Проверь сохранение текущей/целевой задачи и последствия частичного сбоя записи."),
                    Finding.of("NC_INDEX", "Проверь видимость изменений в индексе и поиске.")
            )),
            Map.entry("validator", List.of(
                    Finding.of("NC_BINDINGS", "Проверь фактические данные перехода и экрана валидации."),
                    Finding.of("NC_OUTCOME", "Проверь пропуск и отказ на реальном переходе в Jira.")
            )),
            Map.entry("condition", List.of(
                    Finding.of("NC_BINDINGS", "Проверь фактические данные перехода и доступных bindings."),
                    Finding.of("NC_OUTCOME", "Проверь показ и скрытие перехода на реальном workflow.")
            )),
            Map.entry("behaviour", List.of(
                    Finding.of("NC_FORM", "Проверь экраны Create/Edit/Transition, оба UI-хука и переключение значения туда и обратно."),
                    Finding.of("NC_BINDINGS", "Проверь фактические типы значений полей и обработку null."),
                    Finding.of("NC_OUTCOME", "Учти, что Behaviour не заменяет серверную валидацию вне формы.")
            )),
            Map.entry("script_field", List.of(
                    Finding.of("NC_VISIBILITY", "Проверь результат расчёта для разных пользователей и их прав."),
                    Finding.of("NC_CACHE", "Проверь фактическое поведение кэша и выбранного searcher в Jira."),
                    Finding.of("NC_INDEX", "Проверь индексацию и поисковую видимость вычисляемого поля.")
            )),
            Map.entry("scheduled_job", List.of(
                    Finding.of("NC_ACTOR", "Проверь права учётной записи, от имени которой выполняется задача."),
                    Finding.of("NC_SCOPE", "Проверь объём обработки и границы JQL-выборки."),
                    Finding.of("NC_REPEAT", "Проверь поведение при повторном запуске и частичном сбое."),
                    Finding.of("NC_EFFECTS", "Проверь доставку уведомлений и побочные эффекты при их наличии.")
            )),
            Map.entry("console", List.of(
                    Finding.of("NC_ACTOR", "Проверь фактические права пользователя, запускающего скрипт в консоли."),
                    Finding.of("NC_SCOPE", "Проверь входные данные и объём обрабатываемых объектов."),
                    Finding.of("NC_EFFECTS", "Проверь реальные побочные эффекты до запуска в боевой среде.")
            )),
            Map.entry("jql_function", List.of(
                    Finding.of("NC_VISIBILITY", "Проверь права поиска и видимость задач для разных пользователей."),
                    Finding.of("NC_SCOPE", "Проверь точность выборки и масштаб на большом числе задач."),
                    Finding.of("NC_INDEX", "Проверь фактическую интеграцию функции с индексом Jira.")
            )),
            Map.entry("mail_handler", List.of(
                    Finding.of("NC_ACTOR", "Проверь доверие к отправителю и права обработки письма."),
                    Finding.of("NC_BINDINGS", "Проверь разбор сырого письма, кодировок и вложений."),
                    Finding.of("NC_REPEAT", "Проверь защиту от повторной обработки одного и того же письма.")
            )),
            Map.entry("rest_endpoint", List.of(
                    Finding.of("NC_ACTOR", "Проверь разрешения на вызов endpoint и доступ к запрашиваемым задачам."),
                    Finding.of("NC_OUTCOME", "Проверь HTTP-ответы, коды ошибок и разбор реального HTTP-входа.")
            )),
            Map.entry("fragment", List.of(
                    Finding.of("NC_FORM", "Проверь отображение (render) и видимость фрагмента в нужном месте UI."),
                    Finding.of("NC_ACTOR", "Проверь контроль доступа к действию отдельно от видимости в UI.")
            ))
    );

    private DraftVerifier() {
    }

    static List<Finding> notCheckableFor(String kind) {
        return NOT_CHECKABLE.getOrDefault(kind, List.of());
    }

    static Result verify(String kind, String source, DraftConfig config, Predicate<String> cardAvailable) {
        List<Finding> notCheckable = notCheckableFor(kind);
        ScanResult scan = GroovyDraftScanner.scan(source);
        if (!scan.ok()) {
            return new Result(STATUS_UNPARSEABLE, List.of(), List.of(), List.of(), notCheckable);
        }
        Context ctx = new Context(kind, config == null ? DraftConfig.EMPTY : config, scan.tokens(), scan.imports(), cardAvailable);
        List<Finding> errors = new ArrayList<>();
        List<Finding> warnings = new ArrayList<>();
        List<Finding> questions = new ArrayList<>();

        // Rules evaluated in exact specification table order (top-to-bottom)
        if ("listener".equals(kind)) {
            checkDoubleFire(ctx, errors, warnings);
            checkTimestampInsteadOfBundle(ctx, warnings);
            checkIndependentEffectGuard(ctx, warnings);
        }
        if ("script_field".equals(kind)) {
            checkViewerSensitiveCachedField(ctx, errors);
        }
        if (READONLY_WRITE_KINDS.contains(kind)) {
            checkWriteInReadonlyKind(ctx, errors);
        }
        if ("post_function".equals(kind)) {
            checkSelfUpdateOrTransition(ctx, errors);
            checkSetAfterSave(ctx, warnings);
        }
        if (WORKFLOW_BINDINGS.containsKey(kind)) {
            checkUnknownBinding(ctx, errors);
        }
        if ("behaviour".equals(kind)) {
            checkIssueWriteInBehaviour(ctx, errors);
            checkPriorityToStringComparison(ctx, warnings);
            checkUnsafeUnderlyingIssue(ctx, warnings);
        }
        if (FOREIGN_BINDING_KINDS.contains(kind)) {
            checkForeignBinding(ctx, errors, warnings);
        }
        if ("scheduled_job".equals(kind)) {
            checkUnboundedJqlSearch(ctx, warnings);
        }
        // Rules for all kinds
        checkCloudRestInDc(ctx, errors, warnings);
        checkHardcodedAdmin(ctx, errors, warnings);
        checkLiteralJiraIds(ctx, questions);
        checkCommentsInSource(scan.hasComments(), errors);
        checkStdoutPrint(ctx, errors, warnings);
        checkSetLabelsBulkMethod(ctx, warnings);
        checkPreferHapi(ctx, errors, warnings);
        checkLoopNotEach(ctx, warnings);

        return new Result(STATUS_CHECKED, List.copyOf(errors), List.copyOf(warnings), List.copyOf(questions), notCheckable);
    }

    private static final class Context {
        final String kind;
        final DraftConfig config;
        final List<Token> tokens;
        final ImportTable imports;
        final Predicate<String> cardAvailable;
        final int[] match;
        final int[] parentBlock; // index of enclosing '{' token, or -1 for top-level
        final int[] enclosingCall; // index of enclosing call ident for direct arg (allowing 1 optional '['), or -1
        final Map<Integer, Map<String, Integer>> blockDecls; // blockOpenIdx (-1 for top) -> (varName -> firstDeclTokenIdx)
        final List<Stmt> topStmts;

        Context(String kind, DraftConfig config, List<Token> tokens, ImportTable imports, Predicate<String> cardAvailable) {
            this.kind = kind;
            this.config = config;
            this.tokens = tokens;
            this.imports = imports;
            this.cardAvailable = cardAvailable;
            int n = tokens.size();
            this.match = new int[n];
            this.parentBlock = new int[n];
            this.enclosingCall = new int[n];
            this.blockDecls = new HashMap<>();
            java.util.Arrays.fill(match, -1);
            java.util.Arrays.fill(parentBlock, -1);
            java.util.Arrays.fill(enclosingCall, -1);

            Deque<Integer> delims = new ArrayDeque<>();
            Deque<Integer> blocks = new ArrayDeque<>();
            // Track enclosing call name in O(N): each frame is {kind: 0=callParen, 1=otherParen, 2=bracket, 3=brace, callIdentIdx}
            Deque<int[]> callFrames = new ArrayDeque<>();
            for (int i = 0; i < n; i++) {
                Token t = tokens.get(i);
                parentBlock[i] = blocks.isEmpty() ? -1 : blocks.peek();
                if (!callFrames.isEmpty()) {
                    int[] topFrame = callFrames.peek();
                    if (topFrame[0] == 0) {
                        enclosingCall[i] = topFrame[1];
                    } else if (topFrame[0] == 2 && callFrames.size() >= 2) {
                        // One optional '[' directly inside call '('
                        Iterator<int[]> it = callFrames.iterator();
                        it.next();
                        int[] beneath = it.next();
                        if (beneath[0] == 0) {
                            enclosingCall[i] = beneath[1];
                        }
                    }
                }
                if (t.isDelim("(") || t.isDelim("[") || t.isDelim("{") || t.kind() == Kind.GSTRING_EXPR_START) {
                    delims.push(i);
                    if (t.isDelim("{")) {
                        blocks.push(i);
                        callFrames.push(new int[]{3, -1});
                    } else if (t.isDelim("(")) {
                        int callIdx = (i > 0 && tokens.get(i - 1).kind() == Kind.IDENT) ? i - 1 : -1;
                        callFrames.push(new int[]{callIdx >= 0 ? 0 : 1, callIdx});
                    } else if (t.isDelim("[")) {
                        callFrames.push(new int[]{2, -1});
                    } else {
                        callFrames.push(new int[]{3, -1});
                    }
                } else if (t.isDelim(")") || t.isDelim("]") || t.isDelim("}") || t.kind() == Kind.GSTRING_EXPR_END) {
                    if (!delims.isEmpty()) {
                        int open = delims.pop();
                        match[open] = i;
                        match[i] = open;
                        if (!callFrames.isEmpty()) callFrames.pop();
                        if (t.isDelim("}") && !blocks.isEmpty() && blocks.peek() == open) {
                            blocks.pop();
                            parentBlock[i] = blocks.isEmpty() ? -1 : blocks.peek();
                        }
                    }
                }
            }

            this.topStmts = splitStatements(tokens, match, 0, n);
            collectDeclarations();
        }

        private void collectDeclarations() {
            int n = tokens.size();
            for (int i = 0; i < n; i++) {
                Token t = tokens.get(i);
                // 1. Closure parameters: { a, b -> ... } or { Type a -> ... }
                if (t.isDelim("{") && match[i] > i) {
                    int arrow = findClosureArrow(i + 1, match[i]);
                    if (arrow > i) {
                        recordParamNames(i, i + 1, arrow);
                    }
                }
                // 2. Method declaration parameters: def/Type name(params) { ... }
                if (t.isDelim("(") && match[i] > i && i > 0 && tokens.get(i - 1).kind() == Kind.IDENT) {
                    int afterParen = skipNewlines(match[i] + 1);
                    if (afterParen < n && tokens.get(afterParen).isDelim("{")) {
                        // Exclude control statements: if/while/for/switch/catch/synchronized
                        String prev = tokens.get(i - 1).text();
                        if ("catch".equals(prev) || "for".equals(prev)) {
                            recordForOrCatchVar(afterParen, i + 1, match[i]);
                        } else if (!Set.of("if", "while", "switch", "synchronized").contains(prev)) {
                            // Check if preceded by a declaration modifier/type
                            if (i >= 2 && (tokens.get(i - 2).kind() == Kind.IDENT || tokens.get(i - 2).isDelim("]"))) {
                                recordParamNames(afterParen, i + 1, match[i]);
                            }
                        }
                    }
                }
                // 3. Local variable declaration at statement start: def x [= ...], Type x [= ...]
                if (t.kind() == Kind.IDENT && isStatementStart(i)) {
                    if (DECL_KEYWORDS.contains(t.text())) {
                        int next = skipNewlines(i + 1);
                        // Could be "final def x" or "final Type x"
                        if ("final".equals(t.text()) && next < n && tokens.get(next).kind() == Kind.IDENT) {
                            int afterSecond = skipNewlines(next + 1);
                            if (afterSecond < n && tokens.get(afterSecond).kind() == Kind.IDENT) {
                                next = afterSecond;
                            }
                        }
                        if (next < n && tokens.get(next).kind() == Kind.IDENT) {
                            int afterName = next + 1;
                            if (afterName >= n || tokens.get(afterName).isBoundary()
                                    || tokens.get(afterName).isOp("=") || tokens.get(afterName).isDelim(",")) {
                                recordDecl(parentBlock[i], tokens.get(next).text(), next);
                            }
                        }
                    } else if (!NON_DECL_FIRST.contains(t.text()) && Character.isUpperCase(t.text().charAt(0))) {
                        // Capitalized TypeName varName [= ...]
                        int next = skipNewlines(i + 1);
                        if (next < n && tokens.get(next).kind() == Kind.IDENT) {
                            int afterName = next + 1;
                            if (afterName >= n || tokens.get(afterName).isBoundary()
                                    || tokens.get(afterName).isOp("=") || tokens.get(afterName).isDelim(",")) {
                                recordDecl(parentBlock[i], tokens.get(next).text(), next);
                            }
                        }
                    }
                }
            }
        }

        private int findClosureArrow(int from, int limit) {
            int i = from;
            while (i < limit) {
                Token t = tokens.get(i);
                if (t.isOp("->")) return i;
                if (t.isDelim("{") || t.isDelim(";") || t.kind() == Kind.NEWLINE || t.isOp("=")) return -1;
                if ((t.isDelim("(") || t.isDelim("[")) && match[i] > i) {
                    i = match[i] + 1;
                    continue;
                }
                i++;
            }
            return -1;
        }

        private void recordParamNames(int blockOpenIdx, int from, int to) {
            int i = from;
            int lastIdent = -1;
            while (i < to) {
                Token t = tokens.get(i);
                if (t.isDelim(",")) {
                    if (lastIdent >= 0) {
                        recordDecl(blockOpenIdx, tokens.get(lastIdent).text(), lastIdent);
                        lastIdent = -1;
                    }
                    i++;
                    continue;
                }
                if (t.isOp("=")) {
                    if (lastIdent >= 0) {
                        recordDecl(blockOpenIdx, tokens.get(lastIdent).text(), lastIdent);
                        lastIdent = -1;
                    }
                    // Skip default value until ','
                    i++;
                    while (i < to && !tokens.get(i).isDelim(",")) {
                        if ((tokens.get(i).isDelim("(") || tokens.get(i).isDelim("[") || tokens.get(i).isDelim("{"))
                                && match[i] > i) {
                            i = match[i] + 1;
                        } else {
                            i++;
                        }
                    }
                    continue;
                }
                if (t.kind() == Kind.IDENT) {
                    lastIdent = i;
                }
                i++;
            }
            if (lastIdent >= 0) {
                recordDecl(blockOpenIdx, tokens.get(lastIdent).text(), lastIdent);
            }
        }

        private void recordForOrCatchVar(int blockOpenIdx, int from, int to) {
            int lastIdent = -1;
            for (int i = from; i < to; i++) {
                Token t = tokens.get(i);
                if (t.isIdent("in") || t.isOp(":") || t.isOp("=") || t.isDelim(";")) {
                    break;
                }
                if (t.kind() == Kind.IDENT) {
                    lastIdent = i;
                }
            }
            if (lastIdent >= 0) {
                recordDecl(blockOpenIdx, tokens.get(lastIdent).text(), lastIdent);
            }
        }

        private void recordDecl(int blockOpenIdx, String name, int declIdx) {
            blockDecls.computeIfAbsent(blockOpenIdx, k -> new HashMap<>()).putIfAbsent(name, declIdx);
        }

        boolean isShadowed(int tokenIdx, String name) {
            int block = parentBlock[tokenIdx];
            while (true) {
                Map<String, Integer> decls = blockDecls.get(block);
                if (decls != null) {
                    Integer declPos = decls.get(name);
                    if (declPos != null && declPos <= tokenIdx) {
                        return true;
                    }
                }
                if (block == -1) return false;
                block = parentBlock[block];
            }
        }

        boolean isStatementStart(int idx) {
            if (idx == 0) return true;
            Token prev = tokens.get(idx - 1);
            return prev.isBoundary() || prev.isDelim("{") || prev.isDelim("}") || prev.isOp("->");
        }

        int skipNewlines(int idx) {
            int n = tokens.size();
            while (idx < n && tokens.get(idx).kind() == Kind.NEWLINE) idx++;
            return idx;
        }

        boolean isDot(int idx) {
            return idx >= 0 && idx < tokens.size() && (tokens.get(idx).isOp(".") || tokens.get(idx).isOp("?."));
        }

        boolean isCallSite(int identIdx) {
            if (identIdx < 0 || identIdx >= tokens.size() || tokens.get(identIdx).kind() != Kind.IDENT) return false;
            // Exclude method pointer .& and spread *.
            if (identIdx > 0 && (tokens.get(identIdx - 1).isOp(".&") || tokens.get(identIdx - 1).isOp("*."))) {
                return false;
            }
            int next = identIdx + 1;
            if (next >= tokens.size()) return false;
            Token t = tokens.get(next);
            return t.isDelim("(") || t.isDelim("{");
        }

        /** Returns index immediately after the call (including trailing closure if any), or -1 if not a call. */
        int callEnd(int identIdx) {
            if (!isCallSite(identIdx)) return -1;
            int next = identIdx + 1;
            if (tokens.get(next).isDelim("(")) {
                int closeParen = match[next];
                if (closeParen < 0) return -1;
                int after = closeParen + 1;
                if (after < tokens.size() && tokens.get(after).isDelim("{") && match[after] > after) {
                    return match[after] + 1;
                }
                return after;
            }
            if (tokens.get(next).isDelim("{") && match[next] > next) {
                return match[next] + 1;
            }
            return -1;
        }

        /** Matches canonical class reference (FQCN or imported/aliased simple name) starting at idx; returns end index or -1. */
        int matchClassRef(int idx, String fqcn, boolean autoImported) {
            int n = tokens.size();
            if (idx < 0 || idx >= n || tokens.get(idx).kind() != Kind.IDENT) return -1;
            // Try FQCN first
            String[] parts = fqcn.split("\\.");
            if (tokens.get(idx).text().equals(parts[0])) {
                int cur = idx;
                boolean allMatch = true;
                for (int p = 0; p < parts.length; p++) {
                    if (cur >= n || !tokens.get(cur).isIdent(parts[p])) {
                        allMatch = false;
                        break;
                    }
                    cur++;
                    if (p + 1 < parts.length) {
                        if (cur >= n || !tokens.get(cur).isOp(".")) {
                            allMatch = false;
                            break;
                        }
                        cur++;
                    }
                }
                if (allMatch) {
                    return cur;
                }
            }
            // Try simple/aliased name (not preceded by '.' or '?.')
            if (idx > 0 && isDot(idx - 1)) return -1;
            String ident = tokens.get(idx).text();
            if (!isShadowed(idx, ident) && imports.matchesClassName(ident, fqcn, autoImported)) {
                return idx + 1;
            }
            return -1;
        }

        /** Matches EventType.<constName> or static import of it; returns end index or -1. */
        int matchEventTypeConst(int idx, String constName) {
            int n = tokens.size();
            if (idx < 0 || idx >= n || tokens.get(idx).kind() != Kind.IDENT) return -1;
            int clsEnd = matchClassRef(idx, FQCN_EVENT_TYPE, false);
            if (clsEnd > 0 && clsEnd + 1 < n && isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent(constName)) {
                return clsEnd + 2;
            }
            if ((idx == 0 || !isDot(idx - 1)) && imports.matchesStaticMember(tokens.get(idx).text(), FQCN_EVENT_TYPE, constName)) {
                return idx + 1;
            }
            return -1;
        }

        /** Matches ComponentAccessor.(prop | getProp()) starting at idx; returns end index or -1. */
        int matchComponentAccessorMember(int idx, String propName, String getterName) {
            int n = tokens.size();
            int caEnd = matchClassRef(idx, FQCN_COMPONENT_ACCESSOR, false);
            if (caEnd < 0 || caEnd + 1 >= n || !isDot(caEnd)) return -1;
            Token member = tokens.get(caEnd + 1);
            if (member.isIdent(propName)) {
                return caEnd + 2;
            }
            if (member.isIdent(getterName) && caEnd + 2 < n && tokens.get(caEnd + 2).isDelim("(")
                    && match[caEnd + 2] == caEnd + 3) {
                return caEnd + 4;
            }
            return -1;
        }
    }

    private static List<Stmt> splitStatements(List<Token> tokens, int[] match, int from, int to) {
        List<Stmt> stmts = new ArrayList<>();
        int i = from;
        while (i < to) {
            while (i < to && tokens.get(i).isBoundary()) i++;
            if (i >= to) break;
            int start = i;
            // Handle control-flow headers whose single-statement body may appear on the next line (e.g. `if (cond)\n stmt`)
            if (tokens.get(i).isIdent("if") || tokens.get(i).isIdent("while")
                    || tokens.get(i).isIdent("for") || tokens.get(i).isIdent("synchronized")) {
                int cur = i + 1;
                while (cur < to && tokens.get(cur).kind() == Kind.NEWLINE) cur++;
                if (cur < to && tokens.get(cur).isDelim("(") && match[cur] > cur && match[cur] < to) {
                    i = match[cur] + 1;
                    while (i < to && tokens.get(i).kind() == Kind.NEWLINE) i++;
                }
            }
            while (i < to) {
                Token t = tokens.get(i);
                if (t.isBoundary()) break;
                if ((t.isDelim("(") || t.isDelim("[") || t.isDelim("{") || t.kind() == Kind.GSTRING_EXPR_START)
                        && match[i] > i) {
                    i = match[i] + 1;
                    // Check for trailing `else` after a block/body of `if`
                    int look = i;
                    while (look < to && tokens.get(look).kind() == Kind.NEWLINE) look++;
                    if (look < to && tokens.get(look).isIdent("else")) {
                        i = look + 1;
                        while (i < to && tokens.get(i).kind() == Kind.NEWLINE) i++;
                    }
                    continue;
                }
                i++;
            }
            if (i > start) {
                stmts.add(new Stmt(start, i));
            }
        }
        return stmts;
    }

    // =========================================================================
    // Rule 1: DOUBLE_FIRE_SUBSCRIPTION (listener, ERROR/WARNING)
    // =========================================================================
    private static void checkDoubleFire(Context ctx, List<Finding> errors, List<Finding> warnings) {
        List<String> events = ctx.config.events();
        if (events == null || !events.contains("ISSUE_ASSIGNED") || !events.contains("ISSUE_UPDATED")) {
            return;
        }
        if (hasRecognizedDoubleFireGuard(ctx)) {
            return;
        }
        boolean usesEventTypeId = false;
        for (Token t : ctx.tokens) {
            if (t.isIdent("eventTypeId") || t.isIdent("getEventTypeId")) {
                usesEventTypeId = true;
                break;
            }
        }
        if (usesEventTypeId) {
            warnings.add(Finding.of("DOUBLE_FIRE_SUBSCRIPTION",
                    "Слушатель подписан и на ISSUE_ASSIGNED, и на ISSUE_UPDATED: фильтр eventTypeId не распознан как ранний guard. Проверь фильтр или оставь одно событие."));
        } else {
            errors.add(Finding.of("DOUBLE_FIRE_SUBSCRIPTION",
                    "Слушатель подписан одновременно на ISSUE_ASSIGNED и ISSUE_UPDATED без фильтра по eventTypeId. Оставь одно событие или добавь ранний guard по EventType."));
        }
    }

    private static boolean hasRecognizedDoubleFireGuard(Context ctx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (Stmt stmt : ctx.topStmts) {
            int s = stmt.start();
            int e = stmt.end();
            if (tokens.get(s).isIdent("if")) {
                int lp = ctx.skipNewlines(s + 1);
                if (lp >= e || !tokens.get(lp).isDelim("(")) return false;
                int rp = ctx.match[lp];
                if (rp < 0 || rp >= e) return false;
                // Body must be ONLY empty return or { return }
                if (!isEmptyReturnOnlyBody(ctx, rp + 1, e)) {
                    return false;
                }
                // Check condition disjunction
                int condKind = classifyDoubleFireCondition(ctx, lp + 1, rp);
                if (condKind == 2) {
                    return true; // Found recognized eventTypeId guard!
                }
                if (condKind == 1) {
                    continue; // Allowed prelude null/type guard
                }
                return false;
            }
            if (isAllowedPreludeLocalDecl(ctx, s, e)) {
                continue;
            }
            return false;
        }
        return false;
    }

    /** Body must be strictly `return` (no value) or `{ return }` (no other statements). */
    private static boolean isEmptyReturnOnlyBody(Context ctx, int from, int to) {
        int i = ctx.skipNewlines(from);
        if (i >= to) return false;
        List<Token> tokens = ctx.tokens;
        if (tokens.get(i).isDelim("{")) {
            int close = ctx.match[i];
            if (close < 0 || close >= to) return false;
            int afterClose = ctx.skipNewlines(close + 1);
            if (afterClose < to && !tokens.get(afterClose).isBoundary()) return false;
            int inner = ctx.skipNewlines(i + 1);
            if (inner >= close || !tokens.get(inner).isIdent("return")) return false;
            int afterRet = inner + 1;
            while (afterRet < close && tokens.get(afterRet).isBoundary()) afterRet++;
            return afterRet == close;
        }
        if (!tokens.get(i).isIdent("return")) return false;
        int afterRet = i + 1;
        while (afterRet < to && tokens.get(afterRet).isBoundary()) afterRet++;
        return afterRet == to;
    }

    /**
     * Returns 0 if disallowed, 1 if only null/IssueEvent guards, 2 if contains eventTypeId != EventType.ISSUE_{ASSIGNED,UPDATED}_ID
     * and all other top-level || disjuncts are null/IssueEvent guards.
     */
    private static int classifyDoubleFireCondition(Context ctx, int from, int to) {
        List<int[]> disjuncts = splitTopLevelDisjunction(ctx, from, to);
        if (disjuncts.isEmpty()) return 0;
        boolean hasEventTypeAtom = false;
        for (int[] d : disjuncts) {
            int a = d[0], b = d[1];
            if (isEventTypeNotEqualAtom(ctx, a, b)) {
                hasEventTypeAtom = true;
            } else if (!isNullOrIssueEventGuardAtom(ctx, a, b)) {
                return 0;
            }
        }
        return hasEventTypeAtom ? 2 : 1;
    }

    private static List<int[]> splitTopLevelDisjunction(Context ctx, int from, int to) {
        List<int[]> parts = new ArrayList<>();
        int start = from;
        int i = from;
        while (i < to) {
            Token t = ctx.tokens.get(i);
            if ((t.isDelim("(") || t.isDelim("[") || t.isDelim("{")) && ctx.match[i] > i) {
                i = ctx.match[i] + 1;
                continue;
            }
            if (t.isOp("||")) {
                parts.add(new int[]{start, i});
                start = i + 1;
            }
            i++;
        }
        if (start < to) {
            parts.add(new int[]{start, to});
        }
        return parts;
    }

    private static int[] trimParensAndNewlines(Context ctx, int from, int to) {
        int a = from, b = to;
        while (a < b) {
            while (a < b && ctx.tokens.get(a).kind() == Kind.NEWLINE) a++;
            while (a < b && ctx.tokens.get(b - 1).kind() == Kind.NEWLINE) b--;
            if (a < b && ctx.tokens.get(a).isDelim("(") && ctx.match[a] == b - 1) {
                a++;
                b--;
            } else {
                break;
            }
        }
        return new int[]{a, b};
    }

    private static boolean isEventTypeNotEqualAtom(Context ctx, int from, int to) {
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        // Find top-level !=
        int neq = -1;
        for (int i = a; i < b; i++) {
            Token t = ctx.tokens.get(i);
            if ((t.isDelim("(") || t.isDelim("[") || t.isDelim("{")) && ctx.match[i] > i) {
                i = ctx.match[i];
                continue;
            }
            if (t.isOp("!=")) {
                if (neq >= 0) return false;
                neq = i;
            }
        }
        if (neq < 0) return false;
        return (isEventTypeIdAccess(ctx, a, neq) && isAssignedOrUpdatedConst(ctx, neq + 1, b))
                || (isAssignedOrUpdatedConst(ctx, a, neq) && isEventTypeIdAccess(ctx, neq + 1, b));
    }

    private static boolean isEventTypeIdAccess(Context ctx, int from, int to) {
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        if (a + 2 >= b) return false;
        if (!ctx.tokens.get(a).isIdent("event") || ctx.isShadowed(a, "event") || !ctx.isDot(a + 1)) return false;
        Token m = ctx.tokens.get(a + 2);
        if (m.isIdent("eventTypeId")) return a + 3 == b;
        if (m.isIdent("getEventTypeId") && a + 4 == b - 1
                && ctx.tokens.get(a + 3).isDelim("(") && ctx.tokens.get(a + 4).isDelim(")")) {
            return true;
        }
        return false;
    }

    private static boolean isAssignedOrUpdatedConst(Context ctx, int from, int to) {
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        int end1 = ctx.matchEventTypeConst(a, "ISSUE_ASSIGNED_ID");
        if (end1 == b) return true;
        int end2 = ctx.matchEventTypeConst(a, "ISSUE_UPDATED_ID");
        return end2 == b;
    }

    private static boolean isNullOrIssueEventGuardAtom(Context ctx, int from, int to) {
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        if (a >= b) return false;
        List<Token> tokens = ctx.tokens;
        // event == null or null == event
        if (b - a == 3 && tokens.get(a + 1).isOp("==")) {
            boolean leftEv = tokens.get(a).isIdent("event") && !ctx.isShadowed(a, "event") && tokens.get(a + 2).isIdent("null");
            boolean rightEv = tokens.get(a).isIdent("null") && tokens.get(a + 2).isIdent("event") && !ctx.isShadowed(a + 2, "event");
            if (leftEv || rightEv) return true;
        }
        // !(event instanceof IssueEvent)
        if (tokens.get(a).isOp("!")) {
            int[] inner = trimParensAndNewlines(ctx, a + 1, b);
            int ia = inner[0], ib = inner[1];
            if (ia + 2 < ib && tokens.get(ia).isIdent("event") && !ctx.isShadowed(ia, "event")
                    && tokens.get(ia + 1).isIdent("instanceof")) {
                int clsEnd = ctx.matchClassRef(ia + 2, FQCN_ISSUE_EVENT, false);
                return clsEnd == ib;
            }
        }
        return false;
    }

    private static boolean isAllowedPreludeLocalDecl(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        int i = from;
        if (i >= to || tokens.get(i).kind() != Kind.IDENT) return false;
        String first = tokens.get(i).text();
        if (!DECL_KEYWORDS.contains(first) && !Character.isUpperCase(first.charAt(0))) return false;
        if (NON_DECL_FIRST.contains(first)) return false;
        i++;
        if ("final".equals(first) && i + 1 < to && tokens.get(i).kind() == Kind.IDENT && tokens.get(i + 1).kind() == Kind.IDENT) {
            i++;
        }
        if (i >= to || tokens.get(i).kind() != Kind.IDENT) return false;
        i++;
        if (i == to) return true; // no initializer
        if (!tokens.get(i).isOp("=")) return false;
        i++;
        // Must be scalar literal: STRING, NUMBER, true, false, null, or -NUMBER
        if (i == to - 1) {
            Token v = tokens.get(i);
            return v.kind() == Kind.STRING || v.kind() == Kind.NUMBER
                    || v.isIdent("true") || v.isIdent("false") || v.isIdent("null");
        }
        if (i == to - 2 && (tokens.get(i).isOp("-") || tokens.get(i).isOp("+"))
                && tokens.get(i + 1).kind() == Kind.NUMBER) {
            return true;
        }
        return false;
    }

    // =========================================================================
    // Rule 2: TIMESTAMP_INSTEAD_OF_BUNDLE (listener, WARNING)
    // =========================================================================
    private static void checkTimestampInsteadOfBundle(Context ctx, List<Finding> warnings) {
        boolean cfgMatch = Boolean.TRUE.equals(ctx.config.excludeCreate())
                || (ctx.config.events() != null && ctx.config.events().contains("ISSUE_ASSIGNED"));
        if (!cfgMatch) return;

        int firstTsIdx = findFirstCreatedTimestampComparison(ctx);
        if (firstTsIdx < 0) return;

        if (hasPriorBundleSuppression(ctx, firstTsIdx)) return;

        warnings.add(Finding.of("TIMESTAMP_INSTEAD_OF_BUNDLE",
                "Исключение создания проверяется через сравнение .created/timestamp вместо анализа bundle событий (ISSUE_CREATED_ID)."));
    }

    private static int findFirstCreatedTimestampComparison(Context ctx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 1; i < n; i++) {
            if (!ctx.isDot(i - 1)) continue;
            Token t = tokens.get(i);
            int end;
            if (t.isIdent("created")) {
                end = i + 1;
            } else if (t.isIdent("getCreated") && i + 1 < n && tokens.get(i + 1).isDelim("(") && ctx.match[i + 1] == i + 2) {
                end = i + 3;
            } else {
                continue;
            }
            // Check if receiver of .after(...) / .before(...)
            if (end + 1 < n && ctx.isDot(end)
                    && (tokens.get(end + 1).isIdent("after") || tokens.get(end + 1).isIdent("before"))
                    && ctx.isCallSite(end + 1)) {
                return i;
            }
            // Check if left operand of comparison op
            if (end < n && tokens.get(end).kind() == Kind.OP && COMPARISON_OPS.contains(tokens.get(end).text())) {
                return i;
            }
            // Check if right operand of comparison op (walk back over receiver chain)
            int chainStart = walkBackChainStart(tokens, ctx.match, i - 1);
            if (chainStart > 0 && tokens.get(chainStart - 1).kind() == Kind.OP
                    && COMPARISON_OPS.contains(tokens.get(chainStart - 1).text())) {
                return i;
            }
            // Check if argument of .after(...) / .before(...)
            if (isInsideAfterOrBeforeArg(ctx, i)) {
                return i;
            }
        }
        return -1;
    }

    private static int walkBackChainStart(List<Token> tokens, int[] match, int dotIdx) {
        int cur = dotIdx - 1;
        while (cur >= 0) {
            Token t = tokens.get(cur);
            if (t.isDelim(")") && match[cur] >= 0) {
                cur = match[cur] - 1;
                continue;
            }
            if (t.kind() == Kind.IDENT) {
                if (cur >= 2 && (tokens.get(cur - 1).isOp(".") || tokens.get(cur - 1).isOp("?."))) {
                    cur -= 2;
                    continue;
                }
                return cur;
            }
            break;
        }
        return Math.max(0, cur + 1);
    }

    private static boolean isInsideAfterOrBeforeArg(Context ctx, int idx) {
        // Walk backwards to enclosing '('
        int depth = 0;
        for (int j = idx - 1; j >= 0; j--) {
            Token t = ctx.tokens.get(j);
            if (t.isDelim(")") || t.isDelim("]") || t.isDelim("}")) depth++;
            else if (t.isDelim("(")) {
                if (depth == 0) {
                    return j >= 2 && ctx.isDot(j - 2)
                            && (ctx.tokens.get(j - 1).isIdent("after") || ctx.tokens.get(j - 1).isIdent("before"));
                }
                depth--;
            } else if (t.isDelim("[") || t.isDelim("{")) {
                if (depth == 0) return false;
                depth--;
            }
        }
        return false;
    }

    private static boolean hasPriorBundleSuppression(Context ctx, int beforeIdx) {
        List<Token> tokens = ctx.tokens;
        for (Stmt stmt : ctx.topStmts) {
            if (stmt.start() >= beforeIdx) break;
            int s = stmt.start();
            int e = Math.min(stmt.end(), beforeIdx);
            // Case 1: top-level if (...) checking bundle with return branch (not binding.hasVariable('bundle'))
            if (tokens.get(s).isIdent("if")) {
                int lp = ctx.skipNewlines(s + 1);
                if (lp < e && tokens.get(lp).isDelim("(") && ctx.match[lp] > lp && ctx.match[lp] < e) {
                    int rp = ctx.match[lp];
                    if (referencesBundleAsVar(ctx, lp + 1, rp) && isReturnBranch(ctx, rp + 1, e)) {
                        return true;
                    }
                }
            }
            // Case 2: reads bundle.events / bundle.getEvents() and compares eventTypeId with EventType.ISSUE_CREATED_ID
            if (readsBundleEventsWithIssueCreatedCheck(ctx, s, e)) {
                return true;
            }
        }
        return false;
    }

    private static boolean referencesBundleAsVar(Context ctx, int from, int to) {
        for (int i = from; i < to; i++) {
            Token t = ctx.tokens.get(i);
            if (t.isIdent("bundle") && !ctx.isShadowed(i, "bundle") && (i == 0 || !ctx.isDot(i - 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean readsBundleEventsWithIssueCreatedCheck(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        boolean hasBundleEvents = false;
        boolean hasIssueCreatedComparison = false;
        for (int i = from; i < to; i++) {
            Token t = tokens.get(i);
            if (t.isIdent("bundle") && !ctx.isShadowed(i, "bundle") && (i == 0 || !ctx.isDot(i - 1))
                    && i + 2 < to && ctx.isDot(i + 1)
                    && (tokens.get(i + 2).isIdent("events") || tokens.get(i + 2).isIdent("getEvents"))) {
                hasBundleEvents = true;
            }
            // Require an actual == or != comparison between eventTypeId/getEventTypeId() and EventType.ISSUE_CREATED_ID
            if (t.isOp("==") || t.isOp("!=")) {
                boolean leftIsEventTypeId = endsWithEventTypeId(ctx, from, i);
                boolean rightIsCreated = ctx.matchEventTypeConst(ctx.skipNewlines(i + 1), "ISSUE_CREATED_ID") > 0;
                boolean rightIsEventTypeId = startsWithEventTypeId(ctx, ctx.skipNewlines(i + 1), to);
                boolean leftIsCreated = endsWithIssueCreatedConst(ctx, from, i);
                if ((leftIsEventTypeId && rightIsCreated) || (leftIsCreated && rightIsEventTypeId)) {
                    hasIssueCreatedComparison = true;
                }
            }
        }
        return hasBundleEvents && hasIssueCreatedComparison;
    }

    private static boolean endsWithEventTypeId(Context ctx, int from, int opIdx) {
        int cur = opIdx - 1;
        while (cur >= from && ctx.tokens.get(cur).kind() == Kind.NEWLINE) cur--;
        if (cur < from) return false;
        Token t = ctx.tokens.get(cur);
        if (t.isIdent("eventTypeId")) return true;
        return t.isDelim(")") && cur >= from + 2 && ctx.tokens.get(cur - 1).isDelim("(")
                && ctx.tokens.get(cur - 2).isIdent("getEventTypeId");
    }

    private static boolean startsWithEventTypeId(Context ctx, int idx, int to) {
        // Scan forward over receiver chain up to comparison end
        for (int k = idx; k < to; k++) {
            Token t = ctx.tokens.get(k);
            if (t.isIdent("eventTypeId") || t.isIdent("getEventTypeId")) return true;
            if (t.kind() != Kind.IDENT && !ctx.isDot(k)) break;
        }
        return false;
    }

    private static boolean endsWithIssueCreatedConst(Context ctx, int from, int opIdx) {
        int cur = opIdx - 1;
        while (cur >= from && ctx.tokens.get(cur).kind() == Kind.NEWLINE) cur--;
        if (cur < from) return false;
        int start = walkBackChainStart(ctx.tokens, ctx.match, cur + 1);
        if (start < from) start = from;
        int matched = ctx.matchEventTypeConst(start, "ISSUE_CREATED_ID");
        if (matched == cur + 1) return true;
        return ctx.matchEventTypeConst(cur, "ISSUE_CREATED_ID") == cur + 1;
    }

    /** Single-statement `return` (with or without value) or block `{ ... return }` at that block's own depth. */
    private static boolean isReturnBranch(Context ctx, int from, int to) {
        int i = ctx.skipNewlines(from);
        if (i >= to) return false;
        List<Token> tokens = ctx.tokens;
        if (tokens.get(i).isIdent("return")) return true;
        if (tokens.get(i).isDelim("{") && ctx.match[i] > i && ctx.match[i] < to) {
            int close = ctx.match[i];
            List<Stmt> inner = splitStatements(tokens, ctx.match, i + 1, close);
            if (inner.isEmpty()) return false;
            Stmt last = inner.get(inner.size() - 1);
            return tokens.get(last.start()).isIdent("return");
        }
        return false;
    }

    private static boolean isReturnOrThrowBranch(Context ctx, int from, int to) {
        int i = ctx.skipNewlines(from);
        if (i >= to) return false;
        List<Token> tokens = ctx.tokens;
        if (tokens.get(i).isIdent("return") || tokens.get(i).isIdent("throw")) return true;
        if (tokens.get(i).isDelim("{") && ctx.match[i] > i && ctx.match[i] < to) {
            int close = ctx.match[i];
            List<Stmt> inner = splitStatements(tokens, ctx.match, i + 1, close);
            if (inner.isEmpty()) return false;
            Stmt last = inner.get(inner.size() - 1);
            return tokens.get(last.start()).isIdent("return") || tokens.get(last.start()).isIdent("throw");
        }
        return false;
    }

    // =========================================================================
    // Rule 3: INDEPENDENT_EFFECT_GUARD (listener, WARNING)
    // =========================================================================
    private static void checkIndependentEffectGuard(Context ctx, List<Finding> warnings) {
        if (matchesMailEffectGuard(ctx) || matchesWatcherLabelEffectGuard(ctx)) {
            warnings.add(Finding.of("INDEPENDENT_EFFECT_GUARD",
                    "Проверь, должен ли второй эффект выполняться независимо; если да, ограничь выход веткой первого эффекта."));
        }
    }

    private static boolean matchesMailEffectGuard(Context ctx) {
        List<Token> tokens = ctx.tokens;
        int stmtCount = ctx.topStmts.size();
        // O(N) precomputation: last Mail.send statement index, and max Users.runAs(actor){.addComment} before it
        int lastMailSendIdx = -1;
        for (int j = stmtCount - 1; j >= 0; j--) {
            Stmt st = ctx.topStmts.get(j);
            if (containsHapiMailSend(ctx, st.start(), st.end())) {
                lastMailSendIdx = j;
                break;
            }
        }
        if (lastMailSendIdx < 2) return false;

        Map<String, Integer> maxRunAsCommentBeforeMail = new HashMap<>();
        for (int j = 0; j < lastMailSendIdx; j++) {
            Stmt st = ctx.topStmts.get(j);
            collectRunAsWithAddCommentActors(ctx, st.start(), st.end(), j, maxRunAsCommentBeforeMail);
        }
        if (maxRunAsCommentBeforeMail.isEmpty()) return false;

        for (int idx = 0; idx < lastMailSendIdx; idx++) {
            Stmt stmt = ctx.topStmts.get(idx);
            if (!tokens.get(stmt.start()).isIdent("if")) continue;
            int lp = ctx.skipNewlines(stmt.start() + 1);
            if (lp >= stmt.end() || !tokens.get(lp).isDelim("(")) continue;
            int rp = ctx.match[lp];
            if (rp < 0 || rp >= stmt.end()) continue;
            if (!isReturnBranch(ctx, rp + 1, stmt.end())) continue;

            Set<String> actors = extractMailGuardActors(ctx, lp + 1, rp);
            for (String actor : actors) {
                Integer runAsIdx = maxRunAsCommentBeforeMail.get(actor);
                if (runAsIdx != null && runAsIdx > idx) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> extractMailGuardActors(Context ctx, int from, int to) {
        Set<String> actors = new HashSet<>();
        List<Token> tokens = ctx.tokens;
        for (int[] d : splitTopLevelDisjunction(ctx, from, to)) {
            int[] r = trimParensAndNewlines(ctx, d[0], d[1]);
            int a = r[0], b = r[1];
            if (a >= b || !tokens.get(a).isOp("!")) continue;
            int[] inner = trimParensAndNewlines(ctx, a + 1, b);
            int ia = inner[0], ib = inner[1];
            // !actor?.active or !actor.active
            if (ib - ia == 3 && tokens.get(ia).kind() == Kind.IDENT && ctx.isDot(ia + 1)
                    && tokens.get(ia + 2).isIdent("active")) {
                actors.add(tokens.get(ia).text());
                continue;
            }
            // !receiver.hasPermission(ProjectPermissions.ADD_COMMENTS, issueExpr, actor)
            for (int k = ia + 1; k < ib - 1; k++) {
                if (ctx.isDot(k - 1) && tokens.get(k).isIdent("hasPermission") && tokens.get(k + 1).isDelim("(")
                        && ctx.match[k + 1] == ib - 1) {
                    List<int[]> args = splitCallArgs(ctx, k + 2, ib - 1);
                    if (args.size() == 3 && isProjectPermissionsAddComments(ctx, args.get(0)[0], args.get(0)[1])) {
                        int[] arg3 = trimParensAndNewlines(ctx, args.get(2)[0], args.get(2)[1]);
                        if (arg3[1] - arg3[0] == 1 && tokens.get(arg3[0]).kind() == Kind.IDENT) {
                            actors.add(tokens.get(arg3[0]).text());
                        }
                    }
                }
            }
        }
        return actors;
    }

    private static boolean isProjectPermissionsAddComments(Context ctx, int from, int to) {
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        int clsEnd = ctx.matchClassRef(a, FQCN_PROJECT_PERMISSIONS, false);
        if (clsEnd > 0 && clsEnd + 2 == b && ctx.isDot(clsEnd) && ctx.tokens.get(clsEnd + 1).isIdent("ADD_COMMENTS")) {
            return true;
        }
        return a + 1 == b && ctx.tokens.get(a).kind() == Kind.IDENT
                && ctx.imports.matchesStaticMember(ctx.tokens.get(a).text(), FQCN_PROJECT_PERMISSIONS, "ADD_COMMENTS");
    }

    private static void collectRunAsWithAddCommentActors(Context ctx, int from, int to, int stmtIdx,
                                                         Map<String, Integer> maxIdxByActor) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i < to; i++) {
            int clsEnd = ctx.matchClassRef(i, FQCN_HAPI_USERS, false);
            if (clsEnd > 0 && clsEnd + 2 < to && ctx.isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent("runAs")
                    && tokens.get(clsEnd + 2).isDelim("(")) {
                int rp = ctx.match[clsEnd + 2];
                if (rp < 0 || rp >= to) continue;
                int[] arg = trimParensAndNewlines(ctx, clsEnd + 3, rp);
                if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.IDENT) {
                    String actor = tokens.get(arg[0]).text();
                    int bodyStart = ctx.skipNewlines(rp + 1);
                    if (bodyStart < to && tokens.get(bodyStart).isDelim("{") && ctx.match[bodyStart] > bodyStart) {
                        int bodyEnd = ctx.match[bodyStart];
                        for (int k = bodyStart + 1; k < bodyEnd; k++) {
                            if (ctx.isDot(k - 1) && tokens.get(k).isIdent("addComment") && ctx.isCallSite(k)) {
                                maxIdxByActor.put(actor, stmtIdx);
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean containsHapiMailSend(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i < to; i++) {
            int clsEnd = ctx.matchClassRef(i, FQCN_HAPI_MAIL, false);
            if (clsEnd > 0 && clsEnd + 1 < to && ctx.isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent("send")
                    && ctx.isCallSite(clsEnd + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesWatcherLabelEffectGuard(Context ctx) {
        List<Token> tokens = ctx.tokens;
        int stmtCount = ctx.topStmts.size();
        // O(N) precomputation of label/watcher positions
        int maxTopLabelsIdx = -1;
        Map<String, Integer> maxTopWatcherByLogin = new HashMap<>();
        Map<String, Integer> maxRunAsBothByLogin = new HashMap<>();
        for (int j = 0; j < stmtCount; j++) {
            Stmt st = ctx.topStmts.get(j);
            int runAsBody = findTopLevelRunAsBody(ctx, st.start(), st.end());
            if (runAsBody >= 0) {
                int bodyEnd = ctx.match[runAsBody];
                if (containsUpdateSetLabels(ctx, runAsBody + 1, bodyEnd)) {
                    collectAddWatcherLogins(ctx, runAsBody + 1, bodyEnd, j, maxRunAsBothByLogin);
                }
            } else {
                if (containsUpdateSetLabels(ctx, st.start(), st.end())) {
                    maxTopLabelsIdx = j;
                }
                collectAddWatcherLogins(ctx, st.start(), st.end(), j, maxTopWatcherByLogin);
            }
        }
        if (maxRunAsBothByLogin.isEmpty() && (maxTopLabelsIdx < 0 || maxTopWatcherByLogin.isEmpty())) {
            return false;
        }

        // Map watcherVar -> loginVar from top-level statements
        Map<String, String> watcherToLogin = new HashMap<>();
        for (int idx = 0; idx < stmtCount; idx++) {
            Stmt stmt = ctx.topStmts.get(idx);
            int s = stmt.start(), e = stmt.end();
            String[] wl = matchWatcherUserLookup(ctx, s, e);
            if (wl != null) {
                watcherToLogin.put(wl[0], wl[1]);
                continue;
            }
            if (tokens.get(s).isIdent("if") && !watcherToLogin.isEmpty()) {
                int lp = ctx.skipNewlines(s + 1);
                if (lp >= e || !tokens.get(lp).isDelim("(")) continue;
                int rp = ctx.match[lp];
                if (rp < 0 || rp >= e || !isReturnBranch(ctx, rp + 1, e)) continue;
                int[] cond = trimParensAndNewlines(ctx, lp + 1, rp);
                if (cond[1] - cond[0] == 4 && tokens.get(cond[0]).isOp("!")
                        && tokens.get(cond[1] - 3).kind() == Kind.IDENT
                        && ctx.isDot(cond[1] - 2) && tokens.get(cond[1] - 1).isIdent("active")) {
                    String watcher = tokens.get(cond[1] - 3).text();
                    String login = watcherToLogin.get(watcher);
                    if (login == null) continue;
                    Integer runAsIdx = maxRunAsBothByLogin.get(login);
                    if (runAsIdx != null && runAsIdx > idx) return true;
                    Integer topWIdx = maxTopWatcherByLogin.get(login);
                    if (topWIdx != null && topWIdx > idx && maxTopLabelsIdx > idx) return true;
                }
            }
        }
        return false;
    }

    private static void collectAddWatcherLogins(Context ctx, int from, int to, int stmtIdx,
                                                Map<String, Integer> maxIdxByLogin) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i < to; i++) {
            if (ctx.isDot(i - 1) && tokens.get(i).isIdent("addWatcher") && i + 1 < to && tokens.get(i + 1).isDelim("(")) {
                int rp = ctx.match[i + 1];
                if (rp > i + 1 && rp < to) {
                    int[] arg = trimParensAndNewlines(ctx, i + 2, rp);
                    if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.IDENT) {
                        maxIdxByLogin.put(tokens.get(arg[0]).text(), stmtIdx);
                    }
                }
            }
        }
    }

    private static String[] matchWatcherUserLookup(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        int eq = -1;
        for (int i = from; i < to; i++) {
            if (tokens.get(i).isOp("=")) { eq = i; break; }
        }
        if (eq <= from || tokens.get(eq - 1).kind() != Kind.IDENT) return null;
        String watcher = tokens.get(eq - 1).text();
        int umEnd = ctx.matchComponentAccessorMember(eq + 1, "userManager", "getUserManager");
        if (umEnd < 0 || umEnd + 2 >= to || !ctx.isDot(umEnd) || !tokens.get(umEnd + 1).isIdent("getUserByName")) {
            return null;
        }
        if (!tokens.get(umEnd + 2).isDelim("(")) return null;
        int rp = ctx.match[umEnd + 2];
        if (rp < 0 || rp >= to) return null;
        int[] arg = trimParensAndNewlines(ctx, umEnd + 3, rp);
        if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.IDENT) {
            return new String[]{watcher, tokens.get(arg[0]).text()};
        }
        return null;
    }

    private static int findTopLevelRunAsBody(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i < to; i++) {
            int clsEnd = ctx.matchClassRef(i, FQCN_HAPI_USERS, false);
            if (clsEnd > 0 && clsEnd + 2 < to && ctx.isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent("runAs")
                    && tokens.get(clsEnd + 2).isDelim("(")) {
                int rp = ctx.match[clsEnd + 2];
                if (rp > 0 && rp + 1 < to) {
                    int b = ctx.skipNewlines(rp + 1);
                    if (b < to && tokens.get(b).isDelim("{") && ctx.match[b] > b) {
                        return b;
                    }
                }
            }
        }
        return -1;
    }

    private static boolean containsUpdateSetLabels(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i < to; i++) {
            if (ctx.isDot(i - 1) && tokens.get(i).isIdent("update") && ctx.isCallSite(i)) {
                int end = ctx.callEnd(i);
                if (end > i && end <= to) {
                    for (int k = i + 1; k < end; k++) {
                        if (tokens.get(k).isIdent("setLabels") && ctx.isCallSite(k)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    // =========================================================================
    // Rule 4: VIEWER_SENSITIVE_CACHED_FIELD (script_field, ERROR)
    // =========================================================================
    private static void checkViewerSensitiveCachedField(Context ctx, List<Finding> errors) {
        boolean sensitive = Boolean.TRUE.equals(ctx.config.viewerDependent());
        if (!sensitive) {
            List<Token> tokens = ctx.tokens;
            for (int i = 1; i < tokens.size(); i++) {
                if (!ctx.isDot(i - 1)) continue;
                Token t = tokens.get(i);
                if (t.isIdent("loggedInUser") || t.isIdent("jiraAuthenticationContext")) {
                    sensitive = true;
                    break;
                }
                if ((t.isIdent("getLoggedInUser") || t.isIdent("getJiraAuthenticationContext")) && ctx.isCallSite(i)) {
                    sensitive = true;
                    break;
                }
            }
        }
        if (!sensitive) return;

        // Check for unconditional top-level `enableCache = { -> false }` BEFORE any script-level return,
        // and no later write to enableCache other than `enableCache = { -> false }`.
        int disableStmtEnd = -1;
        for (Stmt stmt : ctx.topStmts) {
            if (isEnableCacheDisableStmt(ctx, stmt.start(), stmt.end())) {
                if (disableStmtEnd < 0) {
                    disableStmtEnd = stmt.end();
                }
                continue;
            }
            if (disableStmtEnd < 0 && containsScriptLevelReturn(ctx, stmt.start(), stmt.end())) {
                // Script can return before enableCache is disabled!
                break;
            }
            if (disableStmtEnd >= 0 && containsEnableCacheWrite(ctx, stmt.start(), stmt.end())) {
                // Later write cancels suppression
                disableStmtEnd = -1;
                break;
            }
        }
        if (disableStmtEnd < 0) {
            errors.add(Finding.of("VIEWER_SENSITIVE_CACHED_FIELD",
                    "Scripted field зависит от текущего пользователя, но безусловное верхнеуровневое enableCache = { -> false } до первого return не найдено."));
        }
    }

    private static boolean isEnableCacheDisableStmt(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        // Must be bare `enableCache = { -> false }` (NOT `def enableCache = ...`)
        if (from + 2 >= to) return false;
        if (!tokens.get(from).isIdent("enableCache") || ctx.isShadowed(from, "enableCache")) return false;
        if (!tokens.get(from + 1).isOp("=")) return false;
        int[] rhs = trimParensAndNewlines(ctx, from + 2, to);
        int a = rhs[0], b = rhs[1];
        if (a >= b || !tokens.get(a).isDelim("{") || ctx.match[a] != b - 1) return false;
        int cur = ctx.skipNewlines(a + 1);
        if (cur >= b - 1 || !tokens.get(cur).isOp("->")) return false;
        cur = ctx.skipNewlines(cur + 1);
        if (cur >= b - 1 || !tokens.get(cur).isIdent("false")) return false;
        cur++;
        while (cur < b - 1 && tokens.get(cur).isBoundary()) cur++;
        return cur == b - 1;
    }

    private static boolean containsEnableCacheWrite(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i + 1 < to; i++) {
            if (tokens.get(i).isIdent("enableCache") && (i == 0 || !ctx.isDot(i - 1))
                    && !ctx.isShadowed(i, "enableCache") && tokens.get(i + 1).isOp("=")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether tokens[from..to) contains a `return` that exits the script body itself
     * (i.e., inside top-level or control-flow blocks like if/else/for/while/try/catch/finally/switch,
     * NOT inside closures or method definitions).
     */
    private static boolean containsScriptLevelReturn(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        int i = from;
        while (i < to) {
            Token t = tokens.get(i);
            if (t.isIdent("return")) {
                return true;
            }
            if (t.isDelim("{") && ctx.match[i] > i) {
                if (isClosureOrMethodBlock(ctx, i)) {
                    i = ctx.match[i] + 1;
                    continue;
                }
            }
            i++;
        }
        return false;
    }

    private static boolean isClosureOrMethodBlock(Context ctx, int openBraceIdx) {
        List<Token> tokens = ctx.tokens;
        int prev = openBraceIdx - 1;
        while (prev >= 0 && tokens.get(prev).kind() == Kind.NEWLINE) prev--;
        if (prev < 0) return false;
        Token pt = tokens.get(prev);
        // Control-flow blocks that do NOT create a new return scope:
        if (pt.isIdent("else") || pt.isIdent("try") || pt.isIdent("finally") || pt.isIdent("do")) {
            return false;
        }
        if (pt.isDelim(")") && ctx.match[prev] >= 0) {
            int beforeParen = ctx.match[prev] - 1;
            while (beforeParen >= 0 && tokens.get(beforeParen).kind() == Kind.NEWLINE) beforeParen--;
            if (beforeParen >= 0 && tokens.get(beforeParen).kind() == Kind.IDENT) {
                String kw = tokens.get(beforeParen).text();
                if (Set.of("if", "while", "for", "switch", "catch", "synchronized").contains(kw)) {
                    return false;
                }
                // Otherwise it's a method call with trailing closure OR a method definition -> own return scope!
                return true;
            }
        }
        // Closure passed directly to a method (e.g. list.each { ... }), assigned (= { ... }), or inside (...)
        return true;
    }

    // =========================================================================
    // Rule 5: WRITE_IN_READONLY_KIND (script_field, condition, validator — ERROR)
    // =========================================================================
    private static void checkWriteInReadonlyKind(Context ctx, List<Finding> errors) {
        if (hasIssueWrite(ctx, true)) {
            errors.add(Finding.of("WRITE_IN_READONLY_KIND",
                    "Обнаружена запись в задачу (.update/.addComment/.transition/.updateIssue) в read-only типе скрипта."));
        }
    }

    private static boolean hasIssueWrite(Context ctx, boolean includeCommentAndTransition) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            // 1. unshadowed issue / underlyingIssue followed by .update / .addComment / .transition
            if ((t.isIdent("issue") || t.isIdent("underlyingIssue")) && (i == 0 || !ctx.isDot(i - 1))
                    && !ctx.isShadowed(i, t.text()) && i + 2 < n && ctx.isDot(i + 1)) {
                Token m = tokens.get(i + 2);
                if (isWriteMethod(m, includeCommentAndTransition) && ctx.isCallSite(i + 2)) {
                    return true;
                }
            }
            // 2. HAPI Issues.getByKey(...) / Issues.getById(...) directly followed by .update / .addComment / .transition
            int issuesEnd = ctx.matchClassRef(i, FQCN_HAPI_ISSUES, false);
            if (issuesEnd > 0 && issuesEnd + 1 < n && ctx.isDot(issuesEnd)) {
                Token getter = tokens.get(issuesEnd + 1);
                if ((getter.isIdent("getByKey") || getter.isIdent("getById")) && ctx.isCallSite(issuesEnd + 1)) {
                    int afterCall = ctx.callEnd(issuesEnd + 1);
                    if (afterCall > 0 && afterCall + 1 < n && ctx.isDot(afterCall)
                            && isWriteMethod(tokens.get(afterCall + 1), includeCommentAndTransition)
                            && ctx.isCallSite(afterCall + 1)) {
                        return true;
                    }
                }
            }
            // 3. ComponentAccessor.(issueManager|getIssueManager()|issueService|getIssueService()).updateIssue(...)
            int imEnd = ctx.matchComponentAccessorMember(i, "issueManager", "getIssueManager");
            if (imEnd < 0) {
                imEnd = ctx.matchComponentAccessorMember(i, "issueService", "getIssueService");
            }
            if (imEnd > 0 && imEnd + 1 < n && ctx.isDot(imEnd)
                    && tokens.get(imEnd + 1).isIdent("updateIssue") && ctx.isCallSite(imEnd + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWriteMethod(Token m, boolean includeCommentAndTransition) {
        if (m.isIdent("update")) return true;
        return includeCommentAndTransition && (m.isIdent("addComment") || m.isIdent("transition"));
    }

    // =========================================================================
    // Rule 6 & 7: SELF_UPDATE_OR_TRANSITION & SET_AFTER_SAVE (post_function)
    // =========================================================================
    private static void checkSelfUpdateOrTransition(Context ctx, List<Finding> errors) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i + 2 < n; i++) {
            if (tokens.get(i).isIdent("issue") && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, "issue")
                    && ctx.isDot(i + 1)
                    && (tokens.get(i + 2).isIdent("update") || tokens.get(i + 2).isIdent("transition"))
                    && ctx.isCallSite(i + 2)) {
                errors.add(Finding.of("SELF_UPDATE_OR_TRANSITION",
                        "Прямой вызов issue.update/issue.transition на текущей задаче post-function запрещён: используйте issue.set до сохранения или изменяйте только другую задачу."));
                return;
            }
        }
    }

    private static void checkSetAfterSave(Context ctx, List<Finding> warnings) {
        if (!"after_save".equals(ctx.config.position())) return;
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i + 2 < n; i++) {
            if (tokens.get(i).isIdent("issue") && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, "issue")
                    && ctx.isDot(i + 1) && tokens.get(i + 2).isIdent("set") && ctx.isCallSite(i + 2)) {
                warnings.add(Finding.of("SET_AFTER_SAVE",
                        "Вызов issue.set при position=after_save может не сохраниться штатной post-function; перенеси функцию до сохранения (before_save)."));
                return;
            }
        }
    }

    // =========================================================================
    // Rule 8: ISSUE_WRITE_IN_BEHAVIOUR (behaviour, ERROR)
    // =========================================================================
    private static void checkIssueWriteInBehaviour(Context ctx, List<Finding> errors) {
        if (hasIssueWrite(ctx, false)) {
            errors.add(Finding.of("ISSUE_WRITE_IN_BEHAVIOUR",
                    "Behaviour не должен изменять задачу через .update/.updateIssue; используй UI-методы формы (setFormValue и т. п.)."));
        }
    }

    // =========================================================================
    // Rule 9: PRIORITY_TO_STRING_COMPARISON (behaviour, WARNING)
    // =========================================================================
    private record VarKey(int block, String name) { }

    private static void checkPriorityToStringComparison(Context ctx, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();

        // Resolve each assignment to its declaring block (or current block) so sibling closures do not interfere.
        Map<VarKey, Integer> assignCount = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (tokens.get(i).isOp("=") && i > 0 && tokens.get(i - 1).kind() == Kind.IDENT
                    && (i < 2 || !ctx.isDot(i - 2))) {
                String name = tokens.get(i - 1).text();
                int declBlock = resolveDeclBlock(ctx, i - 1, name);
                assignCount.merge(new VarKey(declBlock, name), 1, Integer::sum);
            }
        }

        // Map (declBlock, name) -> declPos for single-assignment fieldVars and valVars
        Map<VarKey, Integer> fieldVars = new HashMap<>();
        Map<VarKey, Integer> valVars = new HashMap<>();

        for (int i = 0; i < n; i++) {
            if (tokens.get(i).isOp("=") && i > 0 && tokens.get(i - 1).kind() == Kind.IDENT
                    && (i < 2 || !ctx.isDot(i - 2))) {
                String varName = tokens.get(i - 1).text();
                int declBlock = resolveDeclBlock(ctx, i - 1, varName);
                VarKey key = new VarKey(declBlock, varName);
                if (assignCount.getOrDefault(key, 0) != 1) continue;
                int rhsStart = ctx.skipNewlines(i + 1);
                int rhsEnd = matchPriorityFieldCall(ctx, rhsStart);
                if (rhsEnd > 0 && isEndOfSimpleRhs(tokens, rhsEnd)) {
                    fieldVars.put(key, i - 1);
                    continue;
                }
                int valEnd = matchPriorityToStringExpr(ctx, rhsStart, fieldVars);
                if (valEnd > 0 && isEndOfSimpleRhs(tokens, valEnd)) {
                    valVars.put(key, i - 1);
                }
            }
        }

        for (int i = 0; i < n; i++) {
            if (!(tokens.get(i).isOp("==") || tokens.get(i).isOp("!="))) continue;
            if (isSimpleStringOrIdentOperandRight(ctx, i + 1) && isSuspiciousPriorityLeft(ctx, i - 1, fieldVars, valVars)) {
                warnings.add(Finding.of("PRIORITY_TO_STRING_COMPARISON",
                        "Сравнение поля priority через getValue()?.toString() ненадёжно: используй (field.getValue() as Priority)?.name."));
                return;
            }
            if (isSimpleStringOrIdentOperandLeft(ctx, i - 1) && isSuspiciousPriorityRight(ctx, i + 1, fieldVars, valVars)) {
                warnings.add(Finding.of("PRIORITY_TO_STRING_COMPARISON",
                        "Сравнение поля priority через getValue()?.toString() ненадёжно: используй (field.getValue() as Priority)?.name."));
                return;
            }
        }
    }

    private static int resolveDeclBlock(Context ctx, int tokenIdx, String name) {
        int block = ctx.parentBlock[tokenIdx];
        while (true) {
            Map<String, Integer> decls = ctx.blockDecls.get(block);
            if (decls != null) {
                Integer declPos = decls.get(name);
                if (declPos != null && declPos <= tokenIdx) {
                    return block;
                }
            }
            if (block == -1) return ctx.parentBlock[tokenIdx];
            block = ctx.parentBlock[block];
        }
    }

    private static boolean isDeclaredBeforeInScope(Context ctx, int tokenIdx, String name, Map<VarKey, Integer> vars) {
        int block = ctx.parentBlock[tokenIdx];
        while (true) {
            Integer declPos = vars.get(new VarKey(block, name));
            if (declPos != null && declPos < tokenIdx) {
                return true;
            }
            if (block == -1) return false;
            block = ctx.parentBlock[block];
        }
    }

    private static boolean isEndOfSimpleRhs(List<Token> tokens, int idx) {
        return idx >= tokens.size() || tokens.get(idx).isBoundary() || tokens.get(idx).isDelim("}");
    }

    private static int matchPriorityFieldCall(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        if (idx < 0 || idx + 1 >= n || !tokens.get(idx).isIdent("getFieldById") || !tokens.get(idx + 1).isDelim("(")) {
            return -1;
        }
        int rp = ctx.match[idx + 1];
        if (rp < 0) return -1;
        int[] arg = trimParensAndNewlines(ctx, idx + 2, rp);
        if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.STRING
                && "priority".equals(tokens.get(arg[0]).text())) {
            return rp + 1;
        }
        return -1;
    }

    private static int matchPriorityToStringExpr(Context ctx, int idx, Map<VarKey, Integer> fieldVars) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        int srcEnd = matchPriorityFieldCall(ctx, idx);
        if (srcEnd < 0 && idx < n && tokens.get(idx).kind() == Kind.IDENT && (idx == 0 || !ctx.isDot(idx - 1))) {
            if (isDeclaredBeforeInScope(ctx, idx, tokens.get(idx).text(), fieldVars)) {
                srcEnd = idx + 1;
            }
        }
        if (srcEnd < 0 || srcEnd + 2 >= n || !ctx.isDot(srcEnd)) return -1;
        if (!tokens.get(srcEnd + 1).isIdent("getValue") || !tokens.get(srcEnd + 2).isDelim("(")) return -1;
        int gvEnd = ctx.match[srcEnd + 2];
        if (gvEnd != srcEnd + 3) return -1;
        int afterGv = gvEnd + 1;
        if (afterGv + 2 >= n || !ctx.isDot(afterGv)) return -1;
        if (!tokens.get(afterGv + 1).isIdent("toString") || !tokens.get(afterGv + 2).isDelim("(")) return -1;
        int tsEnd = ctx.match[afterGv + 2];
        return tsEnd == afterGv + 3 ? tsEnd + 1 : -1;
    }

    private static boolean isSimpleStringOrIdentOperandRight(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        if (idx >= n) return false;
        Token t = tokens.get(idx);
        if (t.kind() == Kind.STRING) return true;
        if (t.kind() == Kind.IDENT && !t.isIdent("null") && !t.isIdent("true") && !t.isIdent("false")) {
            return idx + 1 >= n || (!ctx.isDot(idx + 1) && !tokens.get(idx + 1).isDelim("("));
        }
        return false;
    }

    private static boolean isSimpleStringOrIdentOperandLeft(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        if (idx < 0) return false;
        Token t = tokens.get(idx);
        if (t.kind() == Kind.STRING) return true;
        if (t.kind() == Kind.IDENT && !t.isIdent("null") && !t.isIdent("true") && !t.isIdent("false")) {
            return idx == 0 || !ctx.isDot(idx - 1);
        }
        return false;
    }

    private static boolean isSuspiciousPriorityRight(Context ctx, int idx,
                                                     Map<VarKey, Integer> fieldVars, Map<VarKey, Integer> valVars) {
        List<Token> tokens = ctx.tokens;
        if (idx >= tokens.size()) return false;
        if (tokens.get(idx).kind() == Kind.IDENT
                && isDeclaredBeforeInScope(ctx, idx, tokens.get(idx).text(), valVars)
                && (idx + 1 >= tokens.size() || !ctx.isDot(idx + 1))) {
            return true;
        }
        return matchPriorityToStringExpr(ctx, idx, fieldVars) > 0;
    }

    private static boolean isSuspiciousPriorityLeft(Context ctx, int endIdx,
                                                    Map<VarKey, Integer> fieldVars, Map<VarKey, Integer> valVars) {
        List<Token> tokens = ctx.tokens;
        if (endIdx < 0) return false;
        Token t = tokens.get(endIdx);
        if (t.kind() == Kind.IDENT
                && isDeclaredBeforeInScope(ctx, endIdx, t.text(), valVars)
                && (endIdx == 0 || !ctx.isDot(endIdx - 1))) {
            return true;
        }
        if (t.isDelim(")") && endIdx >= 2 && tokens.get(endIdx - 1).isDelim("(") && tokens.get(endIdx - 2).isIdent("toString")) {
            int chainStart = walkBackChainStart(tokens, ctx.match, endIdx - 3);
            return matchPriorityToStringExpr(ctx, chainStart, fieldVars) == endIdx + 1;
        }
        return false;
    }

    // =========================================================================
    // Rule 10: UNSAFE_UNDERLYING_ISSUE (behaviour, WARNING) — strictly iterative
    // =========================================================================
    private static void checkUnsafeUnderlyingIssue(Context ctx, List<Finding> warnings) {
        if (hasUnsafeUnderlyingIssueIterative(ctx)) {
            warnings.add(Finding.of("UNSAFE_UNDERLYING_ISSUE",
                    "Прямое обращение underlyingIssue.<member> без null-safe (?.) и без предшествующей проверки underlyingIssue != null."));
        }
    }

    private static boolean hasUnsafeUnderlyingIssueIterative(Context ctx) {
        List<Token> tokens = ctx.tokens;
        Deque<int[]> worklist = new ArrayDeque<>();
        worklist.push(new int[]{0, tokens.size(), 0}); // {from, to, guarded (0/1)}
        while (!worklist.isEmpty()) {
            int[] frame = worklist.pop();
            int from = frame[0], to = frame[1];
            boolean guarded = frame[2] != 0;
            List<Stmt> stmts = splitStatements(tokens, ctx.match, from, to);
            for (Stmt stmt : stmts) {
                int s = stmt.start(), e = stmt.end();
                if (tokens.get(s).isIdent("if")) {
                    int lp = ctx.skipNewlines(s + 1);
                    if (lp < e && tokens.get(lp).isDelim("(") && ctx.match[lp] > lp && ctx.match[lp] < e) {
                        int rp = ctx.match[lp];
                        if (!guarded && containsDirectUnderlyingAccess(ctx, lp + 1, rp)) {
                            return true;
                        }
                        boolean posGuard = isPositiveUnderlyingGuard(ctx, lp + 1, rp);
                        boolean negGuard = isNegativeUnderlyingGuard(ctx, lp + 1, rp);

                        int bodyStart = ctx.skipNewlines(rp + 1);
                        int bodyEnd = findIfBranchEnd(ctx, bodyStart, e);
                        if (bodyStart < bodyEnd) {
                            boolean thenGuarded = guarded || posGuard;
                            if (tokens.get(bodyStart).isDelim("{") && ctx.match[bodyStart] > bodyStart) {
                                worklist.push(new int[]{bodyStart + 1, ctx.match[bodyStart], thenGuarded ? 1 : 0});
                            } else if (!thenGuarded && containsDirectUnderlyingAccess(ctx, bodyStart, bodyEnd)) {
                                return true;
                            }
                        }
                        if (negGuard && isReturnOrThrowBranch(ctx, bodyStart, bodyEnd)) {
                            guarded = true;
                        }
                        int afterThen = ctx.skipNewlines(bodyEnd);
                        if (afterThen < e && tokens.get(afterThen).isIdent("else")) {
                            int elseStart = ctx.skipNewlines(afterThen + 1);
                            if (elseStart < e) {
                                boolean elseGuarded = guarded || negGuard;
                                if (tokens.get(elseStart).isDelim("{") && ctx.match[elseStart] > elseStart) {
                                    worklist.push(new int[]{elseStart + 1, ctx.match[elseStart], elseGuarded ? 1 : 0});
                                } else if (!elseGuarded && containsDirectUnderlyingAccess(ctx, elseStart, e)) {
                                    return true;
                                }
                            }
                        }
                        continue;
                    }
                }
                if (!guarded && containsDirectUnderlyingAccess(ctx, s, e)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int findIfBranchEnd(Context ctx, int bodyStart, int limit) {
        if (bodyStart >= limit) return limit;
        if (ctx.tokens.get(bodyStart).isDelim("{") && ctx.match[bodyStart] > bodyStart) {
            return ctx.match[bodyStart] + 1;
        }
        for (int i = bodyStart; i < limit; i++) {
            Token t = ctx.tokens.get(i);
            if (t.isIdent("else")) return i;
            if ((t.isDelim("(") || t.isDelim("[") || t.isDelim("{")) && ctx.match[i] > i) {
                i = ctx.match[i];
            }
        }
        return limit;
    }

    private static boolean containsDirectUnderlyingAccess(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        for (int i = from; i + 2 < to; i++) {
            if (tokens.get(i).isIdent("underlyingIssue") && (i == 0 || !ctx.isDot(i - 1))
                    && !ctx.isShadowed(i, "underlyingIssue")
                    && tokens.get(i + 1).isOp(".") && tokens.get(i + 2).kind() == Kind.IDENT) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPositiveUnderlyingGuard(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        if (b - a == 1 && tokens.get(a).isIdent("underlyingIssue") && !ctx.isShadowed(a, "underlyingIssue")) {
            return true;
        }
        if (b - a == 3 && tokens.get(a + 1).isOp("!=")) {
            boolean left = tokens.get(a).isIdent("underlyingIssue") && !ctx.isShadowed(a, "underlyingIssue") && tokens.get(a + 2).isIdent("null");
            boolean right = tokens.get(a).isIdent("null") && tokens.get(a + 2).isIdent("underlyingIssue") && !ctx.isShadowed(a + 2, "underlyingIssue");
            return left || right;
        }
        return false;
    }

    private static boolean isNegativeUnderlyingGuard(Context ctx, int from, int to) {
        List<Token> tokens = ctx.tokens;
        int[] r = trimParensAndNewlines(ctx, from, to);
        int a = r[0], b = r[1];
        if (b - a == 2 && tokens.get(a).isOp("!") && tokens.get(a + 1).isIdent("underlyingIssue")
                && !ctx.isShadowed(a + 1, "underlyingIssue")) {
            return true;
        }
        if (b - a == 3 && tokens.get(a + 1).isOp("==")) {
            boolean left = tokens.get(a).isIdent("underlyingIssue") && !ctx.isShadowed(a, "underlyingIssue") && tokens.get(a + 2).isIdent("null");
            boolean right = tokens.get(a).isIdent("null") && tokens.get(a + 2).isIdent("underlyingIssue") && !ctx.isShadowed(a + 2, "underlyingIssue");
            return left || right;
        }
        return false;
    }

    // =========================================================================
    // Rule 11: FOREIGN_BINDING (scheduled_job, console — ERROR/WARNING)
    // =========================================================================
    private static void checkForeignBinding(Context ctx, List<Finding> errors, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        boolean hasError = false;
        boolean hasWarning = false;

        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            // ERROR: binding.event, binding.transientVars, binding.getVariable('event'|'transientVars')
            if (t.isIdent("binding") && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, "binding")
                    && i + 2 < n && ctx.isDot(i + 1)) {
                Token m = tokens.get(i + 2);
                if (m.isIdent("event") || m.isIdent("transientVars")) {
                    hasError = true;
                    break;
                }
                if (m.isIdent("getVariable") && i + 3 < n && tokens.get(i + 3).isDelim("(")) {
                    int rp = ctx.match[i + 3];
                    if (rp > i + 3) {
                        int[] arg = trimParensAndNewlines(ctx, i + 4, rp);
                        if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.STRING) {
                            String v = tokens.get(arg[0]).text();
                            if ("event".equals(v) || "transientVars".equals(v)) {
                                hasError = true;
                                break;
                            }
                        }
                    }
                }
            }
            // WARNING: unshadowed event.member
            if (t.isIdent("event") && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, "event")
                    && i + 2 < n && ctx.isDot(i + 1) && tokens.get(i + 2).kind() == Kind.IDENT) {
                hasWarning = true;
            }
            // WARNING: unshadowed transientVars as value (not member, not map key before ':', not declaration)
            if (t.isIdent("transientVars") && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, "transientVars")) {
                boolean isMapKey = i + 1 < n && tokens.get(i + 1).isOp(":");
                if (!isMapKey) {
                    hasWarning = true;
                }
            }
        }

        if (hasError) {
            errors.add(Finding.of("FOREIGN_BINDING",
                    "Явное обращение к чужому binding (event/transientVars) недоступно в данном типе скрипта."));
        } else if (hasWarning) {
            warnings.add(Finding.of("FOREIGN_BINDING",
                    "Возможное обращение к чужому binding (event/transientVars), которого нет в данном типе скрипта."));
        }
    }

    // =========================================================================
    // Rule 12: UNBOUNDED_JQL_SEARCH (scheduled_job — WARNING)
    // =========================================================================
    private static void checkUnboundedJqlSearch(Context ctx, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            int clsEnd = ctx.matchClassRef(i, FQCN_HAPI_ISSUES, false);
            if (clsEnd > 0 && clsEnd + 1 < n && ctx.isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent("search")
                    && ctx.isCallSite(clsEnd + 1)) {
                int afterSearch = ctx.callEnd(clsEnd + 1);
                if (!hasImmediatePositiveTake(ctx, afterSearch)) {
                    warnings.add(Finding.of("UNBOUNDED_JQL_SEARCH",
                            "Issues.search(...) без непосредственно следующего .take(N) с положительным целым литералом: проверь ограничение выборки вручную."));
                    return;
                }
            }
        }
    }

    private static boolean hasImmediatePositiveTake(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        int cur = ctx.skipNewlines(idx);
        if (cur + 2 >= n || !ctx.isDot(cur) || !tokens.get(cur + 1).isIdent("take") || !tokens.get(cur + 2).isDelim("(")) {
            return false;
        }
        int rp = ctx.match[cur + 2];
        if (rp < 0) return false;
        int[] arg = trimParensAndNewlines(ctx, cur + 3, rp);
        if (arg[1] - arg[0] != 1) return false;
        Token num = tokens.get(arg[0]);
        if (num.kind() != Kind.NUMBER || !num.plainDecimalInt()) return false;
        try {
            return Long.parseLong(num.text()) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // =========================================================================
    // Rule 13: CLOUD_REST_IN_DC (all kinds — ERROR/WARNING, fixCardId)
    // =========================================================================
    private static void checkCloudRestInDc(Context ctx, List<Finding> errors, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        boolean hasError = false;
        boolean hasWarning = false;

        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            int argsOpen = -1;
            // HTTP-like get/post/put/patch/delete (bare or member)
            if (t.kind() == Kind.IDENT && HTTP_METHODS.contains(t.text()) && i + 1 < n && tokens.get(i + 1).isDelim("(")) {
                if (i == 0 || (!tokens.get(i - 1).isOp(".&") && !tokens.get(i - 1).isOp("*."))) {
                    argsOpen = i + 1;
                }
            } else if (t.isIdent("new") && i + 2 < n) {
                // new URL(...) / new URI(...) / new java.net.URL(...) / new java.net.URI(...)
                int clsEnd = matchUrlOrUriClass(ctx, i + 1);
                if (clsEnd > 0 && clsEnd < n && tokens.get(clsEnd).isDelim("(")) {
                    argsOpen = clsEnd;
                }
            } else if (t.isIdent("URI") || t.isIdent("java")) {
                // URI.create(...) / java.net.URI.create(...)
                int clsEnd = matchUriClass(ctx, i);
                if (clsEnd > 0 && clsEnd + 2 < n && ctx.isDot(clsEnd) && tokens.get(clsEnd + 1).isIdent("create")
                        && tokens.get(clsEnd + 2).isDelim("(")) {
                    argsOpen = clsEnd + 2;
                }
            }
            if (argsOpen < 0) continue;
            int argsClose = ctx.match[argsOpen];
            if (argsClose <= argsOpen) continue;
            List<int[]> args = splitCallArgs(ctx, argsOpen + 1, argsClose);
            if (args.isEmpty()) continue;
            int[] first = trimParensAndNewlines(ctx, args.get(0)[0], args.get(0)[1]);
            int a = first[0], b = first[1];
            if (a >= b) continue;

            if (isSelfBaseUrlRestPath(ctx, a, b)) {
                hasError = true;
            } else if (b - a == 1 && tokens.get(a).kind() == Kind.STRING && isRelativeJiraRestPath(tokens.get(a).text())) {
                hasWarning = true;
            }
        }

        String fixCard = ctx.cardAvailable.test(FIX_CLOUD_REST) ? FIX_CLOUD_REST : null;
        if (hasError) {
            errors.add(Finding.withFix("CLOUD_REST_IN_DC",
                    "Обнаружен HTTP/REST-вызов к собственному Jira DC через jira.baseurl и /rest/api/2|3/: используй локальный HAPI или Java API Jira DC.",
                    fixCard));
        } else if (hasWarning) {
            warnings.add(Finding.withFix("CLOUD_REST_IN_DC",
                    "Обнаружен относительный REST-путь /rest/api/2|3/ в HTTP/URL-вызове (паттерн ScriptRunner Cloud): в Jira DC используй локальный HAPI или Java API.",
                    fixCard));
        }
    }

    private static int matchUrlOrUriClass(Context ctx, int idx) {
        int uri = matchUriClass(ctx, idx);
        if (uri > 0) return uri;
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        if (tokens.get(idx).isIdent("URL")) return idx + 1;
        if (idx + 4 < n && tokens.get(idx).isIdent("java") && tokens.get(idx + 1).isOp(".")
                && tokens.get(idx + 2).isIdent("net") && tokens.get(idx + 3).isOp(".")
                && tokens.get(idx + 4).isIdent("URL")) {
            return idx + 5;
        }
        return -1;
    }

    private static int matchUriClass(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        if (tokens.get(idx).isIdent("URI")) return idx + 1;
        if (idx + 4 < n && tokens.get(idx).isIdent("java") && tokens.get(idx + 1).isOp(".")
                && tokens.get(idx + 2).isIdent("net") && tokens.get(idx + 3).isOp(".")
                && tokens.get(idx + 4).isIdent("URI")) {
            return idx + 5;
        }
        return -1;
    }

    private static boolean isRelativeJiraRestPath(String s) {
        return s.startsWith("/rest/api/2/") || s.startsWith("/rest/api/3/")
                || s.equals("/rest/api/2") || s.equals("/rest/api/3");
    }

    private static boolean isSelfBaseUrlRestPath(Context ctx, int a, int b) {
        List<Token> tokens = ctx.tokens;
        // Form 1: ComponentAccessor.(applicationProperties|getApplicationProperties()).getString('jira.baseurl') + '/rest/api/2|3/...'
        int baseEnd = matchJiraBaseUrlExpr(ctx, a, b);
        if (baseEnd > 0 && baseEnd + 1 < b && tokens.get(baseEnd).isOp("+")) {
            Token rhs = tokens.get(baseEnd + 1);
            if (rhs.kind() == Kind.STRING && isRelativeJiraRestPath(rhs.text())) {
                return true;
            }
            if (rhs.kind() == Kind.GSTRING_START && baseEnd + 2 < b
                    && tokens.get(baseEnd + 2).kind() == Kind.GSTRING_PART
                    && isRelativeJiraRestPath(tokens.get(baseEnd + 2).text())) {
                return true;
            }
        }
        // Form 2: GString "${ComponentAccessor.applicationProperties.getString('jira.baseurl')}/rest/api/2|3/..."
        if (tokens.get(a).kind() == Kind.GSTRING_START && a + 1 < b && tokens.get(a + 1).kind() == Kind.GSTRING_EXPR_START) {
            int exprEnd = ctx.match[a + 1];
            if (exprEnd > a + 1 && exprEnd + 1 < b) {
                int matched = matchJiraBaseUrlExpr(ctx, a + 2, exprEnd);
                if (matched == exprEnd && tokens.get(exprEnd + 1).kind() == Kind.GSTRING_PART
                        && isRelativeJiraRestPath(tokens.get(exprEnd + 1).text())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int matchJiraBaseUrlExpr(Context ctx, int idx, int limit) {
        List<Token> tokens = ctx.tokens;
        int apEnd = ctx.matchComponentAccessorMember(idx, "applicationProperties", "getApplicationProperties");
        if (apEnd < 0 || apEnd + 2 >= limit || !ctx.isDot(apEnd) || !tokens.get(apEnd + 1).isIdent("getString")
                || !tokens.get(apEnd + 2).isDelim("(")) {
            return -1;
        }
        int rp = ctx.match[apEnd + 2];
        if (rp < 0 || rp >= limit) return -1;
        int[] arg = trimParensAndNewlines(ctx, apEnd + 3, rp);
        if (arg[1] - arg[0] == 1 && tokens.get(arg[0]).kind() == Kind.STRING
                && "jira.baseurl".equals(tokens.get(arg[0]).text())) {
            return rp + 1;
        }
        return -1;
    }

    // =========================================================================
    // Rule 14: HARDCODED_ADMIN (all kinds — WARNING)
    // =========================================================================
    private static void checkHardcodedAdmin(Context ctx, List<Finding> errors, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        boolean errorAdded = false;
        boolean warningAdded = false;
        for (int i = 0; i < n && !(errorAdded && warningAdded); i++) {
            // ApplicationUsers.admin() — method does not exist in Jira DC
            int auEnd = ctx.matchClassRef(i, FQCN_APPLICATION_USERS, false);
            if (!errorAdded && auEnd > 0 && auEnd + 2 < n && ctx.isDot(auEnd) && tokens.get(auEnd + 1).isIdent("admin")
                    && tokens.get(auEnd + 2).isDelim("(")) {
                errors.add(Finding.of("APPLICATION_USERS_ADMIN_MISSING",
                        "ApplicationUsers.admin() не существует в Jira Data Center (есть только from, getKeyFor, toDirectoryUser, byKey) и подменяет актора на admin: используй согласованную техническую учётную запись."));
                errorAdded = true;
            }
            if (warningAdded) continue;
            // Users.runAs|getByName|getByKey('admin')
            int uEnd = ctx.matchClassRef(i, FQCN_HAPI_USERS, false);
            if (uEnd > 0 && uEnd + 2 < n && ctx.isDot(uEnd) && tokens.get(uEnd + 2).isDelim("(")
                    && (tokens.get(uEnd + 1).isIdent("runAs") || tokens.get(uEnd + 1).isIdent("getByName")
                    || tokens.get(uEnd + 1).isIdent("getByKey"))) {
                int rp = ctx.match[uEnd + 2];
                if (rp > uEnd + 2 && isExactStringArg(ctx, uEnd + 3, rp, "admin")) {
                    warnings.add(Finding.of("HARDCODED_ADMIN", HARDCODED_ADMIN_MESSAGE));
                    warningAdded = true;
                    continue;
                }
            }
            // ComponentAccessor.(userManager|getUserManager()).getUserByName|getUserByKey('admin')
            int umEnd = ctx.matchComponentAccessorMember(i, "userManager", "getUserManager");
            if (umEnd > 0 && umEnd + 2 < n && ctx.isDot(umEnd) && tokens.get(umEnd + 2).isDelim("(")
                    && (tokens.get(umEnd + 1).isIdent("getUserByName") || tokens.get(umEnd + 1).isIdent("getUserByKey"))) {
                int rp = ctx.match[umEnd + 2];
                if (rp > umEnd + 2 && isExactStringArg(ctx, umEnd + 3, rp, "admin")) {
                    warnings.add(Finding.of("HARDCODED_ADMIN", HARDCODED_ADMIN_MESSAGE));
                    warningAdded = true;
                }
            }
        }
    }

    private static boolean isExactStringArg(Context ctx, int from, int to, String expected) {
        List<int[]> args = splitCallArgs(ctx, from, to);
        if (args.isEmpty()) return false;
        int[] first = trimParensAndNewlines(ctx, args.get(0)[0], args.get(0)[1]);
        return first[1] - first[0] == 1 && ctx.tokens.get(first[0]).kind() == Kind.STRING
                && expected.equals(ctx.tokens.get(first[0]).text());
    }

    // =========================================================================
    // Rule 15: LITERAL_JIRA_ID (all kinds — QUESTION, cap 100 + LITERAL_JIRA_ID_MORE)
    // =========================================================================
    private static void checkLiteralJiraIds(Context ctx, List<Finding> questions) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        int totalFound = 0;
        Set<String> numericConstants = numericConstants(tokens);

        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            // 1. customfield_[0-9]+ in STRING or GSTRING_PART
            if (t.kind() == Kind.STRING || t.kind() == Kind.GSTRING_PART) {
                Matcher m = CUSTOMFIELD_PATTERN.matcher(t.text());
                while (m.find()) {
                    totalFound++;
                    if (totalFound <= MAX_LITERAL_JIRA_IDS) {
                        questions.add(Finding.of("LITERAL_JIRA_ID",
                                "Укажи фактический источник литерального Jira ID (прочитано инструментом или задано пользователем); у inline-скрипта нет параметров, поэтому объяви ID именованной константой в начале скрипта."));
                    }
                }
                continue;
            }
            // 2. Plain decimal integer literal in setOptionId(...)/setOptionIds(...) or optionId: in setCustomFieldValue(...)/setFormValue(...)
            if (t.kind() == Kind.NUMBER && t.plainDecimalInt()) {
                if (isDirectOptionIdArg(ctx, i)) {
                    totalFound++;
                    if (totalFound <= MAX_LITERAL_JIRA_IDS) {
                        questions.add(Finding.of("LITERAL_JIRA_ID",
                                "Укажи фактический источник литерального optionId (прочитано инструментом или задано пользователем); у inline-скрипта нет параметров, поэтому объяви ID именованной константой в начале скрипта."));
                    }
                }
            }
            // 3. Numeric custom field ID: first direct arg of getCustomFieldValue/setCustomFieldValue/clearCustomField,
            //    either a literal or a local constant declared as `[final] [Long|long|Integer|int|def] x = <number>` (one finding per use)
            if ((t.kind() == Kind.NUMBER && NUMERIC_ID_PATTERN.matcher(t.text()).matches())
                    || (t.kind() == Kind.IDENT && numericConstants.contains(t.text()))) {
                if (isFirstDirectFieldIdArg(ctx, i)) {
                    totalFound++;
                    if (totalFound <= MAX_LITERAL_JIRA_IDS) {
                        questions.add(Finding.of("LITERAL_JIRA_ID",
                                "Укажи фактический источник литерального ID custom field (прочитано инструментом или задано пользователем); у inline-скрипта нет параметров, поэтому объяви ID именованной константой в начале скрипта."));
                    }
                }
            }
        }

        if (totalFound > MAX_LITERAL_JIRA_IDS) {
            questions.add(Finding.of("LITERAL_JIRA_ID_MORE",
                    "Обнаружено более 100 литеральных Jira ID: укажи фактические источники всех остальных ID либо вынеси их в явные параметры."));
        }
    }

    private static final Pattern NUMERIC_ID_PATTERN = Pattern.compile("[0-9]+[Ll]?");

    private static Set<String> numericConstants(List<Token> tokens) {
        Set<String> names = new HashSet<>();
        for (int j = 1; j + 2 < tokens.size(); j++) {
            Token id = tokens.get(j);
            if (id.kind() != Kind.IDENT) continue;
            Token prev = tokens.get(j - 1);
            Token num = tokens.get(j + 2);
            if (prev.kind() == Kind.IDENT
                    && ("def".equals(prev.text()) || "Long".equals(prev.text()) || "long".equals(prev.text())
                    || "Integer".equals(prev.text()) || "int".equals(prev.text()))
                    && tokens.get(j + 1).isOp("=")
                    && num.kind() == Kind.NUMBER && NUMERIC_ID_PATTERN.matcher(num.text()).matches()
                    && (j + 3 >= tokens.size() || !isExprOperator(tokens.get(j + 3)))) {
                names.add(id.text());
            }
        }
        return names;
    }

    private static boolean isFirstDirectFieldIdArg(Context ctx, int idx) {
        List<Token> tokens = ctx.tokens;
        if (idx < 1 || idx + 1 >= tokens.size()) return false;
        if (!tokens.get(idx - 1).isDelim("(")) return false;
        Token next = tokens.get(idx + 1);
        if (!next.isDelim(",") && !next.isDelim(")")) return false;
        int call = ctx.enclosingCall[idx];
        if (call < 0) return false;
        String name = tokens.get(call).text();
        return "getCustomFieldValue".equals(name) || "setCustomFieldValue".equals(name) || "clearCustomField".equals(name);
    }

    private static boolean isDirectOptionIdArg(Context ctx, int numIdx) {
        List<Token> tokens = ctx.tokens;
        // Case A: named arg `optionId: <num>` directly inside setCustomFieldValue(...) or setFormValue(...)
        if (numIdx >= 2 && tokens.get(numIdx - 1).isOp(":") && tokens.get(numIdx - 2).isIdent("optionId")) {
            int enclosingCall = ctx.enclosingCall[numIdx - 2];
            if (enclosingCall >= 0) {
                String name = tokens.get(enclosingCall).text();
                if ("setCustomFieldValue".equals(name) || "setFormValue".equals(name)) {
                    return true;
                }
            }
            return false;
        }
        // Case B: direct argument of setOptionId(...) or setOptionIds(...) (optionally inside [...] list literal)
        if (numIdx > 0 && isExprOperator(tokens.get(numIdx - 1))) return false;
        if (numIdx + 1 < tokens.size() && isExprOperator(tokens.get(numIdx + 1))) return false;

        int enclosingCall = ctx.enclosingCall[numIdx];
        if (enclosingCall >= 0) {
            String name = tokens.get(enclosingCall).text();
            return "setOptionId".equals(name) || "setOptionIds".equals(name);
        }
        return false;
    }

    private static boolean isExprOperator(Token t) {
        return t.kind() == Kind.OP && !t.isOp(":");
    }

    private static List<int[]> splitCallArgs(Context ctx, int from, int to) {
        List<int[]> args = new ArrayList<>();
        int start = from;
        int i = from;
        while (i < to) {
            Token t = ctx.tokens.get(i);
            if ((t.isDelim("(") || t.isDelim("[") || t.isDelim("{") || t.kind() == Kind.GSTRING_EXPR_START)
                    && ctx.match[i] > i) {
                i = ctx.match[i] + 1;
                continue;
            }
            if (t.isDelim(",")) {
                args.add(new int[]{start, i});
                start = i + 1;
            }
            i++;
        }
        if (start < to) {
            // Check not just whitespace/newlines
            int[] trimmed = trimParensAndNewlines(ctx, start, to);
            if (trimmed[0] < trimmed[1]) {
                args.add(new int[]{start, to});
            }
        }
        return args;
    }

    // =========================================================================
    // Rule 16: COMMENTS_IN_SOURCE (all kinds — ERROR)
    // =========================================================================
    private static void checkCommentsInSource(boolean hasComments, List<Finding> errors) {
        if (hasComments) {
            errors.add(Finding.of("COMMENTS_IN_SOURCE",
                    "Groovy-код не должен содержать комментарии (// или /* ... */): убери комментарии из кода и вынеси пояснения в текст вне блока кода."));
        }
    }

    // =========================================================================
    // Rule 17: STDOUT_PRINT (console — ERROR, other kinds — WARNING)
    // =========================================================================
    private static void checkStdoutPrint(Context ctx, List<Finding> errors, List<Finding> warnings) {
        if (!hasStdoutPrint(ctx)) {
            return;
        }
        if ("console".equals(ctx.kind)) {
            errors.add(Finding.of("STDOUT_PRINT",
                    "В Script Console вывод через print/println/printf/System.out/System.err уходит в stdout сервера (catalina.out) и не виден в UI консоли: собирай вывод в List<String> или StringBuilder и возвращай результат (например lines.join('\\n'))."));
        } else {
            warnings.add(Finding.of("STDOUT_PRINT",
                    "Вывод через print/println/printf/System.out/System.err уходит в stdout сервера (catalina.out): используй log.info/warn/error вместо stdout."));
        }
    }

    private static boolean hasStdoutPrint(Context ctx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            // 1. System.out.* / System.err.* / java.lang.System.out.* / System.out << ...
            int sysEnd = ctx.matchClassRef(i, FQCN_SYSTEM, true);
            if (sysEnd > 0 && sysEnd + 2 < n && ctx.isDot(sysEnd)
                    && (tokens.get(sysEnd + 1).isIdent("out") || tokens.get(sysEnd + 1).isIdent("err"))
                    && (ctx.isDot(sysEnd + 2) || tokens.get(sysEnd + 2).isOp("<<"))) {
                return true;
            }
            // 2. Static import of System.out / System.err
            if (t.kind() == Kind.IDENT && (i == 0 || !ctx.isDot(i - 1)) && !ctx.isShadowed(i, t.text())
                    && (ctx.imports.matchesStaticMember(t.text(), FQCN_SYSTEM, "out")
                    || ctx.imports.matchesStaticMember(t.text(), FQCN_SYSTEM, "err"))
                    && i + 1 < n && (ctx.isDot(i + 1) || tokens.get(i + 1).isOp("<<"))) {
                return true;
            }
            // 3. this.print / this.println / this.printf
            if (t.isIdent("this") && (i == 0 || !ctx.isDot(i - 1)) && i + 2 < n && ctx.isDot(i + 1)
                    && tokens.get(i + 2).kind() == Kind.IDENT && STDOUT_METHODS.contains(tokens.get(i + 2).text())) {
                if (isStdoutCallAt(ctx, i + 2, isCommandExprStart(ctx, i))) {
                    return true;
                }
            }
            // 4. Bare print / println / printf (parenthesized, closure, or Groovy command-expression)
            if (t.kind() == Kind.IDENT && STDOUT_METHODS.contains(t.text())) {
                if (i > 0 && (ctx.isDot(i - 1) || tokens.get(i - 1).isOp(".&") || tokens.get(i - 1).isOp("*."))) {
                    continue;
                }
                if (ctx.isShadowed(i, t.text()) || isMethodDeclarationName(ctx, i)) {
                    continue;
                }
                if (isStdoutCallAt(ctx, i, isCommandExprStart(ctx, i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isStdoutCallAt(Context ctx, int identIdx, boolean commandExprStart) {
        List<Token> tokens = ctx.tokens;
        int nextIdx = identIdx + 1;
        if (nextIdx >= tokens.size()) {
            return commandExprStart && tokens.get(identIdx).isIdent("println");
        }
        Token next = tokens.get(nextIdx);
        if (next.isDelim("(") || next.isDelim("{")) {
            return true;
        }
        if (commandExprStart && tokens.get(identIdx).isIdent("println")
                && (next.isBoundary() || next.isDelim("}"))) {
            return true;
        }
        return commandExprStart && startsCommandExprArg(next);
    }

    private static boolean isCommandExprStart(Context ctx, int idx) {
        if (idx == 0) {
            return true;
        }
        List<Token> tokens = ctx.tokens;
        Token prev = tokens.get(idx - 1);
        if (prev.isBoundary() || prev.isDelim("{") || prev.isDelim("}") || prev.isOp("->")
                || prev.isOp(":") || prev.isIdent("else") || prev.isIdent("do")) {
            return true;
        }
        if (prev.isDelim(")")) {
            int open = ctx.match[idx - 1];
            if (open > 0) {
                int before = open - 1;
                while (before >= 0 && tokens.get(before).kind() == Kind.NEWLINE) {
                    before--;
                }
                if (before >= 0 && tokens.get(before).kind() == Kind.IDENT
                        && CONTROL_PAREN_KEYWORDS.contains(tokens.get(before).text())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean startsCommandExprArg(Token next) {
        if (next.kind() == Kind.STRING || next.kind() == Kind.GSTRING_START || next.kind() == Kind.NUMBER) {
            return true;
        }
        if (next.kind() == Kind.IDENT) {
            return !BINARY_KEYWORD_OPS.contains(next.text());
        }
        if (next.isDelim("[") || next.isDelim("{")) {
            return true;
        }
        return next.isOp("!") || next.isOp("~") || next.isOp("-") || next.isOp("+");
    }

    private static boolean isMethodDeclarationName(Context ctx, int identIdx) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        if (identIdx == 0 || identIdx + 1 >= n || !tokens.get(identIdx + 1).isDelim("(")) {
            return false;
        }
        int closeParen = ctx.match[identIdx + 1];
        if (closeParen < 0) {
            return false;
        }
        int after = ctx.skipNewlines(closeParen + 1);
        if (after >= n || (!tokens.get(after).isDelim("{") && !tokens.get(after).isIdent("throws"))) {
            return false;
        }
        Token prev = tokens.get(identIdx - 1);
        if (prev.isDelim("]") || (prev.kind() == Kind.IDENT && METHOD_DECL_PREFIXES.contains(prev.text()))) {
            return true;
        }
        return prev.kind() == Kind.IDENT && !NON_DECL_FIRST.contains(prev.text())
                && Character.isUpperCase(prev.text().charAt(0));
    }

    // =========================================================================
    // Rule 18: SET_LABELS_BULK_METHOD (all kinds — WARNING)
    // =========================================================================
    private static void checkSetLabelsBulkMethod(Context ctx, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            if (!tokens.get(i).isIdent("setLabels")) {
                continue;
            }
            if (i > 0 && tokens.get(i - 1).isOp(".&")) {
                continue;
            }
            int brace = ctx.skipNewlines(i + 1);
            if (brace >= n || !tokens.get(brace).isDelim("{") || ctx.match[brace] <= brace) {
                continue;
            }
            int end = ctx.match[brace];
            for (int j = brace + 1; j < end; j++) {
                Token inner = tokens.get(j);
                if (inner.kind() == Kind.IDENT && SET_LABELS_BULK_METHODS.contains(inner.text())
                        && !ctx.isDot(j - 1) && !tokens.get(j - 1).isOp(".&") && !tokens.get(j - 1).isOp("*.")
                        && ctx.isCallSite(j)) {
                    String fixCard = ctx.cardAvailable.test(FIX_HAPI_BOUNDARY) ? FIX_HAPI_BOUNDARY : null;
                    warnings.add(Finding.withFix("SET_LABELS_BULK_METHOD",
                            "В замыкании setLabels { ... } документированы только add(String), remove(String) и clear(); методы removeAll/addAll не документированы. Используй цикл по меткам, например labelsToRemove.each { remove(it) }.",
                            fixCard));
                    return;
                }
            }
        }
    }

    // =========================================================================
    // Rule 19: follow simple local aliases, not arbitrary objects with similarly named methods.
    private enum Api { ACCESSOR, AUTH, SEARCH, ISSUES, FIELDS, FIELD, OPTIONS, OPTION_LIST, OPTION, ISSUE,
        ISSUE_SERVICE, COMMENTS, WATCHERS, LINKS, USERS, PERMISSIONS, GROUPS }

    private static final String FQCN_ISSUE_SERVICE = "com.atlassian.jira.bc.issue.IssueService";
    private static final String HINT_CREATE = "создание: Issues.create(projectKey, typeName) { ... } / parent.createSubTask(typeName) { ... }";

    /** HAPI replacement for a Jira API call that the HAPI boundary matrix documents, or null. */
    private static String hapiHint(Api api, String method) {
        return switch (api) {
            case ISSUE_SERVICE -> switch (method) {
                case "getIssue" -> "чтение задачи: Issues.getByKey(key) / Issues.getById(id)";
                case "validateAssign", "assign" -> "назначение: issue.update { setAssignee(user) } (в post-function — issue.set)";
                case "validateUpdate", "update" -> "правка: issue.update { ... } (в post-function — issue.set)";
                case "validateTransition", "transition" -> "переход: issue.transition('Name') { ... }";
                case "validateCreate", "validateSubTaskCreate", "create" -> HINT_CREATE;
                default -> null;
            };
            case ISSUES -> method.equals("createIssueObject") ? HINT_CREATE : null;
            case COMMENTS -> method.equals("create") ? "комментарий: issue.addComment(body)" : null;
            case WATCHERS -> method.equals("startWatching") || method.equals("stopWatching")
                    ? "наблюдатели: issue.addWatcher(login) / issue.removeWatcher(login)" : null;
            case LINKS -> method.equals("createIssueLink") || method.equals("removeIssueLink")
                    ? "связи: source.link('link type', target) / source.unlink(...)" : null;
            case USERS -> method.equals("getUserByName") ? "пользователь: Users.getByName(login)" : null;
            case PERMISSIONS -> method.equals("hasPermission") ? "права: user.hasPermission(key, issue)" : null;
            case GROUPS -> method.equals("isUserInGroup") ? "группа: user.isMemberOfGroup(name)" : null;
            default -> null;
        };
    }

    private static VarKey localKey(Context ctx, int i) {
        String name = ctx.tokens.get(i).text();
        return new VarKey(resolveDeclBlock(ctx, i, name), name);
    }

    private static boolean knownOptionPredicate(Context ctx, int start, int end) {
        for (int i = start; i + 2 < end; i++) {
            if (ctx.tokens.get(i).isIdent("optionId") && ctx.tokens.get(i + 1).isOp("==")
                    && (ctx.tokens.get(i + 2).kind() == Kind.NUMBER || ctx.tokens.get(i + 2).kind() == Kind.IDENT)) return true;
        }
        return false;
    }

    private static void checkPreferHapi(Context ctx, List<Finding> errors, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        Map<VarKey, Api> aliases = new HashMap<>();
        Set<VarKey> reads = new HashSet<>();
        Set<String> hints = new LinkedHashSet<>();
        boolean loggedInUser = false, search = false, directRead = false, optionWrite = false;
        boolean updateIssue = false, updateValue = false, customFieldManager = false, optionsOrConfig = false;
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.kind() != Kind.IDENT) continue;
            if (OPTIONS_OR_CONFIG_MARKERS.contains(t.text())) optionsOrConfig = true;
            if (ctx.isDot(i - 1)) continue;
            if (i + 1 < n && tokens.get(i + 1).isOp("=") && !aliases.isEmpty()) aliases.remove(localKey(ctx, i));
            int end = ctx.matchClassRef(i, FQCN_COMPONENT_ACCESSOR, false);
            Api api = end > 0 ? Api.ACCESSOR : aliases.isEmpty() ? null : aliases.get(localKey(ctx, i));
            if (end < 0) end = i + 1;
            if (api == null && i > 0 && ctx.isStatementStart(i - 1)) {
                api = switch (tokens.get(i - 1).text()) {
                    case "SearchService" -> Api.SEARCH;
                    case "IssueService" -> Api.ISSUE_SERVICE;
                    case "CustomField" -> Api.FIELD;
                    default -> null;
                };
                if (api != null) aliases.put(localKey(ctx, i), api);
            }
            if (api == null) continue;
            VarKey target = i >= 2 && tokens.get(i - 1).isOp("=") && tokens.get(i - 2).kind() == Kind.IDENT
                    && !ctx.isDot(i - 3) && ctx.isShadowed(i - 2, tokens.get(i - 2).text()) ? localKey(ctx, i - 2) : null;
            while (api != null && end + 1 < n && ctx.isDot(end)) {
                int method = end + 1;
                String name = tokens.get(method).text();
                boolean call = ctx.isCallSite(method);
                end = call ? ctx.callEnd(method) : method + 1;
                if (end < 0) break;
                if (api == Api.ACCESSOR) {
                    api = switch (name) {
                        case "jiraAuthenticationContext", "getJiraAuthenticationContext" -> Api.AUTH;
                        case "issueManager", "getIssueManager" -> Api.ISSUES;
                        case "customFieldManager", "getCustomFieldManager" -> Api.FIELDS;
                        case "optionsManager", "getOptionsManager" -> Api.OPTIONS;
                        case "searchService", "getSearchService" -> Api.SEARCH;
                        case "issueService", "getIssueService" -> Api.ISSUE_SERVICE;
                        case "commentManager", "getCommentManager" -> Api.COMMENTS;
                        case "watcherManager", "getWatcherManager" -> Api.WATCHERS;
                        case "issueLinkManager", "getIssueLinkManager" -> Api.LINKS;
                        case "userManager", "getUserManager" -> Api.USERS;
                        case "permissionManager", "getPermissionManager" -> Api.PERMISSIONS;
                        case "groupManager", "getGroupManager" -> Api.GROUPS;
                        case "getComponent", "getComponentOfType" -> !call || method + 2 >= end ? null
                                : ctx.matchClassRef(method + 2, "com.atlassian.jira.bc.issue.search.SearchService", true) > 0
                                ? Api.SEARCH
                                : ctx.matchClassRef(method + 2, FQCN_ISSUE_SERVICE, true) > 0 ? Api.ISSUE_SERVICE : null;
                        default -> null;
                    };
                    customFieldManager |= api == Api.FIELDS;
                    continue;
                }
                if (api == Api.AUTH && (name.equals("loggedInUser") || name.equals("user")
                        || call && (name.equals("getLoggedInUser") || name.equals("getUser")))) loggedInUser = true;
                if (api == Api.ISSUE && name.startsWith("set")) reads.remove(localKey(ctx, i));
                if (!call) { api = null; break; }
                String hint = hapiHint(api, name);
                if (hint != null) { hints.add(hint); api = null; break; }
                if (api == Api.SEARCH && name.equals("search")) search = true;
                if (api == Api.ISSUES && name.equals("updateIssue")) {
                    updateIssue = true;
                    for (int j = method + 2; j < end - 1; j++) {
                        if (tokens.get(j).kind() == Kind.IDENT) reads.remove(localKey(ctx, j));
                    }
                }
                if (api == Api.FIELD && name.equals("updateValue")) updateValue = true;
                if (api == Api.ISSUES && (name.equals("getIssueObject") || name.equals("getIssueByCurrentKey")
                        || name.equals("getIssueByKeyIgnoreCase") || name.equals("getIssueByKey"))) {
                    if (target != null && !ctx.isDot(end)) reads.add(target);
                    else if (!ctx.isDot(end) || end + 1 >= n || !tokens.get(end + 1).text().startsWith("set")) directRead = true;
                    api = Api.ISSUE;
                } else if (api == Api.FIELDS && name.startsWith("getCustomFieldObject")) api = Api.FIELD;
                else if (api == Api.OPTIONS && name.equals("getOptions")) api = Api.OPTION_LIST;
                else if (api == Api.OPTIONS && name.equals("findByOptionId")
                        || api == Api.OPTION_LIST && name.equals("find") && knownOptionPredicate(ctx, method + 2, end)) {
                    api = Api.OPTION;
                } else api = null;
            }
            if (api == Api.OPTION && ctx.enclosingCall[i] >= 0
                    && tokens.get(ctx.enclosingCall[i]).isIdent("setCustomFieldValue")) optionWrite = true;
            if (target != null && api != null && end >= 0 && (end == n || tokens.get(end).isBoundary()
                    || tokens.get(end).isDelim("}"))) aliases.put(target, api);
        }
        String fixCard = ctx.cardAvailable.test(FIX_HAPI_BOUNDARY) ? FIX_HAPI_BOUNDARY : null;
        if (loggedInUser) errors.add(Finding.withFix("PREFER_HAPI", "Вместо jiraAuthenticationContext используй Users.loggedInUser.", fixCard));
        if (search) errors.add(Finding.withFix("PREFER_HAPI", "Вместо SearchService.search используй Issues.search(jql).", fixCard));
        if (directRead || !reads.isEmpty()) errors.add(Finding.withFix("PREFER_HAPI",
                "Для чтения задачи используй Issues.getByKey(key) или Issues.getById(id).", fixCard));
        if (!hints.isEmpty()) errors.add(Finding.withFix("PREFER_HAPI",
                "Для этих операций есть HAPI, перепиши на нём: " + String.join("; ", hints)
                + ". ComponentAccessor, IssueService и менеджеры Jira — только для операций без HAPI.", fixCard));
        if (optionWrite) errors.add(Finding.withFix("PREFER_HAPI",
                "Для записи известного optionId не нужен OptionsManager: setCustomFieldValue(id) { set(optionId) }.", fixCard));
        if (updateIssue || updateValue) warnings.add(Finding.withFix("PREFER_HAPI",
                "Низкоуровневая запись " + (updateIssue ? "IssueManager.updateIssue" : "CustomField.updateValue")
                + ": используй issue.update (в post-function — issue.set) или явно обоснуй необходимость Jira API. Обход валидации согласуй отдельно.", fixCard));
        if (customFieldManager && !optionsOrConfig && !updateValue) warnings.add(Finding.withFix("PREFER_HAPI",
                "Для значений полей используй issue.getCustomFieldValue и setCustomFieldValue; иной доступ через customFieldManager явно обоснуй.", fixCard));
    }

    // =========================================================================
    // Rule 21: LOOP_NOT_EACH (all kinds — WARNING)
    // =========================================================================
    private static void checkLoopNotEach(Context ctx, List<Finding> warnings) {
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (!t.isIdent("for") && !t.isIdent("while")) {
                continue;
            }
            if (i > 0 && (ctx.isDot(i - 1) || tokens.get(i - 1).isOp(".&"))) {
                continue;
            }
            int paren = ctx.skipNewlines(i + 1);
            if (paren < n && tokens.get(paren).isDelim("(")) {
                warnings.add(Finding.of("LOOP_NOT_EACH",
                        "Цикл for/while: пиши циклы через .each { } (для выборки — Issues.search(jql).take(N).each { issue -> ... }); пропуск элемента — return из замыкания, continue/break внутри .each не компилируются."));
                return;
            }
        }
    }

    // =========================================================================
    // Rule 20: UNKNOWN_BINDING (post_function, validator, condition — ERROR)
    // Free identifiers outside closures and method bodies that are neither declared in the script
    // nor bindings of the kind fail at runtime with MissingPropertyException.
    // =========================================================================
    private static void checkUnknownBinding(Context ctx, List<Finding> errors) {
        List<String> bindings = WORKFLOW_BINDINGS.get(ctx.kind);
        List<Token> tokens = ctx.tokens;
        int n = tokens.size();
        boolean[] skip = new boolean[n];
        boolean[] closureScope = new boolean[n];
        Map<String, Integer> declared = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.isDelim("{")) {
                int parent = ctx.parentBlock[i];
                closureScope[i] = (parent >= 0 && closureScope[parent]) || !isControlBlock(ctx, i);
            } else if (t.isDelim("(") && ctx.match[i] > i && isNonExpressionParen(ctx, i)) {
                boolean destructuring = tokens.get(i - 1).isIdent("def");
                for (int j = i + 1; j < ctx.match[i]; j++) {
                    skip[j] = true;
                    if (destructuring && tokens.get(j).kind() == Kind.IDENT) {
                        declared.putIfAbsent(tokens.get(j).text(), j);
                    }
                }
            }
            if (t.kind() == Kind.IDENT && isDeclaredName(ctx, i)) {
                declared.putIfAbsent(t.text(), i);
            }
        }

        Set<String> unknown = new java.util.LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.kind() != Kind.IDENT || skip[i]) continue;
            int block = ctx.parentBlock[i];
            if (block >= 0 && closureScope[block]) continue;
            String name = t.text();
            if (!Character.isLowerCase(name.charAt(0)) || GROOVY_KEYWORDS.contains(name)
                    || GROOVY_IMPLICIT_NAMES.contains(name) || bindings.contains(name)) continue;
            if (i > 0) {
                Token prev = tokens.get(i - 1);
                if (ctx.isDot(i - 1) || prev.isOp(".&") || prev.isOp("*.") || prev.isOp(".@") || prev.isOp("@")
                        || prev.isOp("::") || prev.isIdent("new")) continue;
            }
            if (i + 1 < n) {
                Token next = tokens.get(i + 1);
                // call, closure call, map key / label, command expression
                if (next.isDelim("(") || next.isDelim("{") || next.isOp(":")
                        || next.kind() == Kind.STRING || next.kind() == Kind.NUMBER || next.kind() == Kind.GSTRING_START
                        || (next.kind() == Kind.IDENT && !BINARY_KEYWORD_OPS.contains(next.text()))) continue;
                if (PACKAGE_ROOTS.contains(name) && ctx.isDot(i + 1)) continue;
            }
            Integer declIdx = declared.get(name);
            if (declIdx != null && declIdx <= i) continue;
            if (ctx.isShadowed(i, name) || ctx.imports.mayBeStaticMember(name)) continue;
            unknown.add(name);
        }
        if (unknown.isEmpty()) return;

        List<String> shown = new ArrayList<>(unknown).subList(0, Math.min(unknown.size(), MAX_UNKNOWN_NAMES));
        String card = WORKFLOW_CONTRACT_CARDS.get(ctx.kind);
        errors.add(Finding.withFix("UNKNOWN_BINDING",
                "Не объявлены в скрипте и не входят в bindings " + ctx.kind + " (" + String.join(", ", bindings) + "): "
                        + String.join(", ", shown) + (unknown.size() > shown.size() ? " и другие" : "")
                        + ". В Jira будет MissingPropertyException. У inline-скрипта нет параметров: объяви значение в скрипте (ID, прочитанный инструментом, — константой).",
                ctx.cardAvailable.test(card) ? card : null));
    }

    /** '{' opening an if/else/loop/try/switch body (shares the script scope) rather than a closure, method or class body. */
    private static boolean isControlBlock(Context ctx, int open) {
        int p = open - 1;
        while (p >= 0 && ctx.tokens.get(p).kind() == Kind.NEWLINE) p--;
        if (p < 0) return false;
        Token prev = ctx.tokens.get(p);
        if (prev.kind() == Kind.IDENT) return BLOCK_KEYWORDS.contains(prev.text());
        if (!prev.isDelim(")") || ctx.match[p] < 1) return false;
        Token head = ctx.tokens.get(ctx.match[p] - 1);
        return head.kind() == Kind.IDENT && HEADER_PAREN_KEYWORDS.contains(head.text());
    }

    /** '(' of a for/catch header, a method declaration header or a def (a, b) destructuring. */
    private static boolean isNonExpressionParen(Context ctx, int open) {
        if (open < 1) return false;
        List<Token> tokens = ctx.tokens;
        Token prev = tokens.get(open - 1);
        if (prev.isIdent("for") || prev.isIdent("catch") || prev.isIdent("def")) return true;
        if (prev.kind() != Kind.IDENT || open < 2) return false;
        Token beforeName = tokens.get(open - 2);
        boolean typed = (beforeName.kind() == Kind.IDENT && !NON_DECL_FIRST.contains(beforeName.text()))
                || beforeName.isOp(">") || beforeName.isDelim("]");
        int after = ctx.skipNewlines(ctx.match[open] + 1);
        return typed && after < tokens.size() && tokens.get(after).isDelim("{");
    }

    /** Identifier introduced by a declaration ({@code def x}, {@code Type x}, {@code Type<T> x = ...}) or a script-level assignment. */
    private static boolean isDeclaredName(Context ctx, int i) {
        List<Token> tokens = ctx.tokens;
        if (i > 0 && ctx.isDot(i - 1)) return false;
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
        if (next != null && next.isOp("=")) return true;
        if (i == 0 || (next != null && !next.isBoundary() && !next.isDelim(","))) return false;
        Token prev = tokens.get(i - 1);
        return (prev.kind() == Kind.IDENT && !NON_DECL_FIRST.contains(prev.text())) || prev.isOp(">") || prev.isDelim("]");
    }
}
