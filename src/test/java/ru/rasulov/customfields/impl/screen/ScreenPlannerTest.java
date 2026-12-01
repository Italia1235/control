package ru.rasulov.customfields.impl.screen;

import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.config.FieldConfigScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenScheme;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenSchemeManager;
import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.issue.operation.IssueOperations;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import org.junit.Before;
import org.junit.Test;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.customfields.api.Limits;
import ru.rasulov.customfields.api.dto.screen.PlacementStatus;
import ru.rasulov.customfields.api.dto.screen.Recommendation;
import ru.rasulov.customfields.api.dto.screen.ScreenCandidate;
import ru.rasulov.customfields.api.dto.screen.ScreenOperation;
import ru.rasulov.customfields.api.dto.screen.ScreenExclusion;
import ru.rasulov.customfields.api.dto.screen.ScreenPlan;
import ru.rasulov.customfields.api.dto.screen.ScreenPlanRequest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static ru.rasulov.customfields.impl.JiraMocks.issueType;
import static ru.rasulov.customfields.impl.JiraMocks.project;

/**
 * The plan: from the contexts of a field to screens and how far each reaches. Jira's chain (project, issue type
 * screen scheme, screen scheme, screen) is mocked; each test builds the little world it needs.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class ScreenPlannerTest {

    private static final String FIELD = "customfield_10500";

    private ProjectManager projectManager;
    private FieldScreenSchemeManager screenSchemeManager;
    private IssueTypeScreenSchemeManager issueTypeScreenSchemeManager;
    private ScreenPlanner planner;
    private IssueType bug;
    private IssueType task;
    private Project a;
    private Project b;
    private CustomField field;
    private long nextScreenId = 100;

    @Before
    public void setUp() {
        projectManager = mock(ProjectManager.class);
        screenSchemeManager = mock(FieldScreenSchemeManager.class);
        issueTypeScreenSchemeManager = mock(IssueTypeScreenSchemeManager.class);
        planner = new ScreenPlanner(projectManager, screenSchemeManager, issueTypeScreenSchemeManager);

        bug = issueType("1", "Bug", false);
        task = issueType("2", "Task", false);
        a = project(1, "A", "Project A", bug, task);
        b = project(2, "B", "Project B", bug, task);
        when(projectManager.getProjects()).thenReturn(Arrays.asList(a, b));
        when(projectManager.getProjectObj(1L)).thenReturn(a);
        when(projectManager.getProjectObj(2L)).thenReturn(b);

        field = mock(CustomField.class);
        when(field.getId()).thenReturn(FIELD);
        when(field.getUntranslatedName()).thenReturn("Severity");
    }

    // --- the chain from context to screens ---------------------------------------------------------------------

    @Test
    public void privateScreensOfTheProjectAreRecommendedWithTheirOperations() {
        FieldScreen create = screen("A create");
        FieldScreen editView = screen("A edit/view");
        Chain chain = chainFor(a, create, editView, editView);
        chain.usedBy(create, chain.screenScheme, a);
        chain.usedBy(editView, chain.screenScheme, a);
        context(false, Arrays.asList(a), true, null);

        ScreenPlan plan = plan();

        assertEquals(2, plan.getTotal());
        ScreenCandidate created = candidate(plan, "A create");
        ScreenCandidate edited = candidate(plan, "A edit/view");
        assertEquals(Arrays.asList(ScreenOperation.CREATE), created.getOperations());
        assertEquals(Arrays.asList(ScreenOperation.EDIT, ScreenOperation.VIEW), edited.getOperations());
        for (ScreenCandidate candidate : plan.getScreens()) {
            assertEquals(Recommendation.RECOMMENDED, candidate.getRecommendation());
            assertEquals(1, candidate.getProjectsInContextTotal());
            assertEquals("A", candidate.getProjectsInContext().get(0).getKey());
            assertEquals(0, candidate.getProjectsOutsideContextTotal());
        }
        assertEquals(2, plan.getSummary().getRecommended());
    }

    @Test
    public void aScreenSharedWithAProjectOutsideTheContextIsACaution() {
        FieldScreen shared = screen("Shared");
        Chain chain = chainFor(a, shared, shared, shared);
        chain.usedBy(shared, chain.screenScheme, a, b);
        context(false, Arrays.asList(a), true, null);

        ScreenCandidate candidate = plan().getScreens().get(0);

        assertEquals(Recommendation.CAUTION, candidate.getRecommendation());
        assertEquals(1, candidate.getProjectsInContextTotal());
        assertEquals(1, candidate.getProjectsOutsideContextTotal());
        assertEquals("B", candidate.getProjectsOutsideContext().get(0).getKey());
        assertEquals(Arrays.asList(ScreenOperation.CREATE, ScreenOperation.EDIT, ScreenOperation.VIEW),
                candidate.getOperations());
    }

    @Test
    public void theDefaultScreenIsNotRecommendedEvenWhenNoOtherProjectUsesIt() {
        FieldScreen defaultScreen = screen("Default Screen");
        when(defaultScreen.getId()).thenReturn(FieldScreen.DEFAULT_SCREEN_ID);
        Chain chain = chainFor(a, defaultScreen, defaultScreen, defaultScreen);
        chain.usedBy(defaultScreen, chain.screenScheme, a);
        context(false, Arrays.asList(a), true, null);

        ScreenCandidate candidate = plan().getScreens().get(0);

        assertEquals(Recommendation.NOT_RECOMMENDED, candidate.getRecommendation());
        assertTrue(candidate.isDefaultScreen());
    }

    @Test
    public void aScreenThatAlreadyHasTheFieldIsAlreadyPresent() {
        FieldScreen create = screen("A create");
        when(create.containsField(FIELD)).thenReturn(true);
        Chain chain = chainFor(a, create, screen("A edit"), screen("A view"));
        chain.usedBy(create, chain.screenScheme, a);
        context(false, Arrays.asList(a), true, null);

        ScreenPlan plan = plan();

        assertEquals(Recommendation.ALREADY_PRESENT, candidate(plan, "A create").getRecommendation());
        assertTrue(candidate(plan, "A create").isAlreadyHasField());
        assertEquals(1, plan.getSummary().getAlreadyPresent());
        assertEquals(2, plan.getSummary().getRecommended());
    }

    @Test
    public void onlyTheIssueTypesOfTheContextAreFollowed() {
        FieldScreen bugScreen = screen("Bug screen");
        FieldScreen taskScreen = screen("Task screen");
        Chain chain = new Chain(a);
        FieldScreenScheme bugScheme = chain.mapType(bug, bugScreen, bugScreen, bugScreen);
        chain.mapType(task, taskScreen, taskScreen, taskScreen);
        chain.usedBy(bugScreen, bugScheme, a);
        context(false, Arrays.asList(a), false, Arrays.asList(bug));

        ScreenPlan plan = plan();

        assertEquals(1, plan.getTotal());
        assertEquals("Bug screen", plan.getScreens().get(0).getName());
        assertEquals("1", plan.getScreens().get(0).getIssueTypes().get(0).getId());
    }

    @Test
    public void anIssueTypeOfTheContextThatTheProjectDoesNotHaveIsSkipped() {
        IssueType epic = issueType("3", "Epic", false);
        FieldScreen screen = screen("A screen");
        chainFor(a, screen, screen, screen);
        context(false, Arrays.asList(a), false, Arrays.asList(epic));

        assertEquals(0, plan().getTotal());
    }

    @Test
    public void allProjectsMeansEveryActiveProject() {
        Project archived = project(3, "OLD", "Old");
        when(archived.isArchived()).thenReturn(true);
        when(projectManager.getProjects()).thenReturn(Arrays.asList(a, b, archived));
        FieldScreen screenA = screen("A screen");
        FieldScreen screenB = screen("B screen");
        Chain chainA = chainFor(a, screenA, screenA, screenA);
        Chain chainB = chainFor(b, screenB, screenB, screenB);
        chainA.usedBy(screenA, chainA.screenScheme, a);
        chainB.usedBy(screenB, chainB.screenScheme, b);
        context(true, null, true, null);

        ScreenPlan plan = plan();

        assertEquals(2, plan.getTotal());
        assertEquals(Arrays.asList("A screen", "B screen"), names(plan));
    }

    @Test
    public void anArchivedProjectOfTheContextIsLeftOut() {
        Project archived = project(3, "OLD", "Old");
        when(archived.isArchived()).thenReturn(true);
        FieldScreen screen = screen("Old screen");
        chainFor(archived, screen, screen, screen);
        context(false, Arrays.asList(archived), true, null);

        assertEquals(0, plan().getTotal());
    }

    @Test
    public void aProjectWithoutAScreenSchemeIsSkipped() {
        when(issueTypeScreenSchemeManager.getIssueTypeScreenScheme(a)).thenReturn(null);
        context(false, Arrays.asList(a), true, null);

        assertEquals(0, plan().getTotal());
    }

    // --- several contexts, order, size -------------------------------------------------------------------------

    @Test
    public void screensOfSeveralContextsAreMergedAndSafeScreensComeFirst() {
        FieldScreen safe = screen("Z safe");
        FieldScreen shared = screen("A shared");
        Chain chainA = chainFor(a, safe, safe, safe);
        Chain chainB = chainFor(b, shared, shared, shared);
        chainA.usedBy(safe, chainA.screenScheme, a);
        Project c = project(3, "C", "Project C");
        chainB.usedBy(shared, chainB.screenScheme, b, c);
        when(projectManager.getProjectObj(3L)).thenReturn(c);
        context(false, Arrays.asList(a), true, null);
        context(false, Arrays.asList(b), true, null);

        ScreenPlan plan = plan();

        assertEquals(Arrays.asList("Z safe", "A shared"), names(plan));
        assertEquals(Recommendation.RECOMMENDED, plan.getScreens().get(0).getRecommendation());
        assertEquals(Recommendation.CAUTION, plan.getScreens().get(1).getRecommendation());
        assertEquals(1, plan.getSummary().getRecommended());
        assertEquals(1, plan.getSummary().getCaution());
    }

    @Test
    public void aLongPlanIsCutButTheSummaryCountsEverything() {
        int screens = Limits.MAX_SCREENS_IN_PLAN + 5;
        List<Project> projects = new ArrayList<Project>();
        for (int i = 0; i < screens; i++) {
            Project project = project(1000 + i, "P" + i, "Project " + i, bug);
            projects.add(project);
            FieldScreen screen = screen("Screen " + i);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);

        ScreenPlan plan = plan();

        assertEquals(screens, plan.getTotal());
        assertEquals(Limits.MAX_SCREENS_IN_PLAN, plan.getScreens().size());
        assertTrue(plan.isTruncated());
        assertEquals(screens, plan.getSummary().getRecommended());
    }

    @Test
    public void all205RecommendedScreensCanBeDiscovered() throws Exception {
        List<Project> projects = new ArrayList<Project>();
        for (int i = 0; i < 205; i++) {
            Project project = project(1000 + i, "P" + i, "Project " + i, bug);
            projects.add(project);
            FieldScreen screen = screen("Screen " + i);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);
        ScreenPlan first = plan();
        assertEquals(205, first.getSummary().getRecommended());
        assertEquals(200, first.getScreens().size());
        com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(first);
        assertTrue("Five recommended screens are inaccessible without a continuation cursor",
                json.has("nextCursor") && json.get("nextCursor").isTextual()
                        && !json.get("nextCursor").textValue().isEmpty());
        ScreenPlan second = planner.plan(field,
                Collections.<ru.rasulov.common.api.dto.field.context.ContextSummary>emptyList(),
                first.getNextCursor(), null);
        assertEquals(5, second.getScreens().size());
        assertFalse(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(second).has("nextCursor"));
        java.util.Set<Long> discovered = new java.util.HashSet<Long>();
        for (ScreenCandidate candidate : first.getScreens()) assertTrue(discovered.add(candidate.getScreenId()));
        for (ScreenCandidate candidate : second.getScreens()) assertTrue(discovered.add(candidate.getScreenId()));
        java.util.Set<Long> expected = new java.util.HashSet<Long>();
        for (long id = 100; id < 100 + 205 * 3; id += 3) expected.add(id);
        assertEquals(expected, discovered);
    }

    @Test
    public void projectNamesAreCappedButTheyAreAllCounted() {
        FieldScreen shared = screen("Shared");
        Chain chain = chainFor(a, shared, shared, shared);
        List<Project> users = new ArrayList<Project>();
        users.add(a);
        for (int i = 0; i < 14; i++) {
            Project other = project(500 + i, String.format("X%02d", i), "Other " + i);
            when(projectManager.getProjectObj(500L + i)).thenReturn(other);
            users.add(other);
        }
        chain.usedBy(shared, chain.screenScheme, users.toArray(new Project[0]));
        context(false, Arrays.asList(a), true, null);

        ScreenCandidate candidate = plan().getScreens().get(0);

        assertEquals(14, candidate.getProjectsOutsideContextTotal());
        assertEquals(Limits.MAX_PROJECTS_SHOWN, candidate.getProjectsOutsideContext().size());
        assertEquals("X00", candidate.getProjectsOutsideContext().get(0).getKey());
    }

    @Test
    public void aSchemeSharedByManyScreensIsReadOnce() {
        FieldScreen create = screen("create");
        FieldScreen edit = screen("edit");
        FieldScreen view = screen("view");
        Chain chain = chainFor(a, create, edit, view);
        chain.usedBy(create, chain.screenScheme, a);
        chain.usedBy(edit, chain.screenScheme, a);
        chain.usedBy(view, chain.screenScheme, a);
        context(false, Arrays.asList(a), true, null);

        plan();

        verify(issueTypeScreenSchemeManager, times(1)).getProjects(chain.itss);
    }


    @Test
    public void recommendedFilterDoesNotSpendPageSlotsOnOtherRecommendations() {
        List<FieldScreen> screens = manyScreens(207, "Same");
        when(screens.get(0).containsField(FIELD)).thenReturn(true);
        when(screens.get(1).getId()).thenReturn(FieldScreen.DEFAULT_SCREEN_ID);
        ScreenPlan first = filtered(null);
        assertEquals(207, first.getTotal());
        assertEquals(205, first.getSummary().getRecommended());
        assertEquals(1, first.getSummary().getAlreadyPresent());
        assertEquals(1, first.getSummary().getNotRecommended());
        assertEquals(200, first.getScreens().size());
        ScreenPlan last = filtered(first.getNextCursor());
        assertEquals(5, last.getScreens().size());
        assertEquals(null, last.getNextCursor());
        for (ScreenCandidate candidate : first.getScreens()) assertEquals(Recommendation.RECOMMENDED, candidate.getRecommendation());
        for (ScreenCandidate candidate : last.getScreens()) assertEquals(Recommendation.RECOMMENDED, candidate.getRecommendation());
    }

    @Test
    public void equalNamesAndIterationChangesKeepTheSameCursorOrder() {
        List<FieldScreen> screens = manyScreens(205, "Same");
        when(screens.get(0).getName()).thenReturn("same");
        ScreenPlan first = filtered(null);
        java.util.List<Project> projects = new ArrayList<Project>(projectManager.getProjects());
        Collections.reverse(projects);
        when(projectManager.getProjects()).thenReturn(projects);
        ScreenPlan last = filtered(first.getNextCursor());
        for (int i = 0; i < first.getScreens().size(); i++) {
            assertEquals(screens.get(i).getId().longValue(), first.getScreens().get(i).getScreenId());
        }
        for (int i = 0; i < last.getScreens().size(); i++) {
            assertEquals(screens.get(200 + i).getId().longValue(), last.getScreens().get(i).getScreenId());
        }
    }

    @Test
    public void changedSelectionCannotBeJoinedToPreviousPages() {
        List<FieldScreen> screens = manyScreens(205, "Same");
        String cursor = filtered(null).getNextCursor();
        when(screens.get(204).getName()).thenReturn("Changed");
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
        when(screens.get(204).getName()).thenReturn("Same");
        when(screens.get(204).containsField(FIELD)).thenReturn(true);
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
        when(screens.get(204).containsField(FIELD)).thenReturn(false);
        when(field.getUntranslatedName()).thenReturn("Renamed field");
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
    }

    @Test
    public void cursorIsBoundToFieldAndFilterAndRejectsMalformedInput() {
        manyScreens(205, "Same");
        String cursor = filtered(null).getNextCursor();
        assertInvalidCursor(cursor, null);
        when(field.getId()).thenReturn("customfield_99999");
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
        assertInvalidCursor("", Recommendation.RECOMMENDED);
        assertInvalidCursor("not-a-cursor", Recommendation.RECOMMENDED);
        assertInvalidCursor(cursor, Recommendation.CAUTION);
    }

    @Test
    public void emptyRecommendedSelectionHasNoContinuation() {
        List<FieldScreen> screens = manyScreens(1, "Present");
        when(screens.get(0).containsField(FIELD)).thenReturn(true);
        ScreenPlan result = filtered(null);
        assertEquals(1, result.getTotal());
        assertEquals(Collections.emptyList(), result.getScreens());
        assertEquals(null, result.getNextCursor());
    }

    @Test
    public void insertedOrRemovedCandidatesRequireRestart() {
        manyScreens(205, "Same");
        String cursor = filtered(null).getNextCursor();
        List<Project> original = new ArrayList<Project>(projectManager.getProjects());
        List<Project> fewer = new ArrayList<Project>(original);
        fewer.remove(fewer.size() - 1);
        when(projectManager.getProjects()).thenReturn(fewer);
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
        Project late = project(9000, "LATE", "Late", bug);
        FieldScreen screen = screen("Late screen");
        Chain chain = chainFor(late, screen, screen, screen);
        chain.usedBy(screen, chain.screenScheme, late);
        original.add(late);
        when(projectManager.getProjects()).thenReturn(original);
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
    }

    @Test
    public void tabOrderAndContextChangesRequireRestart() {
        List<FieldScreen> screens = manyScreens(205, "Same");
        FieldScreenTab first = mock(FieldScreenTab.class);
        FieldScreenTab second = mock(FieldScreenTab.class);
        when(first.getId()).thenReturn(1L);
        when(first.getName()).thenReturn("First");
        when(second.getId()).thenReturn(2L);
        when(second.getName()).thenReturn("Second");
        when(screens.get(204).getTabs()).thenReturn(Arrays.asList(first, second));
        String cursor = filtered(null).getNextCursor();
        when(screens.get(204).getTabs()).thenReturn(Arrays.asList(second, first));
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
        when(screens.get(204).getTabs()).thenReturn(Arrays.asList(first, second));
        context(false, Collections.singletonList(a), true, null);
        assertInvalidCursor(cursor, Recommendation.RECOMMENDED);
    }

    private ScreenPlan filtered(String cursor) {
        return planner.plan(field, Collections.<ru.rasulov.common.api.dto.field.context.ContextSummary>emptyList(),
                cursor, Recommendation.RECOMMENDED);
    }

    private void assertInvalidCursor(String cursor, Recommendation filter) {
        try {
            planner.plan(field, Collections.<ru.rasulov.common.api.dto.field.context.ContextSummary>emptyList(), cursor, filter);
            org.junit.Assert.fail("Continuation must be rejected");
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage().contains("cursor") || expected.getMessage().contains("changed")
                    || expected.getMessage().contains("recommendation"));
        }
    }

    private List<FieldScreen> manyScreens(int count, String name) {
        List<Project> projects = new ArrayList<Project>();
        List<FieldScreen> screens = new ArrayList<FieldScreen>();
        for (int i = 0; i < count; i++) {
            Project project = project(1000 + i, "P" + i, "Project " + i, bug);
            projects.add(project);
            FieldScreen screen = screen(name);
            screens.add(screen);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);
        return screens;
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private ScreenPlan plan() {
        return planner.plan(field, Collections.<ru.rasulov.common.api.dto.field.context.ContextSummary>emptyList());
    }

    private FieldScreen screen(String name) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(nextScreenId++);
        when(screen.getName()).thenReturn(name);
        when(screen.getTabs()).thenReturn(Collections.<FieldScreenTab>emptyList());
        return screen;
    }

    /** A project whose issue types all use one screen scheme, that maps create, edit and view to the given screens. */
    private Chain chainFor(Project project, FieldScreen create, FieldScreen edit, FieldScreen view) {
        Chain chain = new Chain(project);
        chain.screenScheme = chain.mapType(bug, create, edit, view);
        chain.itssUses(task, chain.screenScheme);
        return chain;
    }

    /** The mocked Jira chain of one project. */
    private final class Chain {
        final Project project;
        final IssueTypeScreenScheme itss = mock(IssueTypeScreenScheme.class);
        FieldScreenScheme screenScheme;

        Chain(Project project) {
            this.project = project;
            when(itss.getId()).thenReturn(nextScreenId++);
            when(issueTypeScreenSchemeManager.getIssueTypeScreenScheme(project)).thenReturn(itss);
        }

        /** The issue type gets a screen scheme of its own that maps the operations to the given screens. */
        FieldScreenScheme mapType(IssueType type, FieldScreen create, FieldScreen edit, FieldScreen view) {
            FieldScreenScheme scheme = mock(FieldScreenScheme.class);
            when(scheme.getId()).thenReturn(nextScreenId++);
            when(scheme.getFieldScreen(IssueOperations.CREATE_ISSUE_OPERATION)).thenReturn(create);
            when(scheme.getFieldScreen(IssueOperations.EDIT_ISSUE_OPERATION)).thenReturn(edit);
            when(scheme.getFieldScreen(IssueOperations.VIEW_ISSUE_OPERATION)).thenReturn(view);
            itssUses(type, scheme);
            return scheme;
        }

        void itssUses(IssueType type, FieldScreenScheme scheme) {
            when(itss.getEffectiveFieldScreenScheme(type)).thenReturn(scheme);
        }

        /** Says which projects use the screen (through this chain's schemes). */
        void usedBy(FieldScreen screen, FieldScreenScheme scheme, Project... projects) {
            List<FieldScreenScheme> schemes = new ArrayList<FieldScreenScheme>();
            schemes.add(scheme);
            when(screenSchemeManager.getFieldScreenSchemes(screen)).thenReturn(schemes);
            when(issueTypeScreenSchemeManager.getIssueTypeScreenSchemes(scheme)).thenReturn(Arrays.asList(itss));
            List<GenericValue> users = new ArrayList<GenericValue>();
            for (Project user : projects) {
                GenericValue value = mock(GenericValue.class);
                Long id = user.getId();
                when(value.getLong("id")).thenReturn(id);
                users.add(value);
            }
            when(issueTypeScreenSchemeManager.getProjects(itss)).thenReturn((Collection) users);
        }
    }

    private void context(boolean allProjects, List<Project> projects, boolean allIssueTypes, List<IssueType> types) {
        FieldConfigScheme context = mock(FieldConfigScheme.class);
        when(context.isAllProjects()).thenReturn(allProjects);
        when(context.getAssociatedProjectObjects()).thenReturn(projects == null ? Collections.<Project>emptyList() : projects);
        when(context.isAllIssueTypes()).thenReturn(allIssueTypes);
        when(context.getAssociatedIssueTypes()).thenReturn(types == null ? Collections.<IssueType>emptyList() : types);
        List<FieldConfigScheme> all = new ArrayList<FieldConfigScheme>(field.getConfigurationSchemes() == null
                ? Collections.<FieldConfigScheme>emptyList() : field.getConfigurationSchemes());
        all.add(context);
        when(field.getConfigurationSchemes()).thenReturn(all);
    }

    private static ScreenCandidate candidate(ScreenPlan plan, String name) {
        for (ScreenCandidate candidate : plan.getScreens()) {
            if (name.equals(candidate.getName())) {
                return candidate;
            }
        }
        throw new AssertionError("no screen named " + name + " in " + names(plan));
    }

    private static List<String> names(ScreenPlan plan) {
        List<String> names = new ArrayList<String>();
        for (ScreenCandidate candidate : plan.getScreens()) {
            names.add(candidate.getName());
        }
        return names;
    }

    // --- one plan reads each catalog entry once ---------------------------------------------------------------

    @Test
    public void allProjectsContextsShareOneProjectCatalogRead() {
        FieldScreen screenA = screen("A");
        FieldScreen screenB = screen("B");
        Chain chainA = chainFor(a, screenA, screenA, screenA);
        chainA.usedBy(screenA, chainA.screenScheme, a);
        Chain chainB = chainFor(b, screenB, screenB, screenB);
        chainB.usedBy(screenB, chainB.screenScheme, b);
        context(true, null, true, null);
        context(true, null, false, Arrays.asList(bug));

        assertEquals(2, plan().getTotal());

        verify(projectManager, org.mockito.Mockito.times(1)).getProjects();
    }

    @Test
    public void anOutsideProjectSharedByManyScreensIsLookedUpOnce() {
        FieldScreen first = screen("First");
        FieldScreen second = screen("Second");
        Chain chain = chainFor(a, first, second, second);
        chain.usedBy(first, chain.screenScheme, a, b);
        chain.usedBy(second, chain.screenScheme, a, b);
        context(false, Arrays.asList(a), true, null);

        ScreenPlan plan = plan();

        assertEquals(1, candidate(plan, "First").getProjectsOutsideContextTotal());
        assertEquals(1, candidate(plan, "Second").getProjectsOutsideContextTotal());
        verify(projectManager, org.mockito.Mockito.times(1)).getProjectObj(2L);
    }

    @Test
    public void projectsSharingAnIssueTypeScreenSchemeAreResolvedOncePerIssueType() {
        FieldScreen only = screen("Only");
        Chain chain = chainFor(a, only, only, only);
        List<Project> all = new ArrayList<Project>(Arrays.asList(a, b));
        for (int i = 0; i < 6; i++) {
            all.add(project(10 + i, "E" + i, "Extra " + i, bug, task));
        }
        for (Project each : all) {
            when(issueTypeScreenSchemeManager.getIssueTypeScreenScheme(each)).thenReturn(chain.itss);
        }
        when(projectManager.getProjects()).thenReturn(all);
        chain.usedBy(only, chain.screenScheme, all.toArray(new Project[0]));
        context(true, null, true, null);

        assertEquals(1, plan().getTotal());

        int reads = 0;
        for (org.mockito.invocation.Invocation call : org.mockito.Mockito.mockingDetails(chain.itss).getInvocations()) {
            if (call.getMethod().getName().equals("getEffectiveFieldScreenScheme")) reads++;
        }
        assertEquals("one read per issue type, not per project", 2, reads);
    }

    // --- LOCAL-020: where the field and an anchor stand, the project filter --------------------------------------

    private static final String ANCHOR = "customfield_10501";
    private static final List<ru.rasulov.common.api.dto.field.context.ContextSummary> NO_CONTEXTS =
            Collections.<ru.rasulov.common.api.dto.field.context.ContextSummary>emptyList();
    private static final com.fasterxml.jackson.databind.ObjectMapper PLAIN = new com.fasterxml.jackson.databind.ObjectMapper();
    /** The mapper of the MCP server: it leaves out every null unless the property insists on it. */
    private static final com.fasterxml.jackson.databind.ObjectMapper MCP = new com.fasterxml.jackson.databind.ObjectMapper()
            .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
    /** The mapper of McpServer itself (no auto-detected getters, no nulls): the bytes a client really receives. */
    private static final com.fasterxml.jackson.databind.ObjectMapper SERVER = new com.fasterxml.jackson.databind.ObjectMapper()
            .configure(com.fasterxml.jackson.databind.MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(com.fasterxml.jackson.databind.MapperFeature.AUTO_DETECT_IS_GETTERS, false)
            .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);

    private static ScreenPlanRequest request(String cursor, Recommendation recommendation, String anchor,
                                             List<String> projects, List<ScreenExclusion> exclude) {
        return new ScreenPlanRequest(cursor, recommendation, anchor, projects, exclude);
    }

    private static ScreenExclusion ex(String project, String... types) {
        return new ScreenExclusion(project, Arrays.asList(types));
    }

    private ScreenPlan anchored() {
        return planner.plan(field, NO_CONTEXTS, request(null, null, ANCHOR, null, null));
    }

    private ScreenPlan filtered(List<String> projects, List<ScreenExclusion> exclude) {
        return planner.plan(field, NO_CONTEXTS, request(null, null, null, projects, exclude));
    }

    /** What each tab mock was built with: reading it back from the mock would count as a read of the layout. */
    private final java.util.Map<FieldScreenTab, List<FieldScreenLayoutItem>> layouts =
            new java.util.IdentityHashMap<FieldScreenTab, List<FieldScreenLayoutItem>>();

    private FieldScreenLayoutItem item(String fieldId, int position) {
        FieldScreenLayoutItem item = mock(FieldScreenLayoutItem.class);
        when(item.getFieldId()).thenReturn(fieldId);
        when(item.getPosition()).thenReturn(position);
        when(item.getId()).thenReturn(nextScreenId++);
        return item;
    }

    private FieldScreenTab tab(long id, String name, int position, FieldScreenLayoutItem... items) {
        FieldScreenTab tab = mock(FieldScreenTab.class);
        when(tab.getId()).thenReturn(id);
        when(tab.getName()).thenReturn(name);
        when(tab.getPosition()).thenReturn(position);
        when(tab.getFieldScreenLayoutItems()).thenReturn(Arrays.asList(items));
        layouts.put(tab, Arrays.asList(items));
        return tab;
    }

    /** A screen with the given tabs, in the order Jira would hand them out; it contains the field if a tab does. */
    private FieldScreen placed(String name, FieldScreenTab... tabs) {
        FieldScreen screen = screen(name);
        when(screen.getTabs()).thenReturn(Arrays.asList(tabs));
        for (FieldScreenTab tab : tabs) {
            for (FieldScreenLayoutItem item : layouts.get(tab)) {
                if (FIELD.equals(item.getFieldId())) when(screen.containsField(FIELD)).thenReturn(true);
            }
        }
        return screen;
    }

    /** Every screen is used by a project of its own; the field has one context: all projects, all issue types. */
    private void each(FieldScreen... screens) {
        List<Project> projects = new ArrayList<Project>();
        for (FieldScreen screen : screens) {
            Project project = project(2000 + projects.size(), "Q" + projects.size(), "Q " + projects.size(), bug);
            projects.add(project);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);
    }

    private static String at(ru.rasulov.customfields.api.dto.screen.FieldPosition position) {
        return position == null ? null : position.getTabId() + "/" + position.getTabName() + "/" + position.getPosition();
    }

    private static String to(ru.rasulov.customfields.api.dto.screen.TargetPlacement target) {
        return target == null ? null
                : target.getTab() + " " + target.getPlace() + (target.getAnchor() == null ? "" : " " + target.getAnchor());
    }

    private static void assertPlaced(ScreenPlan plan, String name, PlacementStatus status, String field, String anchor,
                                     String target, String targetTab) {
        ScreenCandidate candidate = candidate(plan, name);
        assertEquals(name, status, candidate.getPlacement().getPlacementStatus());
        assertEquals(name, field, at(candidate.getPlacement().getFieldPlacement()));
        assertEquals(name, anchor, at(candidate.getPlacement().getAnchorPlacement()));
        assertEquals(name, target, to(candidate.getPlacement().getTargetPlacement()));
        assertEquals(name, targetTab, candidate.getPlacement().getTargetTabName());
    }

    // AC-1: nothing changes without the new inputs

    /** What the baseline answered on the same fixture, byte for byte: src/test/resources/golden/LOCAL-020-baseline. */
    private static String golden(String name) throws Exception {
        try (java.io.InputStream in = ScreenPlannerTest.class.getResourceAsStream("/golden/LOCAL-020-baseline/" + name)) {
            org.junit.Assert.assertNotNull("golden file " + name, in);
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) bytes.write(buffer, 0, read);
            return new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    public void withoutAnchorOrFilterTheAnswerIsByteForByteTheBaselineAndNoLayoutIsRead() throws Exception {
        FieldScreenTab main = tab(7, "Main", 0, item(ANCHOR, 10), item(FIELD, 20));
        FieldScreen create = placed("A create", main);
        FieldScreen editView = screen("A edit/view");
        Chain chain = chainFor(a, create, editView, editView);
        chain.usedBy(create, chain.screenScheme, a);
        chain.usedBy(editView, chain.screenScheme, a);
        context(false, Arrays.asList(a), true, null);

        ScreenPlan plan = planner.plan(field, NO_CONTEXTS, request(null, null, null, null, null));

        assertEquals(golden("plain.json"), SERVER.writeValueAsString(plan));
        assertEquals(golden("plain.json"), PLAIN.writeValueAsString(plan));
        verify(main, org.mockito.Mockito.never()).getFieldScreenLayoutItems();
    }

    private ScreenPlan plan(ScreenPlanRequest request) {
        return planner.plan(field, NO_CONTEXTS, request);
    }

    @Test
    public void aPlanWithoutTheNewInputsPagesAndContinuesByteForByteAsTheBaselineDid() throws Exception {
        manyScreens(205, "Same");

        ScreenPlan first = plan(request(null, Recommendation.RECOMMENDED, null, null, null));
        assertEquals(golden("paged-page1-recommended.json"), SERVER.writeValueAsString(first));
        assertEquals(golden("paged-cursor-recommended.txt"), first.getNextCursor());
        ScreenPlan last = plan(request(golden("paged-cursor-recommended.txt"), Recommendation.RECOMMENDED,
                null, null, null));
        assertEquals(golden("paged-page2.json"), SERVER.writeValueAsString(last));

        ScreenPlan firstOfAll = plan(request(null, null, null, null, null));
        assertEquals(golden("paged-page1-unfiltered.json"), SERVER.writeValueAsString(firstOfAll));
        assertEquals(golden("paged-cursor-unfiltered.txt"), firstOfAll.getNextCursor());
        ScreenPlan lastOfAll = plan(request(golden("paged-cursor-unfiltered.txt"), null, null, null, null));
        assertEquals(golden("paged-page2.json"), SERVER.writeValueAsString(lastOfAll));
    }

    @Test
    public void aCursorOfTheBaselineIsRefusedOnceTheScreensItWasIssuedForHaveChanged() throws Exception {
        manyScreens(205, "Same");
        FieldScreen another = screen("Another");
        Project project = project(5000, "Z", "Z", bug);
        Chain chain = chainFor(project, another, another, another);
        chain.usedBy(another, chain.screenScheme, project);
        List<Project> all = new ArrayList<Project>(projectManager.getProjects());
        all.add(project);
        when(projectManager.getProjects()).thenReturn(all);

        try {
            plan(request(golden("paged-cursor-recommended.txt"), Recommendation.RECOMMENDED, null, null, null));
            org.junit.Assert.fail("The baseline cursor is bound to the 205 screens it was issued for");
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("changed"));
        }
    }

    // AC-2: placement

    @Test
    public void everyPlacementCaseGetsItsStatusPositionsAndTarget() {
        each(
                placed("01 right after", tab(11, "Main", 0, item("summary", 0), item(ANCHOR, 10), item(FIELD, 20), item("labels", 30))),
                placed("02 one between", tab(21, "Main", 0, item(ANCHOR, 10), item("labels", 20), item(FIELD, 30))),
                placed("03 before anchor", tab(31, "Main", 0, item(FIELD, 10), item(ANCHOR, 20))),
                placed("04 other tab", tab(41, "Main", 0, item(ANCHOR, 10)), tab(42, "Details", 1, item(FIELD, 10))),
                placed("05 first no anchor", tab(51, "Main", 0, item(FIELD, 0), item("labels", 1))),
                placed("06 not first no anchor", tab(61, "Main", 0, item("labels", 0), item(FIELD, 1))),
                placed("07 second tab no anchor", tab(71, "Main", 0, item("labels", 0)), tab(72, "Details", 1, item(FIELD, 0))),
                placed("08 missing anchor present", tab(81, "Main", 0, item("labels", 0), item(ANCHOR, 5))),
                placed("09 missing no anchor", tab(91, "Main", 0, item("labels", 0)), tab(92, "Details", 1)),
                placed("10 no tabs"));

        ScreenPlan plan = anchored();

        assertEquals(10, plan.getTotal());
        assertPlaced(plan, "01 right after", PlacementStatus.OK_AFTER_ANCHOR, "11/Main/20", "11/Main/10", null, null);
        assertPlaced(plan, "02 one between", PlacementStatus.MISPLACED, "21/Main/30", "21/Main/10",
                "21 AFTER " + ANCHOR, "Main");
        assertPlaced(plan, "03 before anchor", PlacementStatus.MISPLACED, "31/Main/10", "31/Main/20",
                "31 AFTER " + ANCHOR, "Main");
        assertPlaced(plan, "04 other tab", PlacementStatus.MISPLACED, "42/Details/10", "41/Main/10",
                "41 AFTER " + ANCHOR, "Main");
        assertPlaced(plan, "05 first no anchor", PlacementStatus.OK_FIRST_NO_ANCHOR, "51/Main/0", null, null, null);
        assertPlaced(plan, "06 not first no anchor", PlacementStatus.MISPLACED, "61/Main/1", null, "61 FIRST", "Main");
        assertPlaced(plan, "07 second tab no anchor", PlacementStatus.MISPLACED, "72/Details/0", null, "71 FIRST", "Main");
        assertPlaced(plan, "08 missing anchor present", PlacementStatus.MISSING, null, "81/Main/5", "81 AFTER " + ANCHOR, "Main");
        assertPlaced(plan, "09 missing no anchor", PlacementStatus.MISSING, null, null, "91 FIRST", "Main");
        assertPlaced(plan, "10 no tabs", PlacementStatus.MISSING, null, null, null, null);
        assertTrue(candidate(plan, "10 no tabs").getReasons().contains("Screen has no tabs."));
        assertFalse(candidate(plan, "01 right after").getReasons().contains("Screen has no tabs."));
        ru.rasulov.customfields.api.dto.screen.PlacementSummary summary = plan.getSummary().getPlacement();
        assertEquals(3, summary.getMissing());
        assertEquals(1, summary.getOkAfterAnchor());
        assertEquals(1, summary.getOkFirstNoAnchor());
        assertEquals(5, summary.getMisplaced());
    }

    @Test
    public void aSystemFieldCanBeTheAnchor() {
        each(placed("after summary", tab(11, "Main", 0, item("summary", 5), item(FIELD, 6))),
                placed("not after summary", tab(21, "Main", 0, item("summary", 5), item("labels", 6), item(FIELD, 7))),
                placed("no summary", tab(31, "Main", 0, item("labels", 1))));

        ScreenPlan plan = planner.plan(field, NO_CONTEXTS, request(null, null, "summary", null, null));

        assertPlaced(plan, "after summary", PlacementStatus.OK_AFTER_ANCHOR, "11/Main/6", "11/Main/5", null, null);
        assertPlaced(plan, "not after summary", PlacementStatus.MISPLACED, "21/Main/7", "21/Main/5", "21 AFTER summary", "Main");
        assertPlaced(plan, "no summary", PlacementStatus.MISSING, null, null, "31 FIRST", "Main");
    }

    @Test
    public void theOrderIsTheNativePositionNotTheOrderJiraHandsOut() {
        FieldScreenTab second = tab(2, "Second", 1, item("labels", 0));
        FieldScreenTab first = tab(1, "First", 0, item(FIELD, 20), item(ANCHOR, 10), item("labels", 30));
        FieldScreenTab otherSecond = tab(4, "B", 1, item("labels", 0));
        FieldScreenTab otherFirst = tab(3, "A", 0, item("labels", 50), item(FIELD, 5));
        each(placed("raw order after", second, first), placed("raw tabs first-position tab", otherSecond, otherFirst),
                placed("raw tabs missing", tab(6, "Later", 1), tab(5, "Earlier", 0, item("labels", 0))));

        ScreenPlan plan = planner.plan(field, NO_CONTEXTS, request(null, null, ANCHOR, null, null));

        assertPlaced(plan, "raw order after", PlacementStatus.OK_AFTER_ANCHOR, "1/First/20", "1/First/10", null, null);
        assertPlaced(plan, "raw tabs first-position tab", PlacementStatus.OK_FIRST_NO_ANCHOR, "3/A/5", null, null, null);
        assertPlaced(plan, "raw tabs missing", PlacementStatus.MISSING, null, null, "5 FIRST", "Earlier");
    }

    @Test
    public void aFieldFoundTwiceCountsAtItsFirstPlaceByTabThenPosition() {
        each(placed("twice", tab(1, "Main", 0, item(ANCHOR, 10), item(FIELD, 20)), tab(2, "Other", 1, item(FIELD, 5))));

        assertPlaced(anchored(), "twice", PlacementStatus.OK_AFTER_ANCHOR, "1/Main/20", "1/Main/10", null, null);
    }

    @Test
    public void aLayoutThatCannotBeReadFailsTheWholeCallInsteadOfBecomingMissing() {
        FieldScreenTab broken = tab(1, "Main", 0);
        when(broken.getFieldScreenLayoutItems()).thenThrow(new IllegalStateException("layout is gone"));
        each(placed("fine", tab(2, "Main", 0, item(ANCHOR, 1), item(FIELD, 2))), placed("broken", broken));

        try {
            anchored();
            org.junit.Assert.fail("the call must fail");
        } catch (IllegalStateException expected) {
            assertEquals("layout is gone", expected.getMessage());
        }
    }

    @Test
    public void theTargetIsTheCommonPartOfAWriteTarget() {
        each(placed("after", tab(21, "Main", 0, item(ANCHOR, 10), item("labels", 20), item(FIELD, 30))),
                placed("first", tab(31, "Main", 0, item("labels", 1))));

        ScreenPlan plan = anchored();

        com.fasterxml.jackson.databind.JsonNode after = MCP.valueToTree(candidate(plan, "after").getPlacement().getTargetPlacement());
        com.fasterxml.jackson.databind.JsonNode first = MCP.valueToTree(candidate(plan, "first").getPlacement().getTargetPlacement());
        assertEquals(PLAIN.createObjectNode().put("tab", "21").put("place", "AFTER").put("anchor", ANCHOR), after);
        assertEquals(PLAIN.createObjectNode().put("tab", "31").put("place", "FIRST"), first);
    }

    @Test
    public void anAnchoredScreenCarriesAllItsKeysEvenWhenTheyAreNullAndAnUnanchoredOneNone() {
        each(placed("none", tab(1, "Main", 0, item("labels", 1))), placed("ok", tab(2, "Main", 0, item(ANCHOR, 1), item(FIELD, 2))));

        com.fasterxml.jackson.databind.JsonNode plan = MCP.valueToTree(anchored());
        for (com.fasterxml.jackson.databind.JsonNode screen : plan.get("screens")) {
            for (String key : new String[] {"fieldPlacement", "anchorPlacement", "placementStatus", "targetPlacement", "targetTabName"}) {
                assertTrue(screen.toString() + " lacks " + key, screen.has(key));
            }
            assertFalse(screen.has("placement"));
            assertFalse(screen.has("usedByExcluded"));
        }
        assertTrue(plan.get("summary").get("placement").has("okFirstNoAnchor"));
        assertFalse(plan.has("filter"));

        com.fasterxml.jackson.databind.JsonNode plain = MCP.valueToTree(plan());
        for (com.fasterxml.jackson.databind.JsonNode screen : plain.get("screens")) {
            for (String key : new String[] {"fieldPlacement", "anchorPlacement", "placementStatus", "targetPlacement",
                    "targetTabName", "usedByExcluded"}) {
                assertFalse(key, screen.has(key));
            }
        }
        assertFalse(plain.get("summary").has("placement"));
        assertFalse(plain.has("filter"));
    }

    @Test
    public void theRecommendationFilterNarrowsTheListButNotThePlacementSummary() {
        each(placed("has", tab(1, "Main", 0, item(ANCHOR, 1), item(FIELD, 2))), placed("lacks", tab(2, "Main", 0, item(ANCHOR, 1))));

        ScreenPlan plan = planner.plan(field, NO_CONTEXTS, request(null, Recommendation.RECOMMENDED, ANCHOR, null, null));

        assertEquals(2, plan.getTotal());
        assertEquals(1, plan.getScreens().size());
        assertEquals("lacks", plan.getScreens().get(0).getName());
        assertEquals(1, plan.getSummary().getPlacement().getMissing());
        assertEquals(1, plan.getSummary().getPlacement().getOkAfterAnchor());
    }

    // AC-4: the project filter

    private void filterWorld() {
        FieldScreen bugScreen = screen("Bug screen");
        FieldScreen taskScreen = screen("Task screen");
        Chain chain = new Chain(a);
        FieldScreenScheme bugScheme = chain.mapType(bug, bugScreen, bugScreen, bugScreen);
        FieldScreenScheme taskScheme = chain.mapType(task, taskScreen, taskScreen, taskScreen);
        when(issueTypeScreenSchemeManager.getIssueTypeScreenScheme(b)).thenReturn(chain.itss);
        chain.usedBy(bugScreen, bugScheme, a, b);
        chain.usedBy(taskScreen, taskScheme, a, b);
        context(false, Arrays.asList(a, b), true, null);
    }

    @Test
    public void aProjectFilterKeepsTheScreensOfThePassedPairsAndNeverHidesWhoElseUsesThem() {
        filterWorld();

        ScreenPlan plan = filtered(Arrays.asList("A"), null);

        assertEquals(2, plan.getTotal());
        assertEquals(0, plan.getFilter().getExcludedScreens());
        assertEquals(Collections.<String>emptyList(), plan.getFilter().getProjectsWithoutContext());
        for (ScreenCandidate screen : plan.getScreens()) {
            assertTrue(screen.getName(), screen.getUsedByExcluded());
            assertEquals(2, screen.getProjectsInContextTotal());
            assertEquals("A", screen.getProjectsInContext().get(0).getKey());
            assertEquals("B", screen.getProjectsInContext().get(1).getKey());
            assertEquals(1, screen.getIssueTypes().size());
        }
    }

    @Test
    public void anExclusionNamesIssueTypesByNameOrIdAndWorksWithoutProjects() {
        filterWorld();

        ScreenPlan plan = filtered(null, Arrays.asList(ex("B", "Bug", "2")));

        assertEquals(2, plan.getTotal());
        assertEquals(0, plan.getFilter().getExcludedScreens());
        for (ScreenCandidate screen : plan.getScreens()) assertTrue(screen.getName(), screen.getUsedByExcluded());
    }

    @Test
    public void aScreenOnlyUsedByExcludedPairsLeavesTheSelectionAndTheCountsFollow() {
        filterWorld();

        ScreenPlan plan = filtered(null, Arrays.asList(ex("A", "Bug"), ex("B", "1")));

        assertEquals(1, plan.getTotal());
        assertEquals(1, plan.getFilter().getExcludedScreens());
        assertEquals(1, plan.getSummary().getRecommended());
        assertEquals(Arrays.asList("Task screen"), names(plan));
        assertFalse(plan.getScreens().get(0).getUsedByExcluded());
    }

    @Test
    public void projectsAndExclusionsWorkTogetherOnPairs() {
        filterWorld();

        ScreenPlan plan = filtered(Arrays.asList("A"), Arrays.asList(ex("A", "Task")));

        assertEquals(Arrays.asList("Bug screen"), names(plan));
        assertEquals(1, plan.getFilter().getExcludedScreens());
        assertEquals(1, plan.getTotal());
        assertTrue(plan.getScreens().get(0).getUsedByExcluded());
    }

    @Test
    public void projectsOutsideTheContextOrArchivedAreReportedAsWithoutContext() {
        filterWorld();
        Project outside = project(3, "C", "Project C", bug);
        Project archived = project(4, "D", "Old", bug);
        when(archived.isArchived()).thenReturn(true);
        when(projectManager.getProjects()).thenReturn(Arrays.asList(a, b, outside, archived));
        context(false, Arrays.asList(archived), true, null);

        ScreenPlan plan = filtered(Arrays.asList("C", "D", "A"), null);

        assertEquals(Arrays.asList("C", "D"), plan.getFilter().getProjectsWithoutContext());
    }

    @Test
    public void totalSummaryAndExcludedScreensAreCountedOnTheSelectionAndRecommendationNarrowsOnlyTheList() {
        List<Project> projects = new ArrayList<Project>();
        List<String> keys = new ArrayList<String>();
        for (int i = 0; i < 15; i++) {
            Project project = project(4000 + i, "S" + i, "Project " + i, bug);
            projects.add(project);
            FieldScreen screen = screen("Screen " + i);
            if (i >= 3 && i < 10) when(screen.containsField(FIELD)).thenReturn(true);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
            if (i < 10) keys.add("S" + i);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);

        ScreenPlan plan = planner.plan(field, NO_CONTEXTS, request(null, Recommendation.RECOMMENDED, null, keys, null));

        assertEquals(10, plan.getTotal());
        assertEquals(3, plan.getSummary().getRecommended());
        assertEquals(7, plan.getSummary().getAlreadyPresent());
        assertEquals(5, plan.getFilter().getExcludedScreens());
        assertEquals(3, plan.getScreens().size());
        for (ScreenCandidate screen : plan.getScreens()) assertEquals(Recommendation.RECOMMENDED, screen.getRecommendation());
        assertTrue("as before, truncated says total is more than the list, whatever the reason", plan.isTruncated());
        assertEquals(null, plan.getNextCursor());
    }

    @Test
    public void aFilterNamingSomethingThatIsNotThereIsRefusedWithTheValueInTheMessage() {
        filterWorld();
        assertRefused(Arrays.asList("ZZZ"), null, "ZZZ");
        assertRefused(Arrays.asList("a"), null, "'a'");
        assertRefused(null, Arrays.asList(ex("ZZZ", "Bug")), "ZZZ");
        assertRefused(null, Arrays.asList(ex("a", "Bug")), "'a'");
        assertRefused(null, Arrays.asList(ex("A", "Epic")), "Epic");
        assertRefused(null, Arrays.asList(ex("A", "bug")), "'bug'");
        assertRefused(null, Arrays.asList(ex("A", "Bug", "999")), "999");
    }

    private void assertRefused(List<String> projects, List<ScreenExclusion> exclude, String mention) {
        try {
            filtered(projects, exclude);
            org.junit.Assert.fail("must be refused: " + mention);
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(mention));
        }
    }

    // AC-5: pages

    private List<FieldScreenTab> placedMany(int count) {
        List<Project> projects = new ArrayList<Project>();
        List<FieldScreenTab> tabs = new ArrayList<FieldScreenTab>();
        for (int i = 0; i < count; i++) {
            Project project = project(1000 + i, "P" + i, "Project " + i, bug);
            projects.add(project);
            FieldScreenTab main = tab(5000 + i, "Main", 0, item(ANCHOR, 10), item(FIELD, 20), item("labels", 30),
                    item("components", 40));
            tabs.add(main);
            FieldScreen screen = placed("Same", main);
            Chain chain = chainFor(project, screen, screen, screen);
            chain.usedBy(screen, chain.screenScheme, project);
        }
        when(projectManager.getProjects()).thenReturn(projects);
        context(true, null, true, null);
        return tabs;
    }

    private void relayout(FieldScreenTab tab, FieldScreenLayoutItem... items) {
        when(tab.getFieldScreenLayoutItems()).thenReturn(Arrays.asList(items));
    }

    @Test
    public void anAnchoredPlanPagesAndItsSummaryCoversTheWholeSelection() {
        placedMany(205);

        ScreenPlan first = anchored();

        assertEquals(205, first.getTotal());
        assertEquals(200, first.getScreens().size());
        assertEquals(205, first.getSummary().getPlacement().getOkAfterAnchor());
        ScreenPlan last = planner.plan(field, NO_CONTEXTS, request(first.getNextCursor(), null, ANCHOR, null, null));
        assertEquals(5, last.getScreens().size());
        assertEquals(null, last.getNextCursor());
        assertEquals(PlacementStatus.OK_AFTER_ANCHOR, last.getScreens().get(4).getPlacement().getPlacementStatus());
    }

    @Test
    public void aMovedFieldOrAFieldInsertedBetweenRestartsTheAnchoredPages() {
        List<FieldScreenTab> tabs = placedMany(205);
        String cursor = anchored().getNextCursor();
        FieldScreenTab last = tabs.get(204);

        relayout(last, item(ANCHOR, 10), item("labels", 15), item(FIELD, 20), item("components", 40));
        assertInvalidAnchored(cursor);
        relayout(last, item(FIELD, 5), item(ANCHOR, 10), item("labels", 30), item("components", 40));
        assertInvalidAnchored(cursor);
        relayout(last, item(ANCHOR, 10), item(FIELD, 20), item("labels", 30), item("components", 40));
        assertEquals(5, planner.plan(field, NO_CONTEXTS, request(cursor, null, ANCHOR, null, null)).getScreens().size());
    }

    private void assertInvalidAnchored(String cursor) {
        try {
            planner.plan(field, NO_CONTEXTS, request(cursor, null, ANCHOR, null, null));
            org.junit.Assert.fail("Continuation must be rejected");
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Screen selection changed"));
        }
    }

    @Test
    public void swappingTwoForeignFieldsBelowTheFieldAndAnchorDoesNotInvalidateTheAnchoredPages() {
        List<FieldScreenTab> tabs = placedMany(205);
        String cursor = anchored().getNextCursor();

        relayout(tabs.get(204), item(ANCHOR, 10), item(FIELD, 20), item("components", 30), item("labels", 40));
        relayout(tabs.get(203), item(ANCHOR, 10), item(FIELD, 20), item("components", 30), item("labels", 40));

        ScreenPlan last = planner.plan(field, NO_CONTEXTS, request(cursor, null, ANCHOR, null, null));
        assertEquals(5, last.getScreens().size());
    }

    @Test
    public void withoutAnchorForeignReorderingIsInvisibleAndTheLayoutIsNeverRead() {
        List<FieldScreenTab> tabs = placedMany(205);
        ScreenPlan first = filtered(null, null);
        relayout(tabs.get(204), item("labels", 5), item(FIELD, 20), item(ANCHOR, 10));

        ScreenPlan last = planner.plan(field, NO_CONTEXTS, request(first.getNextCursor(), null, null, null, null));

        assertEquals(5, last.getScreens().size());
        for (FieldScreenTab each : tabs) verify(each, org.mockito.Mockito.never()).getFieldScreenLayoutItems();
    }

    @Test
    public void aCursorBelongsToItsAnchorAndItsFilter() {
        manyScreens(205, "Same");
        List<ScreenExclusion> one = Arrays.asList(ex("P0", "Bug"));
        ScreenPlan first = planner.plan(field, NO_CONTEXTS, request(null, null, ANCHOR, null, one));
        assertEquals(204, first.getTotal());
        assertEquals(200, first.getScreens().size());
        String cursor = first.getNextCursor();

        assertEquals(4, planner.plan(field, NO_CONTEXTS, request(cursor, null, ANCHOR, null, one)).getScreens().size());
        assertRestart(request(cursor, null, ANCHOR, null, null));
        assertRestart(request(cursor, null, null, null, one));
        assertRestart(request(cursor, null, "summary", null, one));
        assertRestart(request(cursor, null, ANCHOR, null, Arrays.asList(ex("P1", "Bug"))));
        assertRestart(request(cursor, null, ANCHOR, Arrays.asList("P0"), one));
        String plainCursor = plan(request(null, null, null, null, null)).getNextCursor();
        assertRestart(request(plainCursor, null, ANCHOR, null, null));
        assertRestart(request(plainCursor, null, null, null, one));
    }

    private void assertRestart(ScreenPlanRequest request) {
        try {
            planner.plan(field, NO_CONTEXTS, request);
            org.junit.Assert.fail("Continuation must be rejected");
        } catch (ru.rasulov.common.api.exception.InvalidRequestException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Restart without cursor"));
        }
    }

    @Test
    public void theCursorStaysShortWithTheLargestFilter() {
        List<String> projects = new ArrayList<String>();
        List<ScreenExclusion> exclude = new ArrayList<ScreenExclusion>();
        for (int i = 0; i < Limits.MAX_PLAN_PROJECTS; i++) projects.add("PROJECTKEY" + i);
        for (int i = 0; i < Limits.MAX_PLAN_EXCLUSIONS; i++) {
            List<String> types = new ArrayList<String>();
            for (int t = 0; t < Limits.MAX_PLAN_EXCLUDED_TYPES; t++) types.add("Issue type number " + i + "-" + t);
            exclude.add(new ScreenExclusion("PROJECTKEY" + i, types));
        }
        String cursor = ScreenPlanCursor.next("customfield_123456", Recommendation.RECOMMENDED,
                ScreenPlanCursor.scope(request(null, Recommendation.RECOMMENDED, "customfield_123457", projects, exclude)),
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", Long.MAX_VALUE);

        assertTrue(String.valueOf(cursor.length()), cursor.length() <= 512);
    }
}
