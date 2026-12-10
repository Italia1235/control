package ru.rasulov.scriptrunner.impl;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.*;

/** Pure unit tests for offline Groovy snippet extraction, allowlist discipline, and classpath metadata checks. */
public class ScriptRunnerCorpusCompileSupportTest {

    @Test
    public void extractorRejectsUnclosedSecondGroovyBlockWithCardIdAndBlockNumber() {
        String markdown = """
                Intro
                ```groovy
                def first = 1
                ```
                Second broken block:
                ```groovy
                def second = 2
                """;
        try {
            ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("reference.sample", "reference", markdown);
            fail("Expected failure on unclosed second groovy block");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("reference.sample"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("#2"));
        }
    }

    @Test
    public void extractorReturnsAllValidGroovyBlocksAndIgnoresOtherLanguages() {
        String markdown = """
                ```json
                {"ignored": true}
                ```
                ```groovy
                def a = 1
                ```
                ~~~groovy
                def b = 2
                ~~~
                """;
        var blocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.sample", "contract", markdown);
        assertEquals(2, blocks.size());
        assertEquals(1, blocks.get(0).blockIndex());
        assertEquals("def a = 1", blocks.get(0).code());
        assertEquals(2, blocks.get(1).blockIndex());
        assertEquals("def b = 2", blocks.get(1).code());
    }

    @Test
    public void extractorPreservesLeadingBlankLinesForExactBaselineComparison() {
        String oneLeading = "```groovy\n\ndef a = 1\n```\n";
        String twoLeading = "```groovy\r\n\r\n\r\ndef a = 1\r\n```\r\n";
        var b1 = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.listener", "contract", oneLeading);
        var b2 = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks("contract.listener", "contract", twoLeading);
        assertEquals(1, b1.size());
        assertEquals("\ndef a = 1", b1.get(0).code());
        assertFalse("Leading blank line must not be stripped", "def a = 1".equals(b1.get(0).code()));
        assertEquals(1, b2.size());
        assertEquals("\n\ndef a = 1", b2.get(0).code());
    }

    @Test
    public void parserEnforcesExactOneToOneResultCountAndPassOnlyOutsideAllowlist() {
        var s1 = new ScriptRunnerCorpusCompileSupport.Snippet("contract.a", "contract", 1, "def a = 1");
        var s2 = new ScriptRunnerCorpusCompileSupport.Snippet("contract.b", "contract", 1, "def b = 2");
        String header = "TARGET\t17\t4.0.29\t9.47.0\t10.3.24\tcom.adaptavist.hapi.jira.Hapi\n";

        var ok = ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                0, header + line("PASS", "ok") + line("PASS", "ok"), "", List.of(s1, s2), List.of());
        assertEquals(2, ok.results().size());

        // Missing second output line must fail and identify contract.b#1 without fabricating a compiler status
        IllegalStateException missingErr = ScriptRunnerCorpusCompileSupport.expectThrows(IllegalStateException.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("PASS", "ok"), "", List.of(s1, s2), List.of()));
        assertTrue(missingErr.getMessage(), missingErr.getMessage().contains("mismatch"));
        assertTrue(missingErr.getMessage(), missingErr.getMessage().contains("contract.b#1"));
        assertFalse(missingErr.getMessage(), missingErr.getMessage().contains("FAIL"));

        // Extra third output line must fail and report its 1-based position and decoded diagnostic
        IllegalStateException extraErr = ScriptRunnerCorpusCompileSupport.expectThrows(IllegalStateException.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("PASS", "ok") + line("PASS", "ok") + line("FAIL", "unexpected extra"),
                        "", List.of(s1, s2), List.of()));
        assertTrue(extraErr.getMessage(), extraErr.getMessage().contains("line #3"));
        assertTrue(extraErr.getMessage(), extraErr.getMessage().contains("unexpected extra"));

        // FAIL outside allowlist must fail even when process exitCode == 0
        AssertionError failErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("PASS", "ok") + line("FAIL", "Groovy syntax error"), "",
                        List.of(s1, s2), List.of()));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("contract.b#1"));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("FAIL"));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("Groovy syntax error"));

        // BLOCKED outside allowlist must fail
        AssertionError blockedErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("BLOCKED", "LinkageError"), "", List.of(s1), List.of()));
        assertTrue(blockedErr.getMessage(), blockedErr.getMessage().contains("contract.a#1"));
        assertTrue(blockedErr.getMessage(), blockedErr.getMessage().contains("BLOCKED"));
        assertTrue(blockedErr.getMessage(), blockedErr.getMessage().contains("LinkageError"));
    }

    @Test
    public void allowlistAcceptsOnlyExpectedAnnotationBlockedAndRejectsFailOrOtherBlockedReason() {
        var rest = new ScriptRunnerCorpusCompileSupport.Snippet("contract.rest-endpoint", "contract", 1, "@BaseScript CustomEndpointDelegate d");
        var allow = List.of(new ScriptRunnerCorpusCompileSupport.AllowlistEntry(
                "contract.rest-endpoint", 1, "BaseScript", "REST endpoint @BaseScript is blocked by offline harness"));
        String header = "TARGET\t17\t4.0.29\t9.47.0\t10.3.24\tcom.adaptavist.hapi.jira.Hapi\n";

        // Expected BLOCKED with exact annotation diagnostic -> accepted
        var accepted = ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                0, header + line("BLOCKED", "Compile-time behavior not allowed in offline calibration: @BaseScript"),
                "", List.of(rest), allow);
        assertEquals("BLOCKED", accepted.results().get(0).status());

        // BLOCKED due to LinkageError on allowlisted block -> MUST FAIL (assertThrows never catches JUnit's fail())
        AssertionError linkageErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("BLOCKED", "java.lang.NoClassDefFoundError: com/atlassian/jira/Missing"),
                        "", List.of(rest), allow));
        assertTrue(linkageErr.getMessage(), linkageErr.getMessage().contains("contract.rest-endpoint#1"));
        assertTrue(linkageErr.getMessage(), linkageErr.getMessage().contains("BaseScript"));
        assertTrue(linkageErr.getMessage(), linkageErr.getMessage().contains("NoClassDefFoundError"));

        // BLOCKED due to different annotation -> MUST FAIL
        AssertionError otherAnnErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("BLOCKED", "Compile-time behavior not allowed in offline calibration: @Grab"),
                        "", List.of(rest), allow));
        assertTrue(otherAnnErr.getMessage(), otherAnnErr.getMessage().contains("contract.rest-endpoint#1"));
        assertTrue(otherAnnErr.getMessage(), otherAnnErr.getMessage().contains("@Grab"));

        // FAIL on allowlisted block -> MUST FAIL
        AssertionError failErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.parseAndVerifyCompilerOutput(
                        0, header + line("FAIL", "Groovy syntax at 1:1"), "", List.of(rest), allow));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("contract.rest-endpoint#1"));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("FAIL"));
        assertTrue(failErr.getMessage(), failErr.getMessage().contains("Groovy syntax at 1:1"));
    }

    @Test
    public void verifyJiraApiMetadataRejectsSpoofedJarWithExpectedFilename() throws Exception {
        Path temp = Files.createTempDirectory("sr-jira-meta-test-");
        try {
            Path validJar = createSyntheticJiraApiJar(temp.resolve("valid").resolve("jira-api-10.3.24.jar"),
                    "groupId=com.atlassian.jira\nartifactId=jira-api\nversion=10.3.24\n");
            ScriptRunnerCorpusCompileSupport.verifyJiraApiMetadata(List.of(validJar), "10.3.24");

            // Same expected filename jira-api-10.3.24.jar, but wrong version inside pom.properties
            Path wrongVersionJar = createSyntheticJiraApiJar(temp.resolve("wrong").resolve("jira-api-10.3.24.jar"),
                    "groupId=com.atlassian.jira\nartifactId=jira-api\nversion=10.3.25\n");
            try {
                ScriptRunnerCorpusCompileSupport.verifyJiraApiMetadata(List.of(wrongVersionJar), "10.3.24");
                fail("Expected rejection of spoofed jira-api-10.3.24.jar with version 10.3.25");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("10.3.25"));
            }

            // Same expected filename jira-api-10.3.24.jar, missing pom.properties
            Path missingMetaJar = createSyntheticJiraApiJar(temp.resolve("missing").resolve("jira-api-10.3.24.jar"), null);
            try {
                ScriptRunnerCorpusCompileSupport.verifyJiraApiMetadata(List.of(missingMetaJar), "10.3.24");
                fail("Expected rejection of jira-api-10.3.24.jar without pom.properties");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("pom.properties"));
            }
        } finally {
            deleteQuietly(temp);
        }
    }

    @Test
    public void explicitEnvClasspathNeverFallsBackAndRejectsMissingOrMalformedArgfile() throws Exception {
        Path temp = Files.createTempDirectory("sr-cp-resolve-test-");
        try {
            Path fakeStand = temp.resolve("stand");
            Files.createDirectories(fakeStand);

            // Missing explicit path -> fails even if defaultStandDir exists
            Path missing = temp.resolve("does-not-exist.args");
            try {
                ScriptRunnerCorpusCompileSupport.resolveTargetClasspath(missing.toString(), fakeStand);
                fail("Expected failure for missing explicit classpath");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(ScriptRunnerCorpusCompileSupport.ENV_TARGET_CLASSPATH));
            }

            // Malformed argfile -> fails
            Path malformed = temp.resolve("bad.args");
            Files.writeString(malformed, "not-an-argfile\n", StandardCharsets.UTF_8);
            try {
                ScriptRunnerCorpusCompileSupport.resolveTargetClasspath(malformed.toString(), fakeStand);
                fail("Expected failure for malformed argfile");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("argfile"));
            }

            // Valid argfile with existing JAR -> resolves strictly from argfile
            Path jar = createSyntheticJiraApiJar(temp.resolve("jira-api-10.3.24.jar"),
                    "groupId=com.atlassian.jira\nartifactId=jira-api\nversion=10.3.24\n");
            Path validArgfile = temp.resolve("valid.args");
            Files.writeString(validArgfile, "-cp\n" + ScriptRunnerCorpusCompileSupport.quotedArg(jar.toString()) + "\n",
                    StandardCharsets.UTF_8);
            var resolved = ScriptRunnerCorpusCompileSupport.resolveTargetClasspath(validArgfile.toString(), null);
            assertEquals(List.of(jar.toRealPath()), resolved);
        } finally {
            deleteQuietly(temp);
        }
    }

    private static String line(String status, String message) {
        return status + "\t" + Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8)) + "\n";
    }

    private static Path createSyntheticJiraApiJar(Path target, String pomProperties) throws IOException {
        Files.createDirectories(target.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(target))) {
            jos.putNextEntry(new JarEntry("com/atlassian/jira/event/issue/IssueEvent.class"));
            jos.write(new byte[] {0x00});
            jos.closeEntry();
            if (pomProperties != null) {
                jos.putNextEntry(new JarEntry("META-INF/maven/com.atlassian.jira/jira-api/pom.properties"));
                jos.write(pomProperties.getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
        return target;
    }

    private static void deleteQuietly(Path root) {
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
        }
    }
}
