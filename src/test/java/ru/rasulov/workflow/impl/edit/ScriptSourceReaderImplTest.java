package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowUtil;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import ru.rasulov.workflow.api.dto.edit.ScriptSourceView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowValidatorsView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.edit.EditFixtures.DTD;

/**
 * {@code get_script_source}: AC-1 (files in the script roots), AC-2 (paths that must never be read), AC-3 (the script of
 * a workflow rule, addressed by the fingerprint that the readers return), AC-4 (redaction and the text limit) and AC-5
 * (administrators only). The roots live in in-memory Unix and Windows file systems, so symbolic links are really
 * created and followed on every host.
 */
@RunWith(Parameterized.class)
public class ScriptSourceReaderImplTest {

    @Parameterized.Parameters
    public static Collection<Object[]> fileSystems() {
        return Arrays.asList(new Object[][]{{false}, {true}});
    }

    private static final String NAME = "Support";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HELPER = "package com.acme\nclass Helper { static String hi() { 'привет, мир' } }\n";
    private static final String LOCAL_HELPER = "// the copy in the second root\n";
    private static final String OUTSIDE = "OUTSIDE-FILE-CONTENT-MUST-NEVER-BE-READ";
    private static final String ZERO_FINGERPRINT = "0".repeat(64);

    /** Every secret of OtherRuleDetailsTest's set; the last line is a private key block. */
    private static final String SECRET_SCRIPT = "def hdr = 'Authorization: Bearer super_secret_jwt_value'\n"
            + "def b = 'Basic dXNlcjpwYXNzMTIzNA=='\n"
            + "def u = 'https://svc:MyUrlPass99@internal.example/api'\n"
            + "def g = 'ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456'\n"
            + "def p1 = password = \"a b c\"\n"
            + "def p2 = api_key : unquotedSecret99; def desk = 'desk-top'\n"
            + "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----";
    private static final List<String> SECRETS = List.of("super_secret_jwt_value", "dXNlcjpwYXNzMTIzNA==", "MyUrlPass99",
            "ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456", "a b c", "unquotedSecret99", "MIIEowIBAAKCAQEA");

    private final boolean windows;
    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final WorkflowInspector inspector = mock(WorkflowInspector.class);

    private FileSystem fs;
    private Path shared;
    private Path local;
    private WorkflowDescriptor active;
    private WorkflowDescriptor draft;
    private ScriptSourceReaderImpl reader;

    public ScriptSourceReaderImplTest(boolean windows) {
        this.windows = windows;
    }

    @Before
    public void setUp() throws Exception {
        fs = Jimfs.newFileSystem(windows ? Configuration.windows() : Configuration.unix());
        shared = dir("/jira/shared/scripts");
        local = dir("/jira/local/scripts");
        Path outside = dir("/jira/outside");
        Path evil = dir("/jira/shared/scripts-evil");
        write(shared, "com/acme/Helper.groovy", HELPER);
        write(local, "com/acme/Helper.groovy", LOCAL_HELPER);
        write(local, "only/Local.java", "// only in the second root\n");
        write(outside, "outside.groovy", OUTSIDE);
        write(evil, "x.groovy", OUTSIDE);
        Files.createDirectories(shared.resolve("com.groovy"));
        Files.createSymbolicLink(shared.resolve("link.groovy"), outside.resolve("outside.groovy"));
        Files.createSymbolicLink(shared.resolve("linkdir"), outside);
        Files.createSymbolicLink(shared.resolve("inner.groovy"), shared.resolve("com/acme/Helper.groovy"));

        active = workflow("ACTIVE");
        draft = null;
        when(guard.requireAdministrator()).thenReturn(mock(ApplicationUser.class));
        when(inspector.snapshot(anyString())).thenAnswer(call -> NAME.equals(call.getArgument(0))
                ? new WorkflowInspector.Snapshot(NAME, jw(active), draft == null ? null : jw(draft), draft != null,
                false, "rev-7")
                : null);
        reader = new ScriptSourceReaderImpl(guard, inspector, ScriptRoots.of(shared, local));
    }

    @After
    public void tearDown() throws IOException {
        fs.close();
    }

    // ---- AC-1: files by script path ----------------------------------------------------------------------------

    @Test
    public void readsAFileByRelativePathAndByAbsolutePathInsideTheRoot() throws Exception {
        List<String> spellings = new java.util.ArrayList<String>(List.of("com/acme/Helper.groovy",
                shared.resolve("com/acme/Helper.groovy").toString()));
        if (windows) spellings.add("com\\acme\\Helper.groovy");
        for (String spelling : spellings) {
            ScriptSourceView view = reader.readFile(spelling);

            assertEquals(spelling, "FILE", view.getOrigin());
            assertEquals(spelling, shared.toRealPath().toString(), view.getRoot());
            assertEquals(spelling, HELPER, view.getText());
            assertEquals(spelling, HELPER.length(), view.getLength());
            assertFalse(spelling, view.isTruncated());
            assertFalse(spelling, view.isRedacted());
            assertEquals(spelling, spelling, view.getScriptPath());
            assertNull(spelling, view.getWorkflow());
            assertNull(spelling, view.getFingerprint());
        }
    }

    @Test
    public void theFirstRootThatHasTheFileWinsAndALaterRootServesTheRest() throws Exception {
        ScriptSourceView first = reader.readFile("com/acme/Helper.groovy");
        ScriptSourceView second = reader.readFile("only/Local.java");

        assertEquals(HELPER, first.getText());
        assertEquals(shared.toRealPath().toString(), first.getRoot());
        assertEquals("// only in the second root\n", second.getText());
        assertEquals(local.toRealPath().toString(), second.getRoot());
    }

    @Test
    public void aSymbolicLinkThatStaysInsideTheRootIsFollowedAndAnAbsolutePathThroughALinkedRootIsAccepted() throws Exception {
        Path linkedRoot = Files.createSymbolicLink(fs.getPath(abs("/jira/linked-scripts")), shared);
        ScriptSourceReaderImpl viaLink = new ScriptSourceReaderImpl(guard, inspector, ScriptRoots.of(linkedRoot));

        assertEquals(HELPER, reader.readFile("inner.groovy").getText());
        for (String spelling : List.of(linkedRoot.resolve("com/acme/Helper.groovy").toString(),
                shared.resolve("com/acme/Helper.groovy").toString())) {
            ScriptSourceView view = viaLink.readFile(spelling);
            assertEquals(spelling, HELPER, view.getText());
            assertEquals(spelling, shared.toRealPath().toString(), view.getRoot());
        }
    }

    @Test
    public void withoutAnExistingRootTheErrorNamesTheCheckedPathsAndNothingIsRead() {
        ScriptSourceReaderImpl none = new ScriptSourceReaderImpl(guard, inspector,
                ScriptRoots.of(fs.getPath(abs("/nowhere/scripts"))));

        String message = refused("SCRIPT_ROOTS_UNAVAILABLE", () -> none.readFile("com/acme/Helper.groovy"));

        assertTrue(message, message.contains("nowhere"));
    }

    @Test
    public void decodesUtf8AndReplacesInvalidBytes() throws Exception {
        Files.write(shared.resolve("Bad.groovy"), new byte[]{'a', (byte) 0xC3, (byte) 0x28, 'b'});

        assertEquals("привет, мир", reader.readFile("com/acme/Helper.groovy").getText().split("'")[1]);
        assertEquals("a\uFFFD(b", reader.readFile("Bad.groovy").getText());
    }

    // ---- AC-2: paths that are never read -----------------------------------------------------------------------

    @Test
    public void parentSegmentsAnAbsolutePathOutsideTheRootsAndBadExtensionsAreRefusedBeforeAnyLookup() throws Exception {
        write(shared.getParent(), "outside.groovy", OUTSIDE);
        write(shared, "Helper.txt", OUTSIDE);
        write(shared, "com/acme/Helper.groovy.bak", OUTSIDE);
        String outsideAbsolute = shared.getParent().getParent().resolve("outside/outside.groovy").toString();
        String missingAbsolute = shared.getParent().getParent().resolve("outside/missing.groovy").toString();
        String evilSibling = shared.getParent().resolve("scripts-evil/x.groovy").toString();
        String insideWithParent = shared.resolve("com/../com/acme/Helper.groovy").toString();

        // an existing target and a missing one are refused alike: the answer does not tell whether the file exists
        for (String path : new String[]{"../outside.groovy", "../missing.groovy", "com/../com/acme/Helper.groovy",
                "com/../com/acme/Missing.groovy", "..\\outside.groovy", "com\\..\\Helper.groovy", "a/b/../c.groovy",
                "../x.java", outsideAbsolute, missingAbsolute, evilSibling, insideWithParent,
                abs("/etc/passwd.groovy"), abs("/") + "Helper.groovy"}) {
            String message = refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> reader.readFile(path));
            assertFalse(message, message.contains(OUTSIDE));
        }
        for (String path : new String[]{"Helper.txt", "com/acme/Helper.groovy.bak", "Helper", "com/acme/", "Missing.txt",
                "../outside.txt", outsideAbsolute.replace(".groovy", ".txt"), "x.GROOVYY"}) {
            String message = refused("SCRIPT_EXTENSION_NOT_ALLOWED", () -> reader.readFile(path));
            assertFalse(message, message.contains(OUTSIDE));
        }
    }

    @Test
    public void aSymbolicLinkInsideTheRootThatLeadsOutsideIsRefusedWithoutReadingTheTarget() {
        for (String path : new String[]{"link.groovy", "linkdir/outside.groovy",
                shared.resolve("linkdir/outside.groovy").toString()}) {
            String message = refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> reader.readFile(path));
            assertFalse(message, message.contains(OUTSIDE));
        }
    }

    @Test
    public void aLinkOutOfTheFirstRootIsNotLookedUpInTheNextRoot() throws Exception {
        write(local, "link.groovy", "// the next root has a file of that name\n");

        String message = refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> reader.readFile("link.groovy"));

        assertFalse(message, message.contains("the next root"));
    }

    @Test
    public void aScriptNamedLinkToANonScriptFileOfTheSameRootIsRefusedWithoutItsContent() throws Exception {
        write(shared, "db.properties", "db.password=inside-root-secret\n");
        Files.createSymbolicLink(shared.resolve("config.groovy"), shared.resolve("db.properties"));

        for (String path : new String[]{"config.groovy", shared.resolve("config.groovy").toString()}) {
            String message = refused("SCRIPT_EXTENSION_NOT_ALLOWED", () -> reader.readFile(path));
            assertFalse(message, message.contains("inside-root-secret"));
        }
    }

    @Test
    public void parentSegmentsAndABadExtensionAreRefusedWithoutAnyAccessToTheFileSystem() {
        AuditedFileSystem audited = audited();
        ScriptSourceReaderImpl over = readerOver(audited);
        audited.clear();

        for (String path : new String[]{"../outside.groovy", "../missing.groovy", "com/../com/acme/Helper.groovy",
                "..\\outside.groovy", "a/b/../c.groovy", shared.resolve("com/../com/acme/Helper.groovy").toString()}) {
            refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> over.readFile(path));
        }
        for (String path : new String[]{"Helper.txt", "com/acme/Helper.groovy.bak", "Helper", "../outside.txt"}) {
            refused("SCRIPT_EXTENSION_NOT_ALLOWED", () -> over.readFile(path));
        }

        // not even the script roots are listed: the string alone decided
        assertEquals(List.of(), audited.calls());
    }

    @Test
    public void anAbsolutePathOutsideTheRootsIsRefusedWithoutLookingAtThatPath() throws Exception {
        AuditedFileSystem audited = audited();
        ScriptSourceReaderImpl over = readerOver(audited);
        audited.clear();

        for (String path : new String[]{shared.getParent().getParent().resolve("outside/outside.groovy").toString(),
                shared.getParent().getParent().resolve("outside/missing.groovy").toString(),
                shared.getParent().resolve("scripts-evil/x.groovy").toString(),
                abs("/etc/passwd.groovy"), abs("/") + "Helper.groovy"}) {
            refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> over.readFile(path));
        }

        // the roots themselves are looked at (to know them); the requested path never is
        Set<Path> rootsOnly = new HashSet<Path>(List.of(shared, local, shared.toRealPath(), local.toRealPath()));
        for (AuditedFileSystem.Call call : audited.calls()) {
            assertTrue(call.toString(), rootsOnly.contains(call.path()));
        }
    }

    @Test
    public void aSymbolicLinkInsideTheRootThatLeadsOutsideIsNeverOpenedAndItsTargetIsNeverQueried() throws Exception {
        AuditedFileSystem audited = audited();
        ScriptSourceReaderImpl over = readerOver(audited);
        Path outsideDir = fs.getPath(abs("/jira/outside"));
        audited.clear();

        for (String path : new String[]{"link.groovy", "linkdir/outside.groovy",
                shared.resolve("linkdir/outside.groovy").toString(), shared.resolve("link.groovy").toString()}) {
            refused("SCRIPT_PATH_OUTSIDE_ROOTS", () -> over.readFile(path));
        }

        assertFalse(audited.calls().isEmpty());
        for (AuditedFileSystem.Call call : audited.calls()) {
            assertFalse(call.toString(), Set.of("newInputStream", "newByteChannel").contains(call.operation()));
            assertFalse(call.toString(), call.path().startsWith(outsideDir));
        }

        // the same recording does see a file that is read, so the checks above can fail
        audited.clear();
        assertEquals(HELPER, over.readFile("inner.groovy").getText());
        Path helper = shared.toRealPath().resolve("com/acme/Helper.groovy");
        assertTrue(audited.calls().toString(), audited.calls().contains(new AuditedFileSystem.Call("newInputStream", helper)));
    }

    // ---- SCRIPT_UNREADABLE ---------------------------------------------------------------------------------------

    @Test
    public void aFileThatCannotBeOpenedOrReadIsUnreadableWithoutItsTextOrItsPath() throws Exception {
        Path helper = shared.toRealPath().resolve("com/acme/Helper.groovy");
        for (boolean failAtOpen : new boolean[]{true, false}) {
            AuditedFileSystem audited = audited();
            // the messages of the failures carry the text and the path, so only the class name may reach the answer
            if (failAtOpen) {
                audited.failOn("newInputStream", helper, new AccessDeniedException(helper.toString(), null, HELPER));
            } else {
                audited.failReadingOf(helper, new IOException(HELPER + helper));
            }
            ScriptSourceReaderImpl over = readerOver(audited);

            for (String path : new String[]{"com/acme/Helper.groovy", shared.resolve("com/acme/Helper.groovy").toString()}) {
                assertUnreadable(refused("SCRIPT_UNREADABLE", () -> over.readFile(path)), helper);
            }
        }
    }

    @Test
    public void aFileWhoseRealPathCannotBeResolvedIsUnreadableAndIsNotOpened() throws Exception {
        Path helper = shared.toRealPath().resolve("com/acme/Helper.groovy");
        AuditedFileSystem audited = audited();
        audited.failOn("toRealPath", helper, new AccessDeniedException(helper.toString(), null, HELPER));
        ScriptSourceReaderImpl over = readerOver(audited);

        for (String path : new String[]{"com/acme/Helper.groovy", shared.resolve("com/acme/Helper.groovy").toString()}) {
            assertUnreadable(refused("SCRIPT_UNREADABLE", () -> over.readFile(path)), helper);
        }

        for (AuditedFileSystem.Call call : audited.calls()) {
            assertFalse(call.toString(), Set.of("newInputStream", "newByteChannel").contains(call.operation()));
        }
    }

    private static void assertUnreadable(String message, Path file) {
        assertTrue(message, message.startsWith("SCRIPT_UNREADABLE:"));
        assertFalse(message, message.contains("привет"));
        assertFalse(message, message.contains("package com.acme"));
        assertFalse(message, message.contains(file.toString()));
        assertFalse(message, message.contains("acme"));
    }

    private AuditedFileSystem audited() {
        return new AuditedFileSystem(fs);
    }

    private ScriptSourceReaderImpl readerOver(AuditedFileSystem audited) {
        return new ScriptSourceReaderImpl(guard, inspector, ScriptRoots.of(audited.wrap(shared), audited.wrap(local)));
    }

    @Test
    public void aPathThatTheFileSystemCannotParseIsNeverLookedUp() {
        if (windows) {
            try {
                reader.readFile("a<b.groovy");
                fail("accepted");
            } catch (InvalidRequestException expected) {
                assertFalse(expected.getMessage(), expected.getMessage().startsWith("SCRIPT_"));
            }
        } else {
            refused("SCRIPT_NOT_FOUND", () -> reader.readFile("a<b.groovy"));
        }
    }

    @Test
    public void aMissingFileAndADirectoryAreNotFoundAndTheErrorNamesTheRoots() throws Exception {
        for (String path : new String[]{"com/acme/Missing.groovy", "com.groovy"}) {
            String message = refused("SCRIPT_NOT_FOUND", () -> reader.readFile(path));
            assertTrue(message, message.contains(shared.toRealPath().toString()));
            assertTrue(message, message.contains(local.toRealPath().toString()));
        }
    }

    @Test
    public void emptyOverlongAndNulPathsAreInvalidRequests() {
        for (String path : new String[]{null, "", "   ", "a\u0000.groovy", "a/".repeat(500) + "b.groovy"}) {
            try {
                reader.readFile(path);
                fail("accepted: " + path);
            } catch (InvalidRequestException expected) {
                assertFalse(expected.getMessage(), expected.getMessage().startsWith("SCRIPT_"));
            }
        }
    }

    @Test
    public void aFileOverFourMebibytesIsRefusedAndOneOfExactlyFourIsReadAndCut() throws Exception {
        int limit = 4 * 1024 * 1024;
        Files.write(shared.resolve("Big.groovy"), "a".repeat(limit + 1).getBytes(StandardCharsets.UTF_8));
        Files.write(shared.resolve("Edge.groovy"), "b".repeat(limit).getBytes(StandardCharsets.UTF_8));

        String message = refused("SCRIPT_TOO_LARGE", () -> reader.readFile("Big.groovy"));
        ScriptSourceView edge = reader.readFile("Edge.groovy");

        assertTrue(message, message.contains(String.valueOf(limit + 1)));
        assertEquals(limit, edge.getLength());
        assertTrue(edge.isTruncated());
        assertEquals(100_000, edge.getText().length());
    }

    // ---- AC-4: redaction and the limit of the text ------------------------------------------------------------

    @Test
    public void aFileIsRedactedBeforeItIsReturned() throws Exception {
        Files.write(shared.resolve("Secrets.groovy"), SECRET_SCRIPT.getBytes(StandardCharsets.UTF_8));

        ScriptSourceView view = reader.readFile("Secrets.groovy");

        assertTrue(view.isRedacted());
        assertNoSecrets(view.getText());
        assertTrue(view.getText().contains("desk-top"));
        assertTrue(view.getText().contains("password = \"[REDACTED]\""));
        assertFalse(view.isTruncated());
    }

    @Test
    public void aLongFileKeepsTheFirstHundredThousandCharactersAndReportsTheRedactedLength() throws Exception {
        String secret = "tail-secret-value";
        String content = "def a = 1\n".repeat(25_000) + "password = \"" + secret + "\"";
        Files.write(shared.resolve("Long.groovy"), content.getBytes(StandardCharsets.UTF_8));

        ScriptSourceView view = reader.readFile("Long.groovy");

        assertTrue(view.isTruncated());
        assertTrue(view.isRedacted());
        assertEquals(100_000, view.getText().length());
        assertEquals(content.substring(0, 100_000), view.getText());
        assertEquals(content.length() - secret.length() + "[REDACTED]".length(), view.getLength());
        assertFalse(view.getText().contains(secret));
    }

    @Test
    public void aFileOfExactlyTheLimitIsNotTruncated() throws Exception {
        Files.write(shared.resolve("Exact.groovy"), "x".repeat(100_000).getBytes(StandardCharsets.UTF_8));
        Files.write(shared.resolve("One.groovy"), "x".repeat(100_001).getBytes(StandardCharsets.UTF_8));

        assertFalse(reader.readFile("Exact.groovy").isTruncated());
        assertEquals(100_000, reader.readFile("Exact.groovy").getText().length());
        assertTrue(reader.readFile("One.groovy").isTruncated());
        assertEquals(100_001, reader.readFile("One.groovy").getLength());
    }

    @Test
    public void theCutNeverSplitsASurrogatePair() throws Exception {
        String content = "x".repeat(99_999) + "\uD83D\uDE00" + "tail";
        Files.write(shared.resolve("Emoji.groovy"), content.getBytes(StandardCharsets.UTF_8));

        ScriptSourceView view = reader.readFile("Emoji.groovy");

        assertTrue(view.isTruncated());
        assertEquals("x".repeat(99_999), view.getText());
        assertEquals(content.length(), view.getLength());
    }

    @Test
    public void thePathInTheAnswerIsRedactedToo() throws Exception {
        Path dir = Files.createDirectories(shared.resolve("ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456"));
        write(dir, "Tool.groovy", "def x = 1\n");

        ScriptSourceView view = reader.readFile("ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456/Tool.groovy");

        assertEquals("[REDACTED]/Tool.groovy", view.getScriptPath());
        assertTrue(view.isRedacted());
        assertEquals("def x = 1\n", view.getText());
    }

    // ---- AC-3: the script of a workflow rule --------------------------------------------------------------------

    @Test
    public void aValidatorWithAnInlineScriptReturnsTheWholeScriptAndTheAddress() throws Exception {
        String fingerprint = validatorFingerprint(active, 11, 1);

        ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", fingerprint);

        assertEquals("INLINE", view.getOrigin());
        assertEquals(inline("ACTIVE", "json"), view.getText());
        assertTrue("the full script, not the 500-char preview", view.getText().length() > 500);
        assertEquals(view.getText().length(), view.getLength());
        assertFalse(view.isTruncated());
        assertFalse(view.isRedacted());
        assertNull(view.getScriptPath());
        assertNull(view.getRoot());
        assertEquals(NAME, view.getWorkflow());
        assertEquals("ACTIVE", view.getVersion());
        assertEquals(Integer.valueOf(11), view.getActionId());
        assertEquals("VALIDATOR", view.getRuleType());
        assertEquals(fingerprint, view.getFingerprint());
        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(view));
        assertFalse(json.has("root"));
        assertFalse(json.has("scriptPath"));
        assertEquals(11, json.get("actionId").intValue());
    }

    @Test
    public void everyKindOfRuleAndEveryScriptArgumentIsFoundByItsFingerprint() throws Exception {
        ConditionNode nested = conditionRoot().getChildren().get(1);
        List<WorkflowPostFunctionsView.PostFunctionNode> functions = postFunctions();
        List<String[]> cases = List.of(
                new String[]{"VALIDATOR", validatorFingerprint(active, 11, 6), inline("ACTIVE", "validator-plain")},
                new String[]{"CONDITION", nested.getChildren().get(0).getFingerprint(), inline("ACTIVE", "condition")},
                new String[]{"CONDITION", nested.getChildren().get(1).getFingerprint(), inline("ACTIVE", "condition-plain")},
                new String[]{"POST_FUNCTION", functions.get(1).getFingerprint(), inline("ACTIVE", "function-json")},
                new String[]{"POST_FUNCTION", functions.get(2).getFingerprint(), inline("ACTIVE", "function-plain")});

        for (String[] c : cases) {
            ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, c[0], c[1]);

            assertEquals(c[0], "INLINE", view.getOrigin());
            assertEquals(c[0], c[2], view.getText());
            assertEquals(c[0], c[0], view.getRuleType());
            assertEquals(c[0], c[1], view.getFingerprint());
        }
    }

    @Test
    public void aRuleWithAScriptFileReturnsTheFileFromTheRoots() throws Exception {
        ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", validatorFingerprint(active, 11, 2));

        assertEquals("FILE", view.getOrigin());
        assertEquals(HELPER, view.getText());
        assertEquals("com/acme/Helper.groovy", view.getScriptPath());
        assertEquals(shared.toRealPath().toString(), view.getRoot());
        assertEquals(NAME, view.getWorkflow());
        assertEquals(Integer.valueOf(11), view.getActionId());
    }

    @Test
    public void aRuleWithAnInlineScriptAndAPathReturnsTheScriptAndTheRedactedPathWithoutReadingTheFile() throws Exception {
        ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", validatorFingerprint(active, 11, 4));

        assertEquals("INLINE", view.getOrigin());
        assertEquals("inline wins over the path", view.getText());
        assertEquals("https://u:[REDACTED]@h/x.groovy", view.getScriptPath());
        assertNull(view.getRoot());
        assertTrue(view.isRedacted());
    }

    @Test
    public void aRuleWhosePathLeavesTheRootsIsRefusedLikeAFile() throws Exception {
        String message = refused("SCRIPT_PATH_OUTSIDE_ROOTS",
                () -> reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", validatorFingerprint(active, 11, 5)));

        assertFalse(message, message.contains(OUTSIDE));
    }

    @Test
    public void aRuleWithoutAScriptHasNone() throws Exception {
        refused("RULE_HAS_NO_SCRIPT",
                () -> reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", validatorFingerprint(active, 11, 3)));
        refused("RULE_HAS_NO_SCRIPT", () -> reader.readRule(NAME, "ACTIVE", 11, "CONDITION",
                conditionRoot().getChildren().get(0).getFingerprint()));
        refused("RULE_HAS_NO_SCRIPT", () -> reader.readRule(NAME, "ACTIVE", 11, "POST_FUNCTION",
                postFunctions().get(0).getFingerprint()));
        refused("RULE_HAS_NO_SCRIPT", () -> reader.readRule(NAME, "ACTIVE", 11, "POST_FUNCTION",
                postFunctions().get(3).getFingerprint()));
    }

    @Test
    public void aFingerprintThatIsNotOnTheTransitionIsNotFoundAndSoIsOneOfAnotherRuleType() throws Exception {
        String validator = validatorFingerprint(active, 11, 1);
        ConditionNode root = conditionRoot();

        String message = refused("RULE_NOT_FOUND",
                () -> reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", ZERO_FINGERPRINT));

        assertTrue(message, message.contains("get_workflow_validators"));
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 11, "CONDITION", validator));
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 11, "POST_FUNCTION", validator));
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 11, "CONDITION", root.getFingerprint()));
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 11, "CONDITION",
                root.getChildren().get(1).getFingerprint()));
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 12, "VALIDATOR", validator));
    }

    @Test
    public void aTransitionThatDoesNotExistIsNotFound() {
        refused("TRANSITION_NOT_FOUND", () -> reader.readRule(NAME, "ACTIVE", 999, "VALIDATOR", ZERO_FINGERPRINT));
    }

    @Test
    public void theDraftIsReadFromTheDraftAndAMissingDraftIsRefused() throws Exception {
        String activeFingerprint = validatorFingerprint(active, 11, 1);
        try {
            reader.readRule(NAME, "DRAFT", 11, "VALIDATOR", activeFingerprint);
            fail("no draft");
        } catch (InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("has no draft"));
        }
        draft = workflow("DRAFT");

        ScriptSourceView view = reader.readRule(NAME, "DRAFT", 11, "VALIDATOR", validatorFingerprint(draft, 11, 1));

        assertEquals(inline("DRAFT", "json"), view.getText());
        assertEquals("DRAFT", view.getVersion());
        assertEquals(inline("ACTIVE", "json"), reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", activeFingerprint).getText());
        refused("RULE_NOT_FOUND", () -> reader.readRule(NAME, "DRAFT", 11, "VALIDATOR", activeFingerprint));
    }

    @Test
    public void badAddressesAreInvalidRequestsWithoutACode() throws Exception {
        String fingerprint = validatorFingerprint(active, 11, 1);
        String[][] bad = {
                {"", "ACTIVE", "VALIDATOR", fingerprint}, {null, "ACTIVE", "VALIDATOR", fingerprint},
                {NAME, "BOTH", "VALIDATOR", fingerprint}, {NAME, "active", "VALIDATOR", fingerprint},
                {NAME, null, "VALIDATOR", fingerprint}, {NAME, "ACTIVE", "OTHER", fingerprint},
                {NAME, "ACTIVE", null, fingerprint}, {NAME, "ACTIVE", "VALIDATOR", fingerprint.toUpperCase()},
                {NAME, "ACTIVE", "VALIDATOR", fingerprint.substring(1)}, {NAME, "ACTIVE", "VALIDATOR", null},
                {"No such workflow", "ACTIVE", "VALIDATOR", fingerprint}};
        for (String[] a : bad) {
            try {
                reader.readRule(a[0], a[1], 11, a[2], a[3]);
                fail("accepted " + Arrays.toString(a));
            } catch (InvalidRequestException expected) {
                assertFalse(expected.getMessage(), expected.getMessage().startsWith("RULE_"));
                assertFalse(expected.getMessage(), expected.getMessage().startsWith("SCRIPT_"));
            }
        }
    }

    @Test
    public void readingARuleNeverChangesTheDescriptor() throws Exception {
        String before = DescriptorFacts.xml(DescriptorFacts.locate(active).get(11).action());
        for (int position = 1; position <= 6; position++) {
            try {
                reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", validatorFingerprint(active, 11, position));
            } catch (InvalidRequestException expected) {
                // the rules without a script or with a path outside the roots are refused; the descriptor stays
            }
        }
        for (String type : new String[]{"CONDITION", "POST_FUNCTION"}) {
            try {
                reader.readRule(NAME, "ACTIVE", 11, type, ZERO_FINGERPRINT);
            } catch (InvalidRequestException expected) {
                // not found
            }
        }

        assertEquals(before, DescriptorFacts.xml(DescriptorFacts.locate(active).get(11).action()));
    }

    // ---- AC-4 for rules -----------------------------------------------------------------------------------------

    @Test
    public void anInlineScriptIsRedactedLikeTheDetailsOfTheReaders() throws Exception {
        active = workflow("ACTIVE", SECRET_SCRIPT);
        WorkflowValidatorsView view0 = validatorsView("ACTIVE");
        WorkflowValidatorsView.ValidatorView secret = view0.getTransitions().get(transitionIndex(view0, 11))
                .getValidators().get(0);

        ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", secret.getFingerprint());

        assertTrue(view.isRedacted());
        assertNoSecrets(view.getText());
        assertTrue(view.getText().contains("desk-top"));
        assertTrue("short enough to be shown whole as the preview", view.getText().length() < 500);
        assertEquals("the details of the reader show the very same redacted text", view.getText(),
                secret.getDetails().getScriptPreview());
        assertEquals(view.getLength(), secret.getDetails().getScriptLength().intValue());
    }

    @Test
    public void aLongInlineScriptIsCutAfterRedaction() throws Exception {
        String secret = "tail-secret-value";
        String script = "def a = 1\n".repeat(25_000) + "password = \"" + secret + "\"";
        active = workflow("ACTIVE", script);
        String fingerprint = validatorFingerprint(active, 11, 1);

        ScriptSourceView view = reader.readRule(NAME, "ACTIVE", 11, "VALIDATOR", fingerprint);

        assertTrue(view.isTruncated());
        assertTrue(view.isRedacted());
        assertEquals(100_000, view.getText().length());
        assertEquals(script.substring(0, 100_000), view.getText());
        assertEquals(script.length() - secret.length() + "[REDACTED]".length(), view.getLength());
    }

    // ---- AC-5: administrators only ------------------------------------------------------------------------------

    @Test
    public void aCallerWhoIsNotAnAdministratorGetsTheAccessErrorAndNothingIsLookedAt() {
        ScriptRoots roots = mock(ScriptRoots.class);
        ScriptSourceReaderImpl guarded = new ScriptSourceReaderImpl(guard, inspector, roots);
        for (boolean anonymous : new boolean[]{true, false}) {
            AccessException denied = new AccessException(anonymous ? "Authentication required" : "Administrator required",
                    anonymous);
            doThrow(denied).when(guard).requireAdministrator();
            try {
                guarded.readFile("com/acme/Helper.groovy");
                fail("a file must not be read for " + (anonymous ? "an anonymous caller" : "a non-administrator"));
            } catch (AccessException expected) {
                assertSame(denied, expected);
            }
            try {
                guarded.readRule(NAME, "ACTIVE", 11, "VALIDATOR", ZERO_FINGERPRINT);
                fail("a rule must not be read");
            } catch (AccessException expected) {
                assertSame(denied, expected);
            }
        }
        verifyNoInteractions(inspector, roots);
    }

    // ---- fixtures ------------------------------------------------------------------------------------------------

    private String abs(String unixPath) {
        return windows ? "C:" + unixPath.replace('/', '\\') : unixPath;
    }

    private Path dir(String unixPath) throws IOException {
        return Files.createDirectories(fs.getPath(abs(unixPath)));
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertNoSecrets(String text) {
        for (String secret : SECRETS) assertFalse("secret leaked: " + secret, text.contains(secret));
    }

    private String refused(String code, Runnable call) {
        try {
            call.run();
        } catch (InvalidRequestException expected) {
            assertTrue("expected " + code + " but got: " + expected.getMessage(), expected.getMessage().startsWith(code + ":"));
            return expected.getMessage();
        }
        throw new AssertionError("expected " + code + " but the call succeeded");
    }

    private static JiraWorkflow jw(WorkflowDescriptor d) {
        JiraWorkflow workflow = mock(JiraWorkflow.class);
        when(workflow.getName()).thenReturn(NAME);
        when(workflow.getDescriptor()).thenReturn(d);
        return workflow;
    }

    // The fingerprints come from the real readers over the same inspector, not from a copy of their algorithm.

    private WorkflowValidatorsView validatorsView(String version) {
        ScriptRunnerGate gate = mock(ScriptRunnerGate.class);
        when(gate.status()).thenReturn(new ScriptRunnerStatus(true, true, "9.46.0", true, null));
        return new WorkflowValidatorReaderImpl(guard, inspector, mock(FieldManager.class), mock(FieldScreenManager.class),
                gate).read(NAME, version);
    }

    /** The root of the conditions of transition 11 of the active version, as get_workflow_conditions reads it. */
    private ConditionNode conditionRoot() {
        ScriptRunnerGate gate = mock(ScriptRunnerGate.class);
        when(gate.conditionStatus()).thenReturn(new ScriptRunnerStatus(true, true, "9.46.0", true, null));
        WorkflowConditionsView view = new WorkflowConditionReaderImpl(guard, inspector, gate,
                mock(ProjectRoleManager.class), mock(ru.rasulov.workflow.impl.StatusCatalog.class)).read(NAME, "ACTIVE");
        for (WorkflowConditionsView.TransitionConditions t : view.getTransitions()) {
            if (t.getActionId() == 11) return t.getRoot();
        }
        throw new AssertionError("no transition 11");
    }

    /** The post-functions of transition 11 of the active version, as get_workflow_postfunctions reads them. */
    private List<WorkflowPostFunctionsView.PostFunctionNode> postFunctions() {
        WorkflowPostFunctionsView view = new WorkflowPostFunctionReaderImpl(guard, inspector).read(NAME, "ACTIVE");
        for (WorkflowPostFunctionsView.TransitionPostFunctions t : view.getTransitions()) {
            if (t.getActionId() == 11) return t.getPostFunctions();
        }
        throw new AssertionError("no transition 11");
    }

    private static int transitionIndex(WorkflowValidatorsView view, int actionId) {
        for (int i = 0; i < view.getTransitions().size(); i++) {
            if (view.getTransitions().get(i).getActionId() == actionId) return i;
        }
        throw new AssertionError("no transition " + actionId);
    }

    /** The fingerprint that get_workflow_validators gives the validator at {@code position} of the transition. */
    private String validatorFingerprint(WorkflowDescriptor descriptor, int actionId, int position) {
        WorkflowValidatorsView view = validatorsView(descriptor == draft ? "DRAFT" : "ACTIVE");
        return view.getTransitions().get(transitionIndex(view, actionId)).getValidators().get(position - 1).getFingerprint();
    }

    /** A script of more than 500 characters that starts with the version and the argument it is stored in. */
    private static String inline(String version, String where) {
        StringBuilder script = new StringBuilder("// " + version + " " + where + "\n");
        for (int i = 0; i < 40; i++) script.append("assert issue.id != ").append(i).append(" // check\n");
        return script.append("// END-OF-SCRIPT").toString();
    }

    private static String esc(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String args(String... nameValue) {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < nameValue.length; i += 2) {
            xml.append("<arg name=\"").append(nameValue[i]).append("\">").append(esc(nameValue[i + 1])).append("</arg>");
        }
        return xml.toString();
    }

    private static String json(String script, String path) throws Exception {
        java.util.Map<String, String> map = new java.util.LinkedHashMap<String, String>();
        if (script != null) map.put("script", script);
        if (path != null) map.put("scriptPath", path);
        return MAPPER.writeValueAsString(map);
    }

    private static WorkflowDescriptor workflow(String version) throws Exception {
        return workflow(version, null);
    }

    /**
     * Transition 11 of step 1 with six validators (1 inline JSON script, 2 script file, 3 no script, 4 inline script and a
     * path, 5 path outside the roots, 6 FIELD_SCRIPT), conditions AND[permission, OR[FIELD_CONDITION, FIELD_SCRIPT]] and
     * post-functions status, JSON script, FIELD_SCRIPT, a class without a script. {@code firstScript} replaces the JSON
     * validator script when it is given.
     */
    private static WorkflowDescriptor workflow(String version, String firstScript) throws Exception {
        String validators = "<validators>"
                + "<validator name=\"\" type=\"class\">" + args("FIELD_SCRIPT_FILE_OR_SCRIPT",
                json(firstScript != null ? firstScript : inline(version, "json"), null),
                "class.name", "com.onresolve.jira.groovy.GroovyValidator") + "</validator>"
                + "<validator name=\"\" type=\"class\">" + args("FIELD_SCRIPT_FILE_OR_SCRIPT", "com/acme/Helper.groovy",
                "class.name", "com.onresolve.jira.groovy.GroovyValidator") + "</validator>"
                + "<validator name=\"\" type=\"class\">" + args("channel", "ops", "class.name", "com.acme.PolicyValidator")
                + "</validator>"
                + "<validator name=\"\" type=\"class\">" + args("FIELD_SCRIPT_FILE_OR_SCRIPT",
                json("inline wins over the path", "https://u:hunter2pw@h/x.groovy"),
                "class.name", "com.onresolve.jira.groovy.GroovyValidator") + "</validator>"
                + "<validator name=\"\" type=\"class\">" + args("FIELD_SCRIPT_FILE_OR_SCRIPT", "../outside.groovy",
                "class.name", "com.onresolve.jira.groovy.GroovyValidator") + "</validator>"
                + "<validator name=\"\" type=\"class\">" + args("FIELD_SCRIPT", inline(version, "validator-plain"),
                "class.name", "com.onresolve.jira.groovy.GroovyValidator") + "</validator>"
                + "</validators>";
        String conditions = "<restrict-to><conditions type=\"AND\">"
                + "<condition type=\"class\">" + args("permission", "RESOLVE_ISSUES", "class.name",
                "com.atlassian.jira.workflow.condition.PermissionCondition") + "</condition>"
                + "<conditions type=\"OR\">"
                + "<condition type=\"class\">" + args("FIELD_CONDITION", inline(version, "condition"), "class.name",
                "com.onresolve.jira.groovy.GroovyCondition") + "</condition>"
                + "<condition type=\"class\">" + args("FIELD_SCRIPT", inline(version, "condition-plain"), "class.name",
                "com.onresolve.jira.groovy.GroovyCondition") + "</condition>"
                + "</conditions></conditions></restrict-to>";
        String functions = EditFixtures.STATUS
                + "<function type=\"class\">" + args("FIELD_SCRIPT_FILE_OR_SCRIPT", json(inline(version, "function-json"), null),
                "class.name", "com.onresolve.jira.groovy.GroovyFunction") + "</function>"
                + "<function type=\"class\">" + args("FIELD_SCRIPT", inline(version, "function-plain"),
                "class.name", "com.onresolve.jira.groovy.GroovyFunction") + "</function>"
                + EditFixtures.fn("com.acme.jira.NotifyFunction", "channel", "ops");
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD + "\n<workflow>"
                + "<meta name=\"jira.description\">Support</meta>"
                + "<initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" "
                + "status=\"open\" step=\"1\"><post-functions>"
                + EditFixtures.fn("com.atlassian.jira.workflow.function.issue.IssueCreateFunction")
                + "</post-functions></unconditional-result></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"11\" name=\"Start\">" + conditions + validators
                + "<results><unconditional-result old-status=\"Not Done\" status=\"Done\" step=\"2\"><post-functions>"
                + functions + "</post-functions></unconditional-result></results></action>"
                + "<action id=\"12\" name=\"Other\"><results><unconditional-result old-status=\"Not Done\" "
                + "status=\"Done\" step=\"2\"><post-functions>" + EditFixtures.STATUS
                + "</post-functions></unconditional-result></results></action>"
                + "</actions></step>"
                + "<step id=\"2\" name=\"Done\"><meta name=\"jira.status.id\">5</meta></step>"
                + "</steps></workflow>";
        return WorkflowUtil.convertXMLtoWorkflowDescriptor(xml);
    }
}
