package ru.rasulov.screens.impl.layout;

import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.workflow.AssignableWorkflowScheme;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.jira.workflow.WorkflowSchemeManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opensymphony.workflow.loader.ActionDescriptor;
import org.junit.Test;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.screens.api.dto.layout.LayoutWarning;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage.Item;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage.Reason;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage.Status;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class ScreenWorkflowUsageReaderTest {
    private final WorkflowManager workflows = mock(WorkflowManager.class);
    private final WorkflowSchemeManager schemes = mock(WorkflowSchemeManager.class);
    private final ProjectManager projects = mock(ProjectManager.class);
    private final List<JiraWorkflow> all = new ArrayList<>();
    private final Map<String, JiraWorkflow> live = new HashMap<>();
    private final Map<JiraWorkflow, List<GenericValue>> stored = new HashMap<>();
    private long nextScheme = 1;

    public ScreenWorkflowUsageReaderTest() {
        when(workflows.getWorkflowsIncludingDrafts()).thenAnswer(call -> new ArrayList<>(all));
        when(workflows.getWorkflow(anyString())).thenAnswer(call -> live.get(call.<String>getArgument(0)));
        AssignableWorkflowScheme none = mock(AssignableWorkflowScheme.class);
        when(none.getActualDefaultWorkflow()).thenReturn("unrelated");
        when(none.getMappings()).thenReturn(Collections.emptyMap());
        when(schemes.getDefaultWorkflowScheme()).thenReturn(none);
    }

    private ScreenWorkflowUsageReader reader() { return new ScreenWorkflowUsageReader(workflows, schemes, projects); }

    private static ActionDescriptor action(int id, String name, Object screen) {
        ActionDescriptor action = mock(ActionDescriptor.class);
        when(action.getId()).thenReturn(id);
        when(action.getName()).thenReturn(name);
        when(action.getMetaAttributes()).thenReturn(screen == null ? null : Map.of("jira.fieldscreen.id", screen));
        return action;
    }

    private JiraWorkflow workflow(String name, boolean draft, boolean active, ActionDescriptor... actions) throws Exception {
        JiraWorkflow workflow = mock(JiraWorkflow.class);
        when(workflow.getName()).thenReturn(name);
        when(workflow.isDraftWorkflow()).thenReturn(draft);
        when(workflow.isActive()).thenReturn(active);
        when(workflow.getAllActions()).thenReturn(Arrays.asList(actions));
        all.add(workflow);
        if (!draft) live.put(name, workflow);
        return workflow;
    }

    private static Project project(long id, String key, boolean archived) {
        Project project = mock(Project.class);
        when(project.getId()).thenReturn(id);
        when(project.getKey()).thenReturn(key);
        when(project.getName()).thenReturn("Project " + key);
        when(project.isArchived()).thenReturn(archived);
        return project;
    }

    /** Assigns the live workflow to a stored scheme used by the given projects. */
    private void schemeUsedBy(JiraWorkflow workflow, Project... used) {
        long id = nextScheme++;
        GenericValue value = mock(GenericValue.class);
        when(value.getLong("id")).thenReturn(id);
        AssignableWorkflowScheme scheme = mock(AssignableWorkflowScheme.class);
        List<GenericValue> existing = stored.computeIfAbsent(workflow, w -> new ArrayList<>());
        existing.add(value);
        when(schemes.getSchemesForWorkflow(workflow)).thenReturn(existing);
        when(schemes.getWorkflowSchemeObj(id)).thenReturn(scheme);
        when(schemes.getProjectsUsing(scheme)).thenReturn(Arrays.asList(used));
    }

    private WorkflowUsage read(long screen) { return reader().read(Set.of(screen)).get(screen); }

    private static List<String> names(WorkflowUsage usage) {
        return usage.getWorkflowItems().stream().map(i -> i.getName() + (i.isDraft() ? "*" : "")).collect(Collectors.toList());
    }

    @Test
    public void countsActiveInactiveAndDraftWorkflowsWithTheirProjects() throws Exception {
        JiraWorkflow a = workflow("Alpha", false, true, action(1, "Done", "100"), action(2, "Close", 100L), action(9, "Other", "200"));
        workflow("Alpha", true, true, action(1, "Done", "100"));
        workflow("beta", false, false, action(3, "Review", "100"));
        schemeUsedBy(a, project(1, "BBB", false), project(2, "AAA", false));

        WorkflowUsage usage = read(100);

        assertEquals(Status.USED, usage.getStatus());
        assertEquals(3, usage.getWorkflows());
        assertEquals(4, usage.getTransitions());
        assertEquals(Arrays.asList("Alpha", "Alpha*", "beta"), names(usage));
        Item first = usage.getWorkflowItems().get(0);
        assertTrue(first.isActive());
        assertEquals(2, first.getTransitionCount());
        assertEquals(Arrays.asList(1, 2), first.getTransitions().stream().map(t -> t.getId()).collect(Collectors.toList()));
        assertEquals("Done", first.getTransitions().get(0).getName());
        assertFalse(usage.getWorkflowItems().get(2).isActive());
        assertEquals(2, usage.getProjects());
        assertEquals(Arrays.asList("AAA", "BBB"), usage.getProjectNames().stream().map(p -> p.getKey()).collect(Collectors.toList()));
        assertFalse(usage.isTruncated());
        assertNull(usage.getReason());
        assertEquals(1, read(200).getWorkflows());
        assertEquals(1, read(200).getTransitions());
    }

    @Test
    public void oneTraversalServesAllScreensAndReadsSchemesOncePerName() throws Exception {
        JiraWorkflow a = workflow("Alpha", false, true, action(1, "t", "1"), action(2, "t", "2"));
        workflow("Alpha", true, true, action(1, "t", "1"));
        schemeUsedBy(a, project(1, "AAA", false));

        Map<Long, WorkflowUsage> result = reader().read(Set.of(1L, 2L, 3L));

        assertEquals(Status.USED, result.get(1L).getStatus());
        assertEquals(Status.USED, result.get(2L).getStatus());
        assertEquals(Status.NOT_USED, result.get(3L).getStatus());
        verify(workflows, times(1)).getWorkflowsIncludingDrafts();
        verify(schemes, times(1)).getSchemesForWorkflow(a);
    }

    @Test
    public void noTargetScreensMeansNoTraversal() {
        assertTrue(reader().read(Set.of()).isEmpty());
        verifyNoInteractions(workflows, schemes, projects);
    }

    @Test
    public void resultOrderDoesNotDependOnTheOrderJiraReturns() throws Exception {
        workflow("b", false, true, action(1, "t", "1"));
        workflow("A", false, true, action(1, "t", "1"));
        workflow("A", true, true, action(1, "t", "1"));
        workflow("C", false, true, action(1, "t", "1"));
        List<JiraWorkflow> original = new ArrayList<>(all);
        String forward = new ObjectMapper().writeValueAsString(read(1));
        Collections.reverse(all);

        assertEquals(forward, new ObjectMapper().writeValueAsString(read(1)));
        assertEquals(Arrays.asList("A", "A*", "b", "C"), names(read(1)));
        assertEquals(4, original.size());
    }

    @Test
    public void listsAreCappedAtTenWithTruncatedFlagAndExactCounts() throws Exception {
        List<Project> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) many.add(project(i, String.format("P%02d", i), false));
        for (int w = 0; w < 12; w++) {
            ActionDescriptor[] actions = new ActionDescriptor[12];
            for (int t = 0; t < 12; t++) actions[t] = action(t + 1, "t" + t, "5");
            JiraWorkflow workflow = workflow(String.format("W%02d", w), false, true, actions);
            if (w == 0) schemeUsedBy(workflow, many.toArray(new Project[0]));
        }

        WorkflowUsage usage = read(5);

        assertEquals(12, usage.getWorkflows());
        assertEquals(144, usage.getTransitions());
        assertEquals(12, usage.getProjects());
        assertEquals(10, usage.getWorkflowItems().size());
        assertEquals(12, usage.getWorkflowItems().get(0).getTransitionCount());
        assertEquals(10, usage.getWorkflowItems().get(0).getTransitions().size());
        assertEquals(10, usage.getProjectNames().size());
        assertTrue(usage.isTruncated());
    }

    @Test
    public void exactlyTenOfEachIsNotTruncated() throws Exception {
        List<Project> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) ten.add(project(i, "P" + i, false));
        for (int w = 0; w < 10; w++) {
            ActionDescriptor[] actions = new ActionDescriptor[10];
            for (int t = 0; t < 10; t++) actions[t] = action(t + 1, "t", "5");
            JiraWorkflow workflow = workflow("W" + w, false, true, actions);
            if (w == 0) schemeUsedBy(workflow, ten.toArray(new Project[0]));
        }
        assertFalse(read(5).isTruncated());
    }

    @Test
    public void projectsAreDistinctAcrossSchemesAndWorkflowsAndArchivedOnesAreDropped() throws Exception {
        Project shared = project(1, "AAA", false);
        JiraWorkflow a = workflow("A", false, true, action(1, "t", "7"));
        JiraWorkflow b = workflow("B", false, true, action(1, "t", "7"));
        schemeUsedBy(a, shared, project(2, "OLD", true));
        schemeUsedBy(a, shared);
        schemeUsedBy(b, shared, project(3, "CCC", false));

        WorkflowUsage usage = read(7);

        assertEquals(2, usage.getProjects());
        assertEquals(Arrays.asList("AAA", "CCC"), usage.getProjectNames().stream().map(p -> p.getKey()).collect(Collectors.toList()));
    }

    @Test
    public void projectsOnTheDefaultSchemeAreConsumersOfItsWorkflowsIncludingTheSystemOne() throws Exception {
        workflow("jira", false, true, action(1, "t", "7"));
        Project implicit = project(1, "DEF", false), explicit = project(2, "EXP", false), archived = project(3, "OLD", true);
        when(projects.getProjects()).thenReturn(Arrays.asList(implicit, explicit, archived));
        when(schemes.isUsingDefaultScheme(implicit)).thenReturn(true);
        when(schemes.isUsingDefaultScheme(archived)).thenReturn(true);
        AssignableWorkflowScheme def = mock(AssignableWorkflowScheme.class);
        when(def.getActualDefaultWorkflow()).thenReturn("jira");
        when(def.getMappings()).thenReturn(Collections.emptyMap());
        when(schemes.getDefaultWorkflowScheme()).thenReturn(def);
        workflow("other", false, true, action(1, "t", "7"));

        WorkflowUsage usage = read(7);

        assertEquals(1, usage.getProjects());
        assertEquals("DEF", usage.getProjectNames().get(0).getKey());
        verify(projects, times(1)).getProjects();
    }

    @Test
    public void defaultSchemeMappingToTheWorkflowCountsEvenWhenItIsNotTheSchemeDefault() throws Exception {
        workflow("Mapped", false, true, action(1, "t", "7"));
        Project implicit = project(1, "DEF", false);
        when(projects.getProjects()).thenReturn(List.of(implicit));
        when(schemes.isUsingDefaultScheme(implicit)).thenReturn(true);
        AssignableWorkflowScheme def = mock(AssignableWorkflowScheme.class);
        when(def.getActualDefaultWorkflow()).thenReturn("jira");
        when(def.getMappings()).thenReturn(Map.of("10001", "Mapped"));
        when(schemes.getDefaultWorkflowScheme()).thenReturn(def);

        assertEquals(1, read(7).getProjects());
    }

    @Test
    public void screenOnNoTransitionIsNotUsedAndBadMetaAttributesAreIgnored() throws Exception {
        workflow("A", false, true, action(1, "t", null), action(2, "t", "abc"), action(3, "t", ""), action(4, "t", "99"), action(5, "t", 1.5));

        WorkflowUsage usage = read(100);

        assertEquals(Status.NOT_USED, usage.getStatus());
        assertEquals(0, usage.getWorkflows());
        assertEquals(0, usage.getTransitions());
        assertEquals(0, usage.getProjects());
        assertTrue(usage.getWorkflowItems().isEmpty());
        assertTrue(usage.getProjectNames().isEmpty());
        assertFalse(usage.isTruncated());
        assertNull(usage.getReason());
        assertEquals(Status.USED, read(99).getStatus());
    }

    @Test
    public void unreadableWorkflowIsSkippedAndTheRestIsStillReportedAsUnknown() throws Exception {
        JiraWorkflow bad = workflow("Bad", false, true);
        when(bad.getAllActions()).thenThrow(new IllegalStateException("corrupt"));
        workflow("Good", false, true, action(1, "t", "100"));

        WorkflowUsage usage = read(100);

        assertEquals(Status.UNKNOWN, usage.getStatus());
        assertEquals(Reason.READ_ERROR, usage.getReason());
        assertEquals(Collections.singletonList("Good"), names(usage));
        assertEquals(1, usage.getTransitions());
    }

    @Test
    public void unreadableWorkflowListMakesEveryScreenUnknownWithoutFailing() {
        when(workflows.getWorkflowsIncludingDrafts()).thenThrow(new IllegalStateException("down"));

        Map<Long, WorkflowUsage> result = reader().read(Set.of(1L, 2L));

        for (long id : new long[] {1, 2}) {
            assertEquals(Status.UNKNOWN, result.get(id).getStatus());
            assertEquals(Reason.READ_ERROR, result.get(id).getReason());
            assertEquals(0, result.get(id).getWorkflows());
        }
    }

    @Test
    public void unreadableSchemesKeepTheFoundTransitionsAndMarkUnknown() throws Exception {
        JiraWorkflow a = workflow("A", false, true, action(1, "t", "100"));
        when(schemes.getSchemesForWorkflow(a)).thenThrow(new IllegalStateException("db"));

        WorkflowUsage usage = read(100);

        assertEquals(Status.UNKNOWN, usage.getStatus());
        assertEquals(Reason.READ_ERROR, usage.getReason());
        assertEquals(1, usage.getWorkflows());
        assertEquals(0, usage.getProjects());
    }

    @Test
    public void actionLimitStopsBeforeTheNextWorkflowAndReportsUnknown() throws Exception {
        workflow("a", false, true, action(1, "t", "100"), action(2, "t", "x"), action(3, "t", "x"));
        workflow("b", false, true, action(1, "t", "100"), action(2, "t", "x"), action(3, "t", "x"));
        JiraWorkflow c = workflow("c", false, true, action(1, "t", "100"));
        ScreenWorkflowUsageReader limited = new ScreenWorkflowUsageReader(workflows, schemes, projects, 5);

        WorkflowUsage usage = limited.read(Set.of(100L)).get(100L);

        assertEquals(Status.UNKNOWN, usage.getStatus());
        assertEquals(Reason.ACTION_LIMIT_EXCEEDED, usage.getReason());
        assertEquals(Arrays.asList("a", "b"), names(usage));
        verify(c, never()).getAllActions();
    }

    @Test
    public void reachingTheLimitExactlyAtTheLastWorkflowIsComplete() throws Exception {
        workflow("a", false, true, action(1, "t", "100"), action(2, "t", "x"));
        ScreenWorkflowUsageReader limited = new ScreenWorkflowUsageReader(workflows, schemes, projects, 2);

        assertEquals(Status.USED, limited.read(Set.of(100L)).get(100L).getStatus());
    }

    @Test
    public void repeatedTraversalsOfUnchangedJiraAreIdenticalEvenWhenIncomplete() throws Exception {
        workflow("a", false, true, action(1, "t", "100"), action(2, "t", "x"));
        workflow("b", false, true, action(1, "t", "100"));
        JiraWorkflow bad = workflow("c", false, true);
        when(bad.getAllActions()).thenThrow(new IllegalStateException("corrupt"));
        ScreenWorkflowUsageReader limited = new ScreenWorkflowUsageReader(workflows, schemes, projects, 2);
        ObjectMapper mapper = new ObjectMapper();

        assertEquals(mapper.writeValueAsString(limited.read(Set.of(100L))), mapper.writeValueAsString(limited.read(Set.of(100L))));
        assertEquals(mapper.writeValueAsString(reader().read(Set.of(100L))), mapper.writeValueAsString(reader().read(Set.of(100L))));
    }

    @Test
    public void usedScreenWarnsWithCountsAndNames() throws Exception {
        JiraWorkflow a = workflow("Alpha", false, true, action(1, "Done", "100"), action(2, "Close", "100"));
        schemeUsedBy(a, project(1, "AAA", false));

        List<LayoutWarning> warnings = ScreenWorkflowUsageReader.warnings(read(100));

        assertEquals(1, warnings.size());
        assertEquals("WORKFLOW_TRANSITION_SCREEN", warnings.get(0).getCode());
        String message = warnings.get(0).getMessage();
        assertTrue(message, message.contains("1 workflow") && message.contains("2 transition") && message.contains("1 project"));
        assertTrue(message, message.contains("Alpha") && message.contains("Done") && message.contains("Close"));
    }

    @Test
    public void unknownUsageAddsTheUnknownWarningAfterTheFoundOne() throws Exception {
        workflow("Alpha", false, true, action(1, "Done", "100"));
        JiraWorkflow bad = workflow("Bad", false, true);
        when(bad.getAllActions()).thenThrow(new IllegalStateException("corrupt"));

        List<String> codes = ScreenWorkflowUsageReader.warnings(read(100)).stream().map(LayoutWarning::getCode).collect(Collectors.toList());

        assertEquals(Arrays.asList("WORKFLOW_TRANSITION_SCREEN", "WORKFLOW_USAGE_UNKNOWN"), codes);
        assertEquals(Collections.singletonList("WORKFLOW_USAGE_UNKNOWN"),
                ScreenWorkflowUsageReader.warnings(new WorkflowUsage(Status.UNKNOWN, 0, 0, 0, List.of(), List.of(), false, Reason.READ_ERROR))
                        .stream().map(LayoutWarning::getCode).collect(Collectors.toList()));
    }

    @Test
    public void notUsedHasNoWarningsAndTruncationIsStatedInTheMessage() {
        assertTrue(ScreenWorkflowUsageReader.warnings(WorkflowUsage.notUsed()).isEmpty());
        WorkflowUsage truncated = new WorkflowUsage(Status.USED, 12, 30, 11, List.of(new Item("W", false, true, 30, List.of())), List.of(), true, null);
        String message = ScreenWorkflowUsageReader.warnings(truncated).get(0).getMessage();
        assertTrue(message, message.contains("12 workflow") && message.contains("30 transition") && message.contains("11 project"));
        assertTrue(message, message.toLowerCase().contains("truncated") || message.toLowerCase().contains("incomplete"));
    }
}
