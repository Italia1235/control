package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.workflow.WorkflowUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.FunctionDescriptor;
import com.opensymphony.workflow.loader.ValidatorDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.Assert.*;
import static ru.rasulov.workflow.impl.edit.EditFixtures.DTD;

/** Behavioral tests for AC-1..AC-4: fingerprinting, OTHER extraction, secret redaction and size budgets. */
public class OtherRuleDetailsTest {

    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final ObjectMapper GETTER_BLIND = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false);

    // ---- AC-1: extraction of notes, scriptPath, scriptPreview, parameters ----

    @Test
    public void extractsNotesJsonScriptAndParametersWithoutDuplicatingExcludedKeys() {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("class.name", "com.onresolve.jira.groovy.GroovyValidator");
        args.put("canned-script", "com.onresolve.scriptrunner.canned.jira.workflow.validators.CustomScriptValidator");
        args.put("FIELD_FUNCTION_ID", "11111111-2222-3333-4444-555555555555");
        args.put("FIELD_NOTES", "  Check Story Points on Review -> Done  ");
        args.put("FIELD_SCRIPT_FILE_OR_SCRIPT",
                "{\"script\":\"issue.getCustomFieldValue(sp) != null\",\"scriptPath\":\"validators/CheckSp.groovy\"}");
        args.put("FIELD_MESSAGE", "Story Points required");
        args.put("FIELD_EMPTY", "");

        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        OtherRuleDetails details = RuleDescriptorSupport.extractOtherDetails(args, budget);

        assertNotNull(details);
        assertEquals("11111111-2222-3333-4444-555555555555", RuleDescriptorSupport.functionId(args));
        assertEquals("Check Story Points on Review -> Done", details.getNote());
        assertEquals("validators/CheckSp.groovy", details.getScriptPath());
        assertEquals("issue.getCustomFieldValue(sp) != null", details.getScriptPreview());
        assertEquals(Integer.valueOf("issue.getCustomFieldValue(sp) != null".length()), details.getScriptLength());
        assertEquals(Boolean.FALSE, details.getScriptTruncated());
        assertEquals(Map.of("FIELD_MESSAGE", "Story Points required"), details.getParameters());
        assertNull(details.getParametersTruncated());
        assertNull(details.getRedacted());
        assertNull(details.getOmittedDueToBudget());
        assertFalse(budget.truncated());
    }

    @Test
    public void extractsPlainScriptPathPlainGroovyClosureAndFallbackScriptKeys() {
        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();

        // Plain .groovy path in FIELD_SCRIPT_FILE_OR_SCRIPT
        OtherRuleDetails plainPath = RuleDescriptorSupport.extractOtherDetails(
                Map.of("class.name", "c", "FIELD_SCRIPT_FILE_OR_SCRIPT", "com/acme/CheckTransition.groovy"), budget);
        assertNotNull(plainPath);
        assertEquals("com/acme/CheckTransition.groovy", plainPath.getScriptPath());
        assertNull(plainPath.getScriptPreview());

        // Groovy closure starting with '{' (not JSON!) must not throw, treated as inline script
        String closure = "{ it -> it.status.name != 'Cancelled' }";
        OtherRuleDetails groovyClosure = RuleDescriptorSupport.extractOtherDetails(
                Map.of("class.name", "c", "FIELD_SCRIPT_FILE_OR_SCRIPT", closure), budget);
        assertNotNull(groovyClosure);
        assertNull(groovyClosure.getScriptPath());
        assertEquals(closure, groovyClosure.getScriptPreview());
        assertEquals(Integer.valueOf(closure.length()), groovyClosure.getScriptLength());

        // Legacy FIELD_SCRIPT_FILE + FIELD_SCRIPT
        OtherRuleDetails legacy = RuleDescriptorSupport.extractOtherDetails(
                Map.of("class.name", "c", "FIELD_SCRIPT_FILE", "scripts/check.groovy", "FIELD_SCRIPT", "return true"), budget);
        assertNotNull(legacy);
        assertEquals("scripts/check.groovy", legacy.getScriptPath());
        assertEquals("return true", legacy.getScriptPreview());

        // Fallback FIELD_CONDITION
        OtherRuleDetails condition = RuleDescriptorSupport.extractOtherDetails(
                Map.of("class.name", "c", "FIELD_CONDITION", "issue.priority?.name == 'High'"), budget);
        assertNotNull(condition);
        assertEquals("issue.priority?.name == 'High'", condition.getScriptPreview());
        assertNull(condition.getParameters());
    }

    @Test
    public void returnsNullDetailsWhenOtherRuleHasNoExtraNonEmptyArguments() {
        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("class.name", "com.atlassian.servicedesk.plugins.approvals.internal.workflow.BlockInProgressApprovalCondition");
        args.put("canned-script", "");
        args.put("FIELD_FUNCTION_ID", "   ");
        args.put("EMPTY_ARG", "");
        args.put("NULL_ARG", null);

        assertNull(RuleDescriptorSupport.extractOtherDetails(args, budget));
        assertNull(RuleDescriptorSupport.functionId(args));
        assertFalse(budget.truncated());
    }

    // ---- AC-2: deterministic canonical SHA-256 fingerprints ----

    @Test
    public void fingerprintsAre64HexArgOrderInvariantAndSensitiveToAnyDescriptorChange() throws Exception {
        ValidatorDescriptor v1 = ValidatorFixtures.validator(
                "<validator name=\"\" type=\"class\"><arg name=\"a\">1</arg><arg name=\"b\">2</arg></validator>");
        ValidatorDescriptor v2 = ValidatorFixtures.validator(
                "<validator name=\"\" type=\"class\"><arg name=\"b\">2</arg><arg name=\"a\">1</arg></validator>");
        ValidatorDescriptor vDiffArg = ValidatorFixtures.validator(
                "<validator name=\"\" type=\"class\"><arg name=\"a\">1</arg><arg name=\"b\">3</arg></validator>");
        ValidatorDescriptor vDiffName = ValidatorFixtures.validator(
                "<validator name=\"n\" type=\"class\"><arg name=\"a\">1</arg><arg name=\"b\">2</arg></validator>");

        String fp1 = RuleDescriptorSupport.validatorFingerprint(v1);
        assertNotNull(fp1);
        assertTrue(fp1, HEX_64.matcher(fp1).matches());
        assertEquals("arg order does not change fingerprint", fp1, RuleDescriptorSupport.validatorFingerprint(v2));
        assertFalse(fp1.equals(RuleDescriptorSupport.validatorFingerprint(vDiffArg)));
        assertFalse(fp1.equals(RuleDescriptorSupport.validatorFingerprint(vDiffName)));

        // Condition negate flag changes fingerprint; compound operator and child order change fingerprint
        WorkflowDescriptor wf = WorkflowUtil.convertXMLtoWorkflowDescriptor("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + DTD
                + "\n<workflow><initial-actions><action id=\"1\" name=\"Create\"><results><unconditional-result old-status=\"null\" status=\"open\" step=\"1\"/></results></action></initial-actions>"
                + "<steps><step id=\"1\" name=\"Open\"><meta name=\"jira.status.id\">1</meta><actions>"
                + "<action id=\"10\" name=\"Go\"><restrict-to><conditions type=\"AND\">"
                + "<condition type=\"class\"><arg name=\"class.name\">c</arg><arg name=\"p\">1</arg></condition>"
                + "<condition type=\"class\" negate=\"true\"><arg name=\"class.name\">c</arg><arg name=\"p\">1</arg></condition>"
                + "</conditions></restrict-to><results><unconditional-result old-status=\"a\" status=\"b\" step=\"1\">"
                + "<post-functions><function type=\"class\"><arg name=\"class.name\">f</arg><arg name=\"k\">v</arg></function>"
                + "<function type=\"class\"><arg name=\"k\">v</arg><arg name=\"class.name\">f</arg></function>"
                + "</post-functions></unconditional-result></results></action></actions></step></steps></workflow>");
        ActionDescriptor action = DescriptorFacts.locate(wf).get(10).action();
        @SuppressWarnings("unchecked")
        List<ConditionDescriptor> conds = (List<ConditionDescriptor>) action.getRestriction().getConditionsDescriptor().getConditions();
        String cFp1 = RuleDescriptorSupport.conditionFingerprint(conds.get(0));
        String cFpNeg = RuleDescriptorSupport.conditionFingerprint(conds.get(1));
        assertTrue(cFp1, HEX_64.matcher(cFp1).matches());
        assertFalse(cFp1.equals(cFpNeg));

        String compAnd = RuleDescriptorSupport.compoundFingerprint("AND", List.of(cFp1, cFpNeg));
        String compOr = RuleDescriptorSupport.compoundFingerprint("OR", List.of(cFp1, cFpNeg));
        String compSwapped = RuleDescriptorSupport.compoundFingerprint("AND", List.of(cFpNeg, cFp1));
        assertTrue(compAnd, HEX_64.matcher(compAnd).matches());
        assertFalse(compAnd.equals(compOr));
        assertFalse(compAnd.equals(compSwapped));

        List<FunctionDescriptor> fns = DescriptorFacts.postFunctions(action.getUnconditionalResult());
        String fFp1 = RuleDescriptorSupport.functionFingerprint(fns.get(0));
        String fFp2 = RuleDescriptorSupport.functionFingerprint(fns.get(1));
        assertTrue(fFp1, HEX_64.matcher(fFp1).matches());
        assertEquals(fFp1, fFp2);
    }

    // ---- AC-3: secret redaction (including scriptPath, quotes, spaces, word boundary \b) ----

    @Test
    public void redactsSecretsAcrossNotesScriptPathScriptPreviewAndParametersWithoutFalsePositiveOnDeskTop() throws Exception {
        String script = "def hdr = 'Authorization: Bearer super_secret_jwt_value'\n"
                + "def b = 'Basic dXNlcjpwYXNzMTIzNA=='\n"
                + "def u = 'https://svc:MyUrlPass99@internal.example/api'\n"
                + "def g = 'ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456'\n"
                + "def s = 'xoxb-1234567890-abcdef123456'\n"
                + "def a = 'AKIAIOSFODNN7EXAMPLE'\n"
                + "def o = 'sk-proj-secretKeyValue123456'\n"
                + "def p1 = password = \"a b c\"\n"
                + "def p2 = api_key : unquotedSecret99; def desk = 'desk-top'\n"
                + "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----";

        Map<String, String> args = new LinkedHashMap<>();
        args.put("class.name", "com.onresolve.jira.groovy.GroovyValidator");
        args.put("FIELD_NOTES", "Uses https://bob:NotePass42@git.local/repo on desk-top");
        args.put("FIELD_SCRIPT_FILE_OR_SCRIPT",
                "{\"scriptPath\":\"https://deploy:PathPass77@repo.local/check.groovy\",\"script\":"
                        + GETTER_BLIND.writeValueAsString(script) + "}");
        args.put("apiToken", "raw-token-value");
        args.put("webhookSecret", "raw-webhook-secret");
        args.put("safeParam", "desk-top glpat-MyGitLabSecret12345");

        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        OtherRuleDetails details = RuleDescriptorSupport.extractOtherDetails(args, budget);

        assertNotNull(details);
        assertEquals(Boolean.TRUE, details.getRedacted());
        String json = GETTER_BLIND.writeValueAsString(details);
        for (String secret : List.of("super_secret_jwt_value", "dXNlcjpwYXNzMTIzNA==", "MyUrlPass99",
                "ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456", "xoxb-1234567890-abcdef123456", "AKIAIOSFODNN7EXAMPLE",
                "sk-proj-secretKeyValue123456", "a b c", "unquotedSecret99", "MIIEowIBAAKCAQEA",
                "NotePass42", "PathPass77", "raw-token-value", "raw-webhook-secret", "glpat-MyGitLabSecret12345")) {
            assertFalse("secret leaked: " + secret + " in " + json, json.contains(secret));
        }
        assertTrue("scriptPath URL credentials redacted", details.getScriptPath().contains("https://deploy:[REDACTED]@repo.local/check.groovy"));
        assertTrue("desk-top must not be redacted in note", details.getNote().contains("desk-top"));
        assertTrue("desk-top must not be redacted in param", details.getParameters().get("safeParam").contains("desk-top"));
        assertEquals("[REDACTED]", details.getParameters().get("apiToken"));
        assertEquals("[REDACTED]", details.getParameters().get("webhookSecret"));
    }

    @Test
    public void redactsQuotedAndUnquotedAssignmentsAndScriptPathViaLegacyKeys() {
        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        OtherRuleDetails d1 = RuleDescriptorSupport.extractOtherDetails(Map.of(
                "class.name", "c",
                "FIELD_SCRIPT_FILE", "https://u:SecretFilePass@host/x.groovy",
                "FIELD_SCRIPT", "password = \"a b c\"; secret : rawVal123, ok = 'desk-top'"), budget);
        assertNotNull(d1);
        assertEquals(Boolean.TRUE, d1.getRedacted());
        assertEquals("https://u:[REDACTED]@host/x.groovy", d1.getScriptPath());
        assertTrue(d1.getScriptPreview(), d1.getScriptPreview().contains("password = \"[REDACTED]\""));
        assertTrue(d1.getScriptPreview(), d1.getScriptPreview().contains("secret : [REDACTED],"));
        assertTrue(d1.getScriptPreview(), d1.getScriptPreview().contains("desk-top"));
        assertFalse(d1.getScriptPreview().contains("a b c"));
        assertFalse(d1.getScriptPreview().contains("rawVal123"));

        // Different secrets produce different fingerprints
        ValidatorDescriptor s1 = ValidatorFixtures.validator(
                "<validator name=\"\" type=\"class\"><arg name=\"apiToken\">secret-one</arg></validator>");
        ValidatorDescriptor s2 = ValidatorFixtures.validator(
                "<validator name=\"\" type=\"class\"><arg name=\"apiToken\">secret-two</arg></validator>");
        String fpSec1 = RuleDescriptorSupport.validatorFingerprint(s1);
        String fpSec2 = RuleDescriptorSupport.validatorFingerprint(s2);
        assertNotNull(fpSec1);
        assertNotNull(fpSec2);
        assertFalse(fpSec1.equals(fpSec2));
    }

    // ---- AC-4: per-rule caps, scriptLength after redaction, and 16,000-char response budget ----

    @Test
    public void enforcesPerRuleTruncationLimitsAndScriptLengthAfterRedaction() {
        String longNote = "N".repeat(400);
        String longPath = "a/".repeat(220) + "Script.groovy";
        String longScriptNoSecret = "x".repeat(2000);
        Map<String, String> args = new LinkedHashMap<>();
        args.put("class.name", "c");
        args.put("FIELD_NOTES", longNote);
        args.put("FIELD_SCRIPT_FILE", longPath);
        args.put("FIELD_SCRIPT", longScriptNoSecret);
        for (int i = 1; i <= 20; i++) {
            args.put(String.format("param_%02d", i), "V".repeat(350));
        }

        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        OtherRuleDetails details = RuleDescriptorSupport.extractOtherDetails(args, budget);

        assertNotNull(details);
        assertEquals(250, details.getNote().length());
        assertTrue(details.getNote().endsWith("..."));
        assertEquals(300, details.getScriptPath().length());
        assertTrue(details.getScriptPath().endsWith("..."));
        assertEquals(500, details.getScriptPreview().length());
        assertTrue(details.getScriptPreview().endsWith("..."));
        assertEquals(Integer.valueOf(2000), details.getScriptLength());
        assertEquals(Boolean.TRUE, details.getScriptTruncated());
        assertEquals(12, details.getParameters().size());
        assertEquals(Boolean.TRUE, details.getParametersTruncated());
        for (String val : details.getParameters().values()) {
            assertEquals(200, val.length());
            assertTrue(val.endsWith("..."));
        }

        // Verify scriptLength is measured AFTER redaction and BEFORE truncation
        String secretToken = "ghp_" + "A".repeat(40); // length 44 -> "[REDACTED]" length 10
        String scriptWithSecret = "def t = '" + secretToken + "'; " + "y".repeat(600);
        String expectedAfterRedaction = "def t = '[REDACTED]'; " + "y".repeat(600);
        OtherRuleDetails redactedScript = RuleDescriptorSupport.extractOtherDetails(
                Map.of("class.name", "c", "FIELD_SCRIPT", scriptWithSecret), new RuleDescriptorSupport.Budget());
        assertNotNull(redactedScript);
        assertEquals(Boolean.TRUE, redactedScript.getRedacted());
        assertEquals(Integer.valueOf(expectedAfterRedaction.length()), redactedScript.getScriptLength());
        assertEquals(Boolean.TRUE, redactedScript.getScriptTruncated());
        assertEquals(500, redactedScript.getScriptPreview().length());
        assertFalse(redactedScript.getScriptPreview().contains(secretToken));
    }

    @Test
    public void enforcesResponseBudget16000CharsIncludingParameterKeysAndExcludingOmittedMarker() throws Exception {
        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        int totalChars = 0;
        int included = 0;
        int omitted = 0;
        for (int i = 0; i < 40; i++) {
            Map<String, String> args = new LinkedHashMap<>();
            args.put("class.name", "c");
            args.put("FIELD_NOTES", "Note " + i + " " + "n".repeat(190));
            args.put("FIELD_SCRIPT", "s".repeat(490));
            args.put("extraKey" + i, "v".repeat(190));
            OtherRuleDetails d = RuleDescriptorSupport.extractOtherDetails(args, budget);
            assertNotNull(d);
            if (Boolean.TRUE.equals(d.getOmittedDueToBudget())) {
                omitted++;
                JsonNode node = GETTER_BLIND.readTree(GETTER_BLIND.writeValueAsString(d));
                assertEquals("{\"omittedDueToBudget\":true}", node.toString());
            } else {
                included++;
                totalChars += countBudgetChars(d);
            }
        }
        assertTrue("some rules fit in budget", included > 0);
        assertTrue("later rules omitted after budget exhaustion", omitted > 0);
        assertTrue("budget flag set", budget.truncated());
        assertTrue("total chars <= 16000, was " + totalChars, totalChars <= 16_000);
    }

    static int countBudgetChars(OtherRuleDetails d) {
        if (d == null || Boolean.TRUE.equals(d.getOmittedDueToBudget())) return 0;
        int sum = 0;
        if (d.getNote() != null) sum += d.getNote().length();
        if (d.getScriptPath() != null) sum += d.getScriptPath().length();
        if (d.getScriptPreview() != null) sum += d.getScriptPreview().length();
        if (d.getParameters() != null) {
            for (Map.Entry<String, String> e : d.getParameters().entrySet()) {
                sum += e.getKey().length() + e.getValue().length();
            }
        }
        return sum;
    }
}
