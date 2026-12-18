package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.user.ApplicationUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.Existing;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.api.dto.edit.WorkflowChange;
import ru.rasulov.workflow.api.dto.edit.WorkflowView;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.edit.EditFixtures.*;

/** Behavioral tests for GH-59 AC-2, AC-3, AC-4 through the real planner, writer and preview executor. */
public class StepPropertyConfigureTest {

    private static final String WF = "Contracts";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ConfigureWorkflowRequest req(WorkflowConfigurationFixture f, String version, WorkflowChange... changes) {
        return new ConfigureWorkflowRequest(true, null,
                new Existing(WF, version, f.revision(WF), Arrays.asList(changes)), null, null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void inactivePreviewApplyRereadAndUnchangedRepeat() throws Exception {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            WorkflowDescriptor initial = workflow();
            DescriptorFacts.meta(DescriptorFacts.step(initial, 1)).put("acme.keep", "stay");
            f.putWorkflow(WF, initial, false);
            f.status("3", "In Progress", "IN_PROGRESS");
            f.status("5", "Resolved", "DONE");
            f.status("6", "Closed", "DONE");

            ConfigureWorkflowResponse preview = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "acme.empty", ""),
                    removeStepProperty(1, "1", "jira.issue.editable")));
            assertEquals("WOULD_CHANGE", preview.getStatus());
            assertEquals("ACTIVE", preview.getTargetVersion());
            assertNotNull(preview.getPlanId());

            ConfigureWorkflowResponse applied = f.apply(preview);
            assertEquals("UPDATED_INACTIVE", applied.getStatus());

            WorkflowDescriptor stored = f.main.get(WF);
            assertEquals("stay", DescriptorFacts.meta(DescriptorFacts.step(stored, 1)).get("acme.keep"));
            assertFalse(DescriptorFacts.meta(DescriptorFacts.step(stored, 1)).containsKey("jira.issue.editable"));
            assertTrue(DescriptorFacts.meta(DescriptorFacts.step(stored, 2)).containsKey("acme.empty"));
            assertEquals("", DescriptorFacts.meta(DescriptorFacts.step(stored, 2)).get("acme.empty"));

            // Repeating target state -> UNCHANGED without planId
            ConfigureWorkflowResponse repeatAdd = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "acme.empty", "")));
            assertEquals("UNCHANGED", repeatAdd.getStatus());
            assertNull(repeatAdd.getPlanId());

            ConfigureWorkflowResponse repeatUpdate = f.preview(req(f, "ACTIVE",
                    updateStepProperty(2, "3", "acme.empty", "")));
            assertEquals("UNCHANGED", repeatUpdate.getStatus());
            assertNull(repeatUpdate.getPlanId());

            // Non-textual propertyKey / propertyValue refused at parser boundary
            for (String badJson : Arrays.asList(
                    "{\"dryRun\":true,\"existing\":{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"expectedRevision\":\"r\",\"changes\":[{\"op\":\"ADD_STEP_PROPERTY\",\"stepId\":1,\"statusId\":\"1\",\"propertyKey\":123,\"propertyValue\":\"false\"}]}}",
                    "{\"dryRun\":true,\"existing\":{\"workflow\":\"W\",\"version\":\"ACTIVE\",\"expectedRevision\":\"r\",\"changes\":[{\"op\":\"ADD_STEP_PROPERTY\",\"stepId\":1,\"statusId\":\"1\",\"propertyKey\":\"jira.issue.editable\",\"propertyValue\":false}]}}")) {
                try {
                    ToolArguments.parse(JSON.readTree(badJson), ConfigureWorkflowRequest.class);
                    fail("accepted non-textual property field: " + badJson);
                } catch (InvalidRequestException expected) {
                    assertTrue(expected.getMessage(),
                            expected.getMessage().contains("propertyKey") || expected.getMessage().contains("propertyValue"));
                }
            }
        }
    }

    @Test
    public void permissionValuesResolveGroupRoleUserAndBecomeStaleWhenRemoved() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow(WF, workflow(), false);
            f.status("3", "In Progress", "IN_PROGRESS");

            ApplicationUser alice = mock(ApplicationUser.class);
            when(alice.getUsername()).thenReturn("alice");
            when(alice.getKey()).thenReturn("alice-key");
            when(f.users.getUserByName("alice")).thenReturn(alice);

            // Unknown group / role / user
            ConfigureWorkflowResponse badGroup = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.comment.group", "missing-group")));
            assertEquals("FAILED", badGroup.getStatus());
            assertEquals("UNKNOWN_GROUP", badGroup.getErrorCode());
            assertNull(badGroup.getPlanId());

            ConfigureWorkflowResponse badRole = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.comment.projectrole", "NoSuchRole")));
            assertEquals("FAILED", badRole.getStatus());
            assertEquals("UNKNOWN_ROLE", badRole.getErrorCode());

            ConfigureWorkflowResponse badUser = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.comment.user", "ghost")));
            assertEquals("FAILED", badUser.getStatus());
            assertEquals("UNKNOWN_USER", badUser.getErrorCode());

            // Role by exact name resolves to role ID; existing user accepted
            ConfigureWorkflowResponse preview = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.comment.projectrole", "Developers"),
                    addStepProperty(2, "3", "jira.permission.assign.user", "alice")));
            assertEquals("WOULD_CHANGE", preview.getStatus());
            assertEquals("UPDATED_INACTIVE", f.apply(preview).getStatus());
            assertEquals("10000", DescriptorFacts.meta(DescriptorFacts.step(f.main.get(WF), 2))
                    .get("jira.permission.comment.projectrole"));
            assertEquals("alice", DescriptorFacts.meta(DescriptorFacts.step(f.main.get(WF), 2))
                    .get("jira.permission.assign.user"));

            // Deleting group between preview and apply -> PREVIEW_STALE without writing
            ConfigureWorkflowResponse groupPreview = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.edit.group", "admins")));
            assertEquals("WOULD_CHANGE", groupPreview.getStatus());
            when(f.groups.getGroup("admins")).thenReturn(null);
            ConfigureWorkflowResponse staleGroup = f.apply(groupPreview);
            assertEquals("FAILED", staleGroup.getStatus());
            assertEquals("PREVIEW_STALE", staleGroup.getErrorCode());
            assertFalse(DescriptorFacts.meta(DescriptorFacts.step(f.main.get(WF), 2))
                    .containsKey("jira.permission.edit.group"));

            // Deleting role between preview and apply -> PREVIEW_STALE without writing
            ConfigureWorkflowResponse rolePreview = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.edit.projectrole", "Developers")));
            assertEquals("WOULD_CHANGE", rolePreview.getStatus());
            when(f.roles.getProjectRoles()).thenReturn(List.of());
            when(f.roles.getProjectRole(10000L)).thenReturn(null);
            ConfigureWorkflowResponse staleRole = f.apply(rolePreview);
            assertEquals("FAILED", staleRole.getStatus());
            assertEquals("PREVIEW_STALE", staleRole.getErrorCode());
            assertFalse(DescriptorFacts.meta(DescriptorFacts.step(f.main.get(WF), 2))
                    .containsKey("jira.permission.edit.projectrole"));

            // Ambiguous role name -> AMBIGUOUS_ROLE
            ProjectRole r1 = mock(ProjectRole.class);
            when(r1.getId()).thenReturn(20001L);
            when(r1.getName()).thenReturn("Dup");
            ProjectRole r2 = mock(ProjectRole.class);
            when(r2.getId()).thenReturn(20002L);
            when(r2.getName()).thenReturn("Dup");
            when(f.roles.getProjectRoles()).thenReturn(List.of(r1, r2));
            ConfigureWorkflowResponse ambig = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.edit.projectrole", "Dup")));
            assertEquals("FAILED", ambig.getStatus());
            assertEquals("AMBIGUOUS_ROLE", ambig.getErrorCode());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void activeWorkflowPreviewDraftSavedMainUntouchedDraftExistsAndStaleGuards() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow(WF, workflow(), true);
            f.status("3", "In Progress", "IN_PROGRESS");
            TreeSet<Long> schemeIds = new TreeSet<>(List.of(500L));
            TreeMap<String, String> projects = new TreeMap<>();
            projects.put("CNTR", "Contracts Project");
            when(f.inspector.consumers(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(new WorkflowInspector.Consumers(schemeIds, List.of("Contracts Scheme [500]: Task"), projects));

            String activeBefore = DescriptorFacts.definition(f.main.get(WF));

            ConfigureWorkflowResponse preview = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.issue.editable", "false")));
            assertEquals("WOULD_CHANGE", preview.getStatus());
            assertEquals("ACTIVE", preview.getVersion());
            assertEquals("DRAFT", preview.getTargetVersion());
            assertNotNull(preview.getRevision());
            assertNotNull(preview.getPlanId());

            assertTrue(preview.getDiff().toString(), preview.getDiff().stream().anyMatch(
                    d -> d.contains("jira.issue.editable") && d.contains("absent -> 'false'")
                            && d.contains("step 2") && d.contains("status 3")));

            Map<String, Object> propObj = preview.getObjects().stream()
                    .filter(o -> "STEP_PROPERTY".equals(o.get("kind"))).findFirst().orElse(null);
            assertNotNull(preview.getObjects().toString(), propObj);
            assertEquals(2, propObj.get("stepId"));
            assertEquals("3", propObj.get("statusId"));
            assertEquals("jira.issue.editable", propObj.get("key"));
            assertTrue(propObj.containsKey("before"));
            assertNull(propObj.get("before"));
            assertEquals("false", propObj.get("after"));

            WorkflowView.Consumers consumers = (WorkflowView.Consumers) preview.getConsumers();
            assertEquals(1, consumers.getProjectCount());
            assertEquals(List.of("CNTR (Contracts Project)"), consumers.getProjects());
            assertEquals(List.of("Contracts Scheme [500]: Task"), consumers.getSchemes());

            assertTrue(preview.getWarnings().toString(), preview.getWarnings().stream().anyMatch(
                    w -> w.startsWith("EDIT_BLOCKED") && w.contains("permission scheme")
                            && w.contains("publish_workflow_draft")));

            // Apply -> DRAFT_SAVED; main untouched; draft has property
            ConfigureWorkflowResponse saved = f.apply(preview);
            assertEquals("DRAFT_SAVED", saved.getStatus());
            assertEquals(activeBefore, DescriptorFacts.definition(f.main.get(WF)));
            assertEquals("false", DescriptorFacts.meta(DescriptorFacts.step(f.drafts.get(WF), 2))
                    .get("jira.issue.editable"));

            // Reusing planId -> PREVIEW_STALE
            ConfigureWorkflowResponse reused = f.apply(preview);
            assertEquals("FAILED", reused.getStatus());
            assertEquals("PREVIEW_STALE", reused.getErrorCode());

            // Draft already exists + version=ACTIVE -> DRAFT_EXISTS
            ConfigureWorkflowResponse exists = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "acme.x", "1")));
            assertEquals("FAILED", exists.getStatus());
            assertEquals("DRAFT_EXISTS", exists.getErrorCode());

            // Foreign edit of draft between preview and apply -> PREVIEW_STALE, draft keeps foreign edit
            ConfigureWorkflowResponse draftPreview = f.preview(req(f, "DRAFT",
                    addStepProperty(2, "3", "acme.ours", "v1")));
            assertEquals("WOULD_CHANGE", draftPreview.getStatus());
            DescriptorFacts.meta(DescriptorFacts.step(f.drafts.get(WF), 2)).put("acme.foreign", "theirs");
            ConfigureWorkflowResponse staleDraft = f.apply(draftPreview);
            assertEquals("FAILED", staleDraft.getStatus());
            assertEquals("PREVIEW_STALE", staleDraft.getErrorCode());
            assertEquals("theirs", DescriptorFacts.meta(DescriptorFacts.step(f.drafts.get(WF), 2)).get("acme.foreign"));
            assertFalse(DescriptorFacts.meta(DescriptorFacts.step(f.drafts.get(WF), 2)).containsKey("acme.ours"));

            // Foreign edit of active main via mutateWorkflowSource -> PREVIEW_STALE
            ConfigureWorkflowResponse mainPreview = f.preview(req(f, "DRAFT",
                    addStepProperty(2, "3", "acme.after", "v2")));
            assertEquals("WOULD_CHANGE", mainPreview.getStatus());
            f.mutateWorkflowSource(WF, d -> DescriptorFacts.meta(DescriptorFacts.step(d, 2)).put("acme.main", "changed"));
            ConfigureWorkflowResponse staleMain = f.apply(mainPreview);
            assertEquals("FAILED", staleMain.getStatus());
            assertEquals("PREVIEW_STALE", staleMain.getErrorCode());
        }
    }

    @Test
    public void warningCodesCoverEditUnblockedAndAllPermissionMutations() {
        try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
            f.putWorkflow(WF, workflow(), true);
            f.status("3", "In Progress", "IN_PROGRESS");

            // REMOVE jira.issue.editable=false -> EDIT_UNBLOCKED
            ConfigureWorkflowResponse removeLock = f.preview(req(f, "ACTIVE",
                    removeStepProperty(1, "1", "jira.issue.editable")));
            assertEquals("WOULD_CHANGE", removeLock.getStatus());
            assertTrue(removeLock.getWarnings().toString(), removeLock.getWarnings().stream().anyMatch(
                    w -> w.startsWith("EDIT_UNBLOCKED") && w.contains("permission scheme")
                            && w.contains("publish_workflow_draft")));

            // UPDATE jira.issue.editable false -> true -> EDIT_UNBLOCKED
            ConfigureWorkflowResponse flipLock = f.preview(req(f, "ACTIVE",
                    updateStepProperty(1, "1", "jira.issue.editable", "true")));
            assertTrue(flipLock.getWarnings().toString(), flipLock.getWarnings().stream().anyMatch(
                    w -> w.startsWith("EDIT_UNBLOCKED")));

            // ADD jira.permission.* -> PERMISSION_RESTRICTED
            ConfigureWorkflowResponse addPerm = f.preview(req(f, "ACTIVE",
                    addStepProperty(2, "3", "jira.permission.comment.projectrole", "Developers")));
            assertTrue(addPerm.getWarnings().toString(), addPerm.getWarnings().stream().anyMatch(
                    w -> w.startsWith("PERMISSION_RESTRICTED") && w.contains("permission scheme")
                            && w.contains("publish_workflow_draft")));
            assertEquals("DRAFT_SAVED", f.apply(addPerm).getStatus());

            // UPDATE jira.permission.* -> PERMISSION_CHANGED
            ProjectRole role2 = mock(ProjectRole.class);
            when(role2.getId()).thenReturn(10001L);
            when(role2.getName()).thenReturn("QA");
            when(f.roles.getProjectRole(10001L)).thenReturn(role2);
            ConfigureWorkflowResponse updatePerm = f.preview(req(f, "DRAFT",
                    updateStepProperty(2, "3", "jira.permission.comment.projectrole", "10001")));
            assertTrue(updatePerm.getWarnings().toString(), updatePerm.getWarnings().stream().anyMatch(
                    w -> w.startsWith("PERMISSION_CHANGED") && w.contains("permission scheme")
                            && w.contains("publish_workflow_draft")));
            assertEquals("DRAFT_SAVED", f.apply(updatePerm).getStatus());

            // REMOVE jira.permission.* -> PERMISSION_RELAXED
            ConfigureWorkflowResponse removePerm = f.preview(req(f, "DRAFT",
                    removeStepProperty(2, "3", "jira.permission.comment.projectrole")));
            assertTrue(removePerm.getWarnings().toString(), removePerm.getWarnings().stream().anyMatch(
                    w -> w.startsWith("PERMISSION_RELAXED") && w.contains("permission scheme")
                            && w.contains("publish_workflow_draft")));
        }
    }
}
