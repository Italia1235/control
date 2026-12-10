import com.adaptavist.hapi.jira.issues.Issues;
import com.atlassian.jira.event.issue.IssueEvent;
import com.onresolve.scriptrunner.runner.DisabledIndyCompilerConfiguration;
import com.onresolve.scriptrunner.runner.customisers.ConflictAvoidingImportCustomizer;
import com.onresolve.scriptrunner.runner.customisers.JiraImportCustomizer;
import groovy.lang.GroovyClassLoader;
import groovy.lang.GroovySystem;
import groovyjarjarantlr4.v4.runtime.BaseErrorListener;
import groovyjarjarantlr4.v4.runtime.CharStreams;
import groovyjarjarantlr4.v4.runtime.CommonTokenStream;
import groovyjarjarantlr4.v4.runtime.RecognitionException;
import groovyjarjarantlr4.v4.runtime.Recognizer;
import groovyjarjarantlr4.v4.runtime.tree.ParseTree;
import groovyjarjarantlr4.v4.runtime.Token;
import org.apache.groovy.parser.antlr4.GroovyLangLexer;
import org.apache.groovy.parser.antlr4.GroovyLangParser;
import org.apache.groovy.parser.antlr4.GroovyParser.AnnotationContext;
import org.apache.groovy.parser.antlr4.GroovyParser.ImportDeclarationContext;
import org.apache.groovy.parser.antlr4.GroovySyntaxError;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.classgen.GeneratorContext;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilePhase;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.MultipleCompilationErrorsException;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.customizers.CompilationCustomizer;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;

class ListenerAuthoringCompile {
    // JiraImportCustomizer in ScriptRunner 9.47.0 adds these at CONVERSION.
    // Reuse its conflict handling; the Jira-backed supplier registry is not started offline.
    private static final String[] HAPI_IMPORTS = {
            "com.adaptavist.hapi.jira.Hapi", "com.adaptavist.hapi.jira.issues.Issues",
            "com.adaptavist.hapi.jira.projects.Projects", "com.adaptavist.hapi.jira.users.Users",
            "com.adaptavist.hapi.jira.jql.Jql", "com.adaptavist.hapi.jira.issuetypes.IssueTypes",
            "com.adaptavist.hapi.jira.jsm.ServiceDesk", "com.adaptavist.hapi.jira.mail.Mail",
            "com.adaptavist.hapi.platform.applinks.ApplicationLinks", "com.adaptavist.hapi.jira.jql.Filters",
            "com.adaptavist.hapi.jira.groups.Groups"
    };
    private static final Set<String> SAFE_ANNOTATIONS = Set.of("groovy.transform.Field",
            "groovy.transform.CompileStatic", "groovy.transform.TypeChecked");

    public static void main(String[] args) throws Exception {
        final var scriptRunnerJar = origin(JiraImportCustomizer.class);
        final var scriptRunner = manifestVersion(scriptRunnerJar);
        final var groovy = GroovySystem.getVersion();
        final var jira = "10.3.24";
        final var jiraJar = origin(IssueEvent.class);
        if (!"9.47.0".equals(scriptRunner) || !"4.0.29".equals(groovy)
                || !origin(Issues.class).equals(scriptRunnerJar)
                || !jiraJar.getFileName().toString().equals("jira-api-" + jira + ".jar")) {
            throw new IllegalStateException("Unexpected compiler class origins: ScriptRunner=" + scriptRunnerJar
                    + " (manifest " + scriptRunner + "), HAPI=" + origin(Issues.class) + ", Jira=" + jiraJar
                    + ", Groovy=" + groovy);
        }
        compile("CalibrationProbe.groovy", """
                @groovy.transform.CompileStatic
                Long probe(com.atlassian.jira.event.issue.IssueEvent issueEvent) {
                    Issues.getByKey('PROBE-1')
                    issueEvent.getEventTypeId()
                }
                """);
        System.out.printf("TARGET\t%s\t%s\t%s\t%s\t%s%n", Runtime.version(), groovy, scriptRunner, jira,
                String.join(",", HAPI_IMPORTS));
        for (String file : args) {
            Path path = Path.of(file);
            String source = Files.readString(path, StandardCharsets.UTF_8);
            try {
                checkAnnotations(source);
                compile(path.getFileName().toString(), source);
                print("PASS", "Compiled through Groovy class generation; not executed.");
            } catch (UnsafeAnnotation error) {
                print("BLOCKED", error.getMessage());
            } catch (GroovySyntaxError | InvalidSyntax error) {
                print("FAIL", error.getMessage());
            } catch (MultipleCompilationErrorsException error) {
                boolean sourceErrors = error.getErrorCollector().getErrors().stream().allMatch(SyntaxErrorMessage.class::isInstance);
                print(sourceErrors ? "FAIL" : "BLOCKED", error.getMessage());
            } catch (LinkageError error) {
                print("BLOCKED", error.toString());
            }
        }
    }

    private static void compile(String name, String source) throws Exception {
        CompilerConfiguration config = new DisabledIndyCompilerConfiguration();
        config.setSourceEncoding(StandardCharsets.UTF_8.name());
        config.setDisabledGlobalASTTransformations(Set.of("groovy.grape.GrabAnnotationTransformation"));
        config.addCompilationCustomizers(new CompilationCustomizer(CompilePhase.CONVERSION) {
            @Override
            public void call(SourceUnit unit, GeneratorContext context, ClassNode node) {
                new ConflictAvoidingImportCustomizer(unit).addImports(HAPI_IMPORTS).call(unit, context, node);
            }
        });
        try (var loader = new GroovyClassLoader(ListenerAuthoringCompile.class.getClassLoader(), config)) {
            var unit = new CompilationUnit(config, null, loader);
            unit.addSource(name, source);
            unit.compile(Phases.CLASS_GENERATION);
        }
    }

    // Groovy annotations can run code at compile time (@ASTTest, @Grab, type-checking extensions, etc.).
    // Gate them using Groovy's parser before handing any model output to the compiler.
    private static void checkAnnotations(String source) throws InvalidSyntax, UnsafeAnnotation {
        var errors = new ArrayList<String>();
        var listener = new BaseErrorListener() {
            @Override
            public <T extends Token> void syntaxError(Recognizer<T, ?> recognizer, T token, int line, int column,
                                                      String message, RecognitionException error) {
                errors.add("Groovy syntax at " + line + ":" + (column + 1) + ": " + message);
            }
        };
        var lexer = new GroovyLangLexer(CharStreams.fromString(source));
        lexer.removeErrorListeners();
        var parser = new GroovyLangParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(listener);
        ParseTree tree = parser.compilationUnit();
        if (!errors.isEmpty()) throw new InvalidSyntax(String.join("\n", errors));
        var annotations = new ArrayList<AnnotationContext>();
        var explicitImports = new HashMap<String, String>();
        collectAnnotations(tree, annotations, explicitImports);
        for (var annotation : annotations) {
            String name = annotation.annotationName().getText();
            String qualified = explicitImports.getOrDefault(name, name);
            if (!SAFE_ANNOTATIONS.contains(qualified) || annotation.elementValues() != null) {
                throw new UnsafeAnnotation("Compile-time behavior not allowed in offline calibration: @" + name);
            }
        }
    }

    private static void collectAnnotations(ParseTree tree, List<AnnotationContext> annotations, Map<String, String> imports) {
        if (tree instanceof AnnotationContext annotation) {
            annotations.add(annotation);
        } else if (tree instanceof ImportDeclarationContext importNode && importNode.MUL() == null) {
            String qualified = importNode.qualifiedName().getText();
            String simple = importNode.alias == null ? qualified.substring(qualified.lastIndexOf('.') + 1) : importNode.alias.getText();
            imports.merge(simple, qualified, (previous, next) -> previous.equals(next) ? next : "");
        }
        for (int i = 0; i < tree.getChildCount(); i++) collectAnnotations(tree.getChild(i), annotations, imports);
    }

    private static Path origin(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String manifestVersion(Path path) throws Exception {
        try (var jar = new JarFile(path.toFile())) {
            return jar.getManifest().getMainAttributes().getValue("Bundle-Version");
        }
    }

    private static void print(String status, String message) {
        String encoded = Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8));
        System.out.printf("%s\t%s%n", status, encoded);
    }

    private static final class UnsafeAnnotation extends Exception {
        UnsafeAnnotation(String message) { super(message); }
    }

    private static final class InvalidSyntax extends Exception {
        InvalidSyntax(String message) { super(message); }
    }
}
