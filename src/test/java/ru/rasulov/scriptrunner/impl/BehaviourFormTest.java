package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.component.ComponentAccessor;
import com.atlassian.jira.issue.Issue;
import com.atlassian.jira.issue.IssueManager;
import com.atlassian.jira.issue.context.IssueContext;
import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.opensymphony.workflow.loader.ActionDescriptor;
import groovy.lang.Binding;
import groovy.lang.GroovyShell;
import groovy.lang.Script;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.junit.Test;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourEditState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.FieldState;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;

/**
 * Executes the actual installed generated Groovy scripts (initialiser + server-side field validators)
 * on local ScriptRunner FieldBehaviours-compatible bindings (AC-8, AC-9).
 */
public class BehaviourFormTest {

    @Test
    public void riceRequiresFiveFieldsFromEachOfFourInputsAndReleasesAfterLastClear() throws Exception {
        String[] inputs = {"customfield_10998", CF_CONTRACT_TYPE, CF_APPROVAL_NOTE, CF_TRIGGER_2};
        String[] targets = {inputs[0], inputs[1], inputs[2], inputs[3], CF_NDA_TERM};
        String conditions = java.util.Arrays.stream(inputs)
                .map(id -> "{\"kind\":\"FIELD\",\"field\":\"" + id + "\",\"operator\":\"IS_NOT_EMPTY\"}")
                .collect(java.util.stream.Collectors.joining(","));
        String rules = java.util.Arrays.stream(targets).map(id -> """
                {"form":"CREATE","target":"%s","when":[{"kind":"ANY","conditions":[%s]}],
                 "then":{"required":true},"otherwise":{"required":false}}
                """.formatted(id, conditions)).collect(java.util.stream.Collectors.joining(","));
        String request = """
                {"dryRun":true,"create":{"name":"RICE"},"mappings":[{"project":"NDA","issueType":"1"}],"rules":[%s]}
                """.formatted(rules);
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture();
             FormRuntime runtime = new FormRuntime(10L, "1", null, null)) {
            JsonNode created = f.applyViaOperation(f.preview(request).path("planId").asText());
            BehaviourEditState installed = f.sr.configurations.get(created.at("/result/id").asText());
            for (String id : targets) runtime.addField(id, null);
            runtime.fields.get(CF_NDA_TERM).setFormValue("Explanation alone");
            runtime.run(requireInlineScript(installed.getInit(), "initialiser"), null);
            for (String id : targets) assertFalse(id, runtime.fields.get(id).isRequired());
            Object[] values = {0, "2001", "3001", "2"};
            for (int i = 0; i < inputs.length; i++) {
                String trigger = inputs[i];
                String script = requireFieldScript(installed, trigger);
                runtime.fields.get(trigger).setFormValue(values[i]);
                runtime.run(script, trigger);
                for (String id : targets) assertTrue(trigger + " -> " + id, runtime.fields.get(id).isRequired());
                runtime.fields.get(trigger).setFormValue(null);
                runtime.run(script, trigger);
                for (String id : targets) assertFalse(trigger + " -> " + id, runtime.fields.get(id).isRequired());
            }
        }
    }

    @Test
    public void groupedPresenceInstallsEveryTriggerAndRecomputesOnCreateAndEdit() throws Exception {
        String reach = "customfield_10998";
        String rule = """
                {"form":"%s","target":"description","when":[{"kind":"ALL","conditions":[
                    {"kind":"FIELD","field":"summary","operator":"IS_EMPTY"},
                    {"kind":"ANY","conditions":[
                        {"kind":"FIELD","field":"%s","operator":"IS_NOT_EMPTY"},
                        {"kind":"FIELD","field":"%s","operator":"IS_NOT_EMPTY"}]}]}],
                 "then":{"required":true},"otherwise":{"required":false}}
                """;
        String request = """
                {"dryRun":true,"create":{"name":"Grouped presence"},"mappings":[{"project":"NDA","issueType":"1"}],
                 "rules":[%s,%s]}
                """.formatted(rule.formatted("CREATE", reach, CF_CONTRACT_TYPE), rule.formatted("EDIT", reach, CF_CONTRACT_TYPE));
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            JsonNode preview = f.preview(request);
            assertEquals(3, preview.at("/scope/triggerFields").size());
            assertEquals(2, preview.at("/after/templateVersion").asInt());
            JsonNode created = f.applyViaOperation(preview.path("planId").asText());
            assertEquals("CREATED", created.at("/result/status").asText());
            BehaviourEditState installed = f.sr.configurations.get(created.at("/result/id").asText());
            assertTrue(requireInlineScript(installed.getInit(), "initialiser").startsWith("// control-behaviour:v2:"));
            assertTrue(requireFieldScript(installed, reach).startsWith("// control-behaviour:v2:field:"));
            assertEquals("UNCHANGED", f.preview(request).path("status").asText());
            for (String status : new String[]{null, STATUS_DRAFT}) {
                try (FormRuntime runtime = new FormRuntime(10L, "1", status, null)) {
                    FakeFormField target = runtime.addField("description", "");
                    FakeFormField number = runtime.addField(reach, status == null ? null : 0);
                    FakeFormField select = runtime.addField(CF_CONTRACT_TYPE, "-1");
                    FakeFormField text = runtime.addField("summary", "  ");
                    runtime.run(requireInlineScript(installed.getInit(), "initialiser"), null);
                    assertEquals(status != null, target.isRequired());
                    number.setFormValue("0");
                    runtime.run(requireFieldScript(installed, reach), reach);
                    assertTrue(target.isRequired());
                    number.setFormValue(null);
                    runtime.run(requireFieldScript(installed, reach), reach);
                    assertFalse(target.isRequired());
                    select.setFormValue("2001");
                    runtime.run(requireFieldScript(installed, CF_CONTRACT_TYPE), CF_CONTRACT_TYPE);
                    assertTrue(target.isRequired());
                    text.setFormValue("-1");
                    runtime.run(requireFieldScript(installed, "summary"), "summary");
                    assertFalse(target.isRequired());
                    text.setFormValue("");
                    select.setFormValue(java.util.List.of());
                    runtime.run(requireFieldScript(installed, CF_CONTRACT_TYPE), CF_CONTRACT_TYPE);
                    assertFalse(target.isRequired());
                }
            }
        }
    }

    @Test
    public void ac8_createLifecycleNdaTogglePreservesValueAndDefaultOnlyFillsEmpty() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String literalWithInterpolation = "Auto: ${1+1} $x 'quoted'\nline2";
            String createReq = "{"
                    + "\"dryRun\":true,"
                    + "\"create\":{\"name\":\"Create NDA Lifecycle\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"rules\":["
                    + "  {"
                    + "    \"form\":\"CREATE\","
                    + "    \"target\":\"" + CF_NDA_TERM + "\","
                    + "    \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_CONTRACT_TYPE + "\",\"equals\":\"2001\"}],"
                    + "    \"then\":{\"visible\":true,\"required\":true,\"default\":\"12 months\"},"
                    + "    \"otherwise\":{\"visible\":false,\"required\":false,\"default\":null}"
                    + "  },"
                    + "  {"
                    + "    \"form\":\"CREATE\","
                    + "    \"target\":\"summary\","
                    + "    \"when\":[{\"kind\":\"FIELD\",\"field\":\"" + CF_TRIGGER_2 + "\",\"equals\":\"YES\"}],"
                    + "    \"then\":{\"readOnly\":false,\"default\":" + BehaviourFixture.JSON.writeValueAsString(literalWithInterpolation) + "},"
                    + "    \"otherwise\":{\"readOnly\":true,\"default\":null}"
                    + "  }"
                    + "]"
                    + "}";

            JsonNode created = f.applyViaOperation(f.preview(createReq).path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            BehaviourEditState installed = f.sr.configurations.get(created.path("result").path("id").asText());
            assertNotNull("Installed behaviour must exist in SR store", installed);
            String initScript = requireInlineScript(installed.getInit(), "initialiser");
            String contractTypeScript = requireFieldScript(installed, CF_CONTRACT_TYPE);
            String trigger2Script = requireFieldScript(installed, CF_TRIGGER_2);
            assertTrue(initScript.startsWith("// control-behaviour:v1:"));
            assertTrue(contractTypeScript.startsWith("// control-behaviour:v1:field:"));

            try (FormRuntime runtime = new FormRuntime(10L, "1", null, null)) {
                FakeFormField contractType = runtime.addField(CF_CONTRACT_TYPE, "");
                FakeFormField ndaTerm = runtime.addField(CF_NDA_TERM, "");
                FakeFormField trigger2 = runtime.addField(CF_TRIGGER_2, "");
                FakeFormField summary = runtime.addField("summary", "");

                // 1. Empty Create open: empty present field != NDA -> hidden, not required, no default
                runtime.run(initScript, null);
                assertTrue("NDA Term must be hidden on empty Contract Type", ndaTerm.isHidden());
                assertFalse("NDA Term must not be required on empty Contract Type", ndaTerm.isRequired());
                assertEquals("", ndaTerm.getFormValue());

                // 2. Select NDA (2001) -> visible, required, default fills empty field
                contractType.setFormValue("2001");
                runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
                assertFalse("NDA Term must become visible for NDA", ndaTerm.isHidden());
                assertTrue("NDA Term must become required for NDA", ndaTerm.isRequired());
                assertEquals("12 months", ndaTerm.getFormValue());

                // 3. User enters custom value, switches NDA -> MSA (2002) -> hidden, not required, value preserved!
                ndaTerm.setFormValue("36 months");
                contractType.setFormValue("2002");
                runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
                assertTrue("NDA Term must hide for MSA", ndaTerm.isHidden());
                assertFalse("NDA Term must become optional for MSA", ndaTerm.isRequired());
                assertEquals("Hiding must never clear user-entered value", "36 months", ndaTerm.getFormValue());

                // 4. Switch MSA -> NDA (2001) -> visible, required, entered value NOT overwritten by default
                contractType.setFormValue("2001");
                runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
                assertFalse(ndaTerm.isHidden());
                assertTrue(ndaTerm.isRequired());
                assertEquals("Default must not overwrite existing user value", "36 months", ndaTerm.getFormValue());

                // 5. "0" and "false" are NOT empty -> default must NOT overwrite them
                ndaTerm.setFormValue("0");
                runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
                assertEquals("0", ndaTerm.getFormValue());

                ndaTerm.setFormValue("false");
                runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
                assertEquals("false", ndaTerm.getFormValue());

                // 6. Second controlling field sets literal with quotes, newline, and ${1+1} WITHOUT interpolation
                trigger2.setFormValue("YES");
                runtime.run(trigger2Script, CF_TRIGGER_2);
                assertFalse(summary.isReadOnly());
                assertEquals("Literal must not be interpolated by Groovy", literalWithInterpolation, summary.getFormValue());

                // Repeat run does not overwrite edited summary
                summary.setFormValue("User edited");
                runtime.run(trigger2Script, CF_TRIGGER_2);
                assertEquals("User edited", summary.getFormValue());

                // 7. Missing controlling field on screen -> no NPE, does NOT treat as false to overwrite target
                runtime.removeField(CF_CONTRACT_TYPE);
                ndaTerm.setHidden(false);
                ndaTerm.setRequired(true);
                runtime.run(initScript, null);
                assertFalse("Missing controlling field must not apply otherwise branch", ndaTerm.isHidden());
                assertTrue("Missing controlling field must not clear target state", ndaTerm.isRequired());

                verifyNoInteractions(runtime.issueManager);
            }
        }
    }

    @Test
    public void ac9_editStatusAndRoleMatrixAndProjectIssueTypeTransitionIsolation() throws Exception {
        try (BehaviourConfigurationFixture f = new BehaviourConfigurationFixture()) {
            String editReq = "{"
                    + "\"dryRun\":true,"
                    + "\"create\":{\"name\":\"Edit Approval Lock\"},"
                    + "\"mappings\":[{\"project\":\"NDA\",\"issueType\":\"1\"}],"
                    + "\"rules\":["
                    + "  {"
                    + "    \"form\":\"EDIT\","
                    + "    \"target\":\"" + CF_AMOUNT + "\","
                    + "    \"when\":[{\"kind\":\"STATUS\",\"id\":\"" + STATUS_APPROVED + "\"}],"
                    + "    \"then\":{\"readOnly\":true},"
                    + "    \"otherwise\":{\"readOnly\":false}"
                    + "  },"
                    + "  {"
                    + "    \"form\":\"EDIT\","
                    + "    \"target\":\"description\","
                    + "    \"when\":[{\"kind\":\"ROLE\",\"id\":\"" + ROLE_LEGAL + "\"}],"
                    + "    \"then\":{\"readOnly\":false},"
                    + "    \"otherwise\":{\"readOnly\":true}"
                    + "  }"
                    + "]"
                    + "}";

            JsonNode created = f.applyViaOperation(f.preview(editReq).path("planId").asText());
            assertEquals("CREATED", created.path("result").path("status").asText());
            BehaviourEditState installed = f.sr.configurations.get(created.path("result").path("id").asText());
            assertNotNull(installed);
            String initScript = requireInlineScript(installed.getInit(), "initialiser");

            // 1. Edit NDA:1, status Approved (200), Legal user in NDA -> amount readOnly, description editable
            try (FormRuntime r = new FormRuntime(10L, "1", STATUS_APPROVED, null)) {
                r.setUserRoles("alice", Set.of("10:" + ROLE_LEGAL));
                FakeFormField amount = r.addField(CF_AMOUNT, "50000");
                FakeFormField desc = r.addField("description", "Contract");
                r.run(initScript, null);
                assertTrue("Approved must lock amount for Legal", amount.isReadOnly());
                assertFalse("Legal role in NDA can edit description", desc.isReadOnly());
                verifyNoInteractions(r.issueManager);
            }

            // 2. Edit NDA:1, status Approved (200), user who is Legal ONLY in OPS (20), NOT NDA (10)
            //    -> amount still readOnly (both roles!), description readOnly (project-scoped role!)
            try (FormRuntime r = new FormRuntime(10L, "1", STATUS_APPROVED, null)) {
                r.setUserRoles("bob", Set.of("20:" + ROLE_LEGAL, "10:" + ROLE_FINANCE));
                FakeFormField amount = r.addField(CF_AMOUNT, "50000");
                FakeFormField desc = r.addField("description", "Contract");
                r.run(initScript, null);
                assertTrue("Approved must lock amount for non-Legal too", amount.isReadOnly());
                assertTrue("Legal membership in OPS must not grant NDA role", desc.isReadOnly());
                verifyNoInteractions(r.issueManager);
            }

            // 3. Edit NDA:1, status Draft (100) -> amount editability restored for both users
            for (String user : new String[]{"alice", "bob"}) {
                try (FormRuntime r = new FormRuntime(10L, "1", STATUS_DRAFT, null)) {
                    r.setUserRoles(user, "alice".equals(user) ? Set.of("10:" + ROLE_LEGAL) : Set.of("10:" + ROLE_FINANCE));
                    FakeFormField amount = r.addField(CF_AMOUNT, "50000");
                    amount.setReadOnly(true);
                    r.addField("description", "Contract");
                    r.run(initScript, null);
                    assertFalse("Draft status must restore amount editability for " + user, amount.isReadOnly());
                }
            }

            // 4. Isolation: other project (OPS:1), other issueType (NDA:2), Create (underlyingIssue==null), Transition (action!=null)
            record UntouchedCase(String label, long projectId, String issueTypeId, String statusId, String actionName) { }
            for (UntouchedCase c : new UntouchedCase[]{
                    new UntouchedCase("other project", 20L, "1", STATUS_APPROVED, null),
                    new UntouchedCase("other issueType", 10L, "2", STATUS_APPROVED, null),
                    new UntouchedCase("Create form", 10L, "1", null, null),
                    new UntouchedCase("Transition screen", 10L, "1", STATUS_APPROVED, "Approve")
            }) {
                try (FormRuntime r = new FormRuntime(c.projectId, c.issueTypeId, c.statusId, c.actionName)) {
                    r.setUserRoles("bob", Set.of());
                    FakeFormField amount = r.addField(CF_AMOUNT, "50000");
                    FakeFormField desc = r.addField("description", "Contract");
                    r.run(initScript, null);
                    assertFalse(c.label + " must not touch amount.readOnly", amount.isReadOnly());
                    assertFalse(c.label + " must not touch description.readOnly", desc.isReadOnly());
                    verifyNoInteractions(r.issueManager);
                }
            }
        }
    }

    private static String requireInlineScript(BehaviourFixture.ServerValidationField handler, String label) {
        assertNotNull("Expected " + label + " handler", handler);
        assertNotNull("Expected " + label + " validatorScript", handler.getValidatorScript());
        String script = handler.getValidatorScript().getScript();
        assertNotNull("Expected inline script for " + label, script);
        assertFalse("Expected non-blank script for " + label, script.isBlank());
        return script;
    }

    private static String requireFieldScript(BehaviourEditState state, String fieldId) {
        assertNotNull(state.getFields());
        for (FieldState fs : state.getFields()) {
            if (fieldId.equals(fs.getId())) {
                return requireInlineScript(fs, "field " + fieldId);
            }
        }
        fail("Expected server-side script on controlling field " + fieldId);
        return null;
    }

    /** ScriptRunner FormField-compatible local harness. */
    public static final class FakeFormField {
        private final String fieldId;
        private Object formValue;
        private boolean hidden;
        private boolean required;
        private boolean readOnly;

        FakeFormField(String fieldId, Object initialValue) {
            this.fieldId = fieldId;
            this.formValue = initialValue;
        }

        public String getFieldId() { return fieldId; }
        public Object getFormValue() { return formValue; }
        public Object getValue() { return formValue; }
        public FakeFormField setFormValue(Object value) { this.formValue = value; return this; }
        public boolean isHidden() { return hidden; }
        public FakeFormField setHidden(boolean hidden) { this.hidden = hidden; return this; }
        public boolean isRequired() { return required; }
        public FakeFormField setRequired(boolean required) { this.required = required; return this; }
        public boolean isReadOnly() { return readOnly; }
        public FakeFormField setReadOnly(boolean readOnly) { this.readOnly = readOnly; return this; }
    }

    /** Base Script class exposing ScriptRunner FieldBehaviours methods to GroovyShell. */
    public abstract static class FakeFieldBehavioursScript extends Script {
        public FakeFormField getFieldById(String id) {
            return runtime().fields.get(id);
        }

        public Issue getUnderlyingIssue() {
            return runtime().underlyingIssue;
        }

        public IssueContext getIssueContext() {
            return runtime().issueContext;
        }

        public ActionDescriptor getAction() {
            return runtime().actionDescriptor;
        }

        public String getActionName() {
            return runtime().actionName;
        }

        public String getFieldChanged() {
            return runtime().fieldChanged;
        }

        private FormRuntime runtime() {
            return (FormRuntime) getBinding().getVariable("__runtime");
        }
    }

    /** Local Groovy execution runtime with mocked Jira ComponentAccessor services. */
    static final class FormRuntime implements AutoCloseable {
        final Map<String, FakeFormField> fields = new LinkedHashMap<>();
        final Issue underlyingIssue;
        final IssueContext issueContext;
        final ActionDescriptor actionDescriptor;
        final String actionName;
        final IssueManager issueManager = mock(IssueManager.class);
        final ProjectRoleManager roleManager = mock(ProjectRoleManager.class);
        final JiraAuthenticationContext authContext = mock(JiraAuthenticationContext.class);
        final ComponentAccessor.Worker previousWorker;
        String fieldChanged;
        private ApplicationUser currentUser;
        private Set<String> memberships = Set.of();

        FormRuntime(long projectId, String issueTypeId, String statusId, String actionName) {
            Project project = mock(Project.class);
            when(project.getId()).thenReturn(projectId);
            when(project.getKey()).thenReturn(projectId == 10L ? "NDA" : projectId == 20L ? "OPS" : "OTHER");

            IssueType issueType = mock(IssueType.class);
            when(issueType.getId()).thenReturn(issueTypeId);

            this.issueContext = mock(IssueContext.class);
            when(issueContext.getProjectId()).thenReturn(projectId);
            when(issueContext.getProjectObject()).thenReturn(project);
            when(issueContext.getIssueTypeId()).thenReturn(issueTypeId);
            when(issueContext.getIssueTypeObject()).thenReturn(issueType);
            when(issueContext.getIssueType()).thenReturn(issueType);

            if (statusId != null) {
                Status status = mock(Status.class);
                when(status.getId()).thenReturn(statusId);
                Issue issue = mock(Issue.class);
                when(issue.getStatusId()).thenReturn(statusId);
                when(issue.getStatus()).thenReturn(status);
                when(issue.getProjectId()).thenReturn(projectId);
                when(issue.getProjectObject()).thenReturn(project);
                when(issue.getIssueTypeId()).thenReturn(issueTypeId);
                this.underlyingIssue = issue;
            } else {
                this.underlyingIssue = null;
            }

            this.actionName = actionName;
            if (actionName != null) {
                ActionDescriptor ad = mock(ActionDescriptor.class);
                when(ad.getName()).thenReturn(actionName);
                this.actionDescriptor = ad;
            } else {
                this.actionDescriptor = null;
            }

            ProjectRole legal = mock(ProjectRole.class);
            when(legal.getId()).thenReturn(Long.valueOf(ROLE_LEGAL));
            ProjectRole finance = mock(ProjectRole.class);
            when(finance.getId()).thenReturn(Long.valueOf(ROLE_FINANCE));
            when(roleManager.getProjectRole(Long.valueOf(ROLE_LEGAL))).thenReturn(legal);
            when(roleManager.getProjectRole(Long.valueOf(ROLE_FINANCE))).thenReturn(finance);
            when(roleManager.isUserInProjectRole(any(), any(), any())).thenAnswer(inv -> {
                ApplicationUser user = inv.getArgument(0);
                ProjectRole role = inv.getArgument(1);
                Project proj = inv.getArgument(2);
                if (user == null || role == null || proj == null || currentUser == null) return false;
                if (!currentUser.getKey().equals(user.getKey())) return false;
                return memberships.contains(proj.getId() + ":" + role.getId());
            });
            when(authContext.getLoggedInUser()).thenAnswer(inv -> currentUser);

            setUserRoles("alice", Set.of("10:" + ROLE_LEGAL));

            ComponentAccessor.Worker worker = new ComponentAccessor.Worker() {
                @Override public <T> Optional<T> getComponentSafely(Class<T> type) { return Optional.ofNullable(getComponent(type)); }
                @Override public <T> T getComponent(Class<T> type) {
                    if (type == ProjectRoleManager.class) return type.cast(roleManager);
                    if (type == JiraAuthenticationContext.class) return type.cast(authContext);
                    if (type == IssueManager.class) return type.cast(issueManager);
                    return null;
                }
                @Override public <T> T getComponentOfType(Class<T> type) { return getComponent(type); }
                @Override public <T> T getOSGiComponentInstanceOfType(Class<T> type) { return getComponent(type); }
                @Override public <T> Optional<T> getOSGiComponentInstanceOfTypeSafely(Class<T> type) { return getComponentSafely(type); }
            };
            this.previousWorker = ComponentAccessor.initialiseWorker(worker);
        }

        void setUserRoles(String userKey, Set<String> projectColonRoleIds) {
            ApplicationUser user = mock(ApplicationUser.class);
            when(user.getKey()).thenReturn(userKey);
            when(user.getUsername()).thenReturn(userKey);
            when(user.getName()).thenReturn(userKey);
            this.currentUser = user;
            this.memberships = projectColonRoleIds;
        }

        FakeFormField addField(String id, Object value) {
            FakeFormField ff = new FakeFormField(id, value);
            fields.put(id, ff);
            return ff;
        }

        void removeField(String id) {
            fields.remove(id);
        }

        void run(String groovySource, String changedFieldId) {
            this.fieldChanged = changedFieldId;
            CompilerConfiguration cfg = new CompilerConfiguration();
            cfg.setScriptBaseClass(FakeFieldBehavioursScript.class.getName());
            Binding binding = new Binding();
            binding.setVariable("__runtime", this);
            binding.setVariable("underlyingIssue", underlyingIssue);
            GroovyShell shell = new GroovyShell(FormRuntime.class.getClassLoader(), binding, cfg);
            shell.evaluate(groovySource);
        }

        @Override
        public void close() {
            ComponentAccessor.initialiseWorker(previousWorker);
        }
    }
}
