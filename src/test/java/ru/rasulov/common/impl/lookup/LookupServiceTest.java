package ru.rasulov.common.impl.lookup;

import com.atlassian.jira.issue.issuetype.IssueType;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.project.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.LookupLimits;
import ru.rasulov.common.api.dto.IssueTypeListResponse;
import ru.rasulov.common.api.dto.IssueTypeResponse;
import ru.rasulov.common.api.dto.ProjectListResponse;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.customfields.impl.JiraMocks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.when;
import static ru.rasulov.customfields.impl.JiraMocks.issueType;
import static ru.rasulov.customfields.impl.JiraMocks.project;

/** What the caller sees when it looks up projects and issue types to name them in a context. */
public class LookupServiceTest {

    private JiraMocks.Wiring w;

    @Before
    public void setUp() {
        w = new JiraMocks.Wiring();
    }

    // --- projects ----------------------------------------------------------------------------------------------

    @Test
    public void projectsAreFilteredByKeyOrNameIgnoringCaseAndSortedByKey() {
        IssueType bug = issueType("10004", "Bug", false);
        Project shop = project(2, "SHOP", "Webshop", bug);
        Project pay = project(1, "PAY", "Payments", bug, issueType("10002", "Task", false));
        Project hr = project(3, "HRX", "People and payroll");
        when(w.projectManager.getProjects()).thenReturn(Arrays.asList(shop, pay, hr));

        ProjectListResponse byName = w.lookup.listProjects("pay", null);
        ProjectListResponse exact = w.lookup.listProjects("Payments", null);
        ProjectListResponse all = w.lookup.listProjects(null, null);

        assertEquals(2, byName.getTotal());
        assertEquals("HRX", byName.getProjects().get(0).getKey());
        assertEquals("PAY", byName.getProjects().get(1).getKey());
        assertFalse(byName.getProjects().get(1).isIssueTypesIncluded());
        assertEquals(2, byName.getProjects().get(1).getIssueTypesTotal());
        assertTrue(byName.getProjects().get(1).getIssueTypes().isEmpty());
        assertTrue(exact.getProjects().get(0).isIssueTypesIncluded());
        assertEquals(Arrays.asList("Bug", "Task"), exact.getProjects().get(0).getIssueTypes());
        assertEquals(Arrays.asList("HRX", "PAY", "SHOP"), keys(all));
    }

    @Test
    public void oneProjectSuppliesBothActualTypeNamesAndTheirTranslations() {
        IssueType bug = issueType("10004", "Bug", false);
        IssueType task = issueType("10002", "Task", false);
        IssueType epic = issueType("10005", "Epic", false);
        when(bug.getNameTranslation()).thenReturn("Ошибка");
        when(task.getNameTranslation()).thenReturn("Задача");
        when(epic.getNameTranslation()).thenReturn("Epic");
        Project linuxApp = project(1, "LINUXAPP", "Linux app", task, bug, epic);
        Project linuxOs = project(2, "LINUXOS", "Linux OS", bug);
        when(w.projectManager.getProjects()).thenReturn(Arrays.asList(linuxApp, linuxOs));

        ObjectMapper json = new ObjectMapper();
        JsonNode project = json.valueToTree(w.lookup.listProjects("LINUXAPP", null).getProjects().get(0));
        assertTrue(project.path("issueTypesIncluded").asBoolean());
        assertEquals(json.valueToTree(Arrays.asList("Bug", "Epic", "Task")), project.path("issueTypes"));
        assertEquals("Ошибка", project.path("issueTypeTranslations").path("Bug").asText());
        assertEquals("Задача", project.path("issueTypeTranslations").path("Task").asText());
        assertFalse(project.path("issueTypeTranslations").has("Epic"));
        JsonNode ambiguous = json.valueToTree(w.lookup.listProjects("Linux", 1).getProjects().get(0));
        assertFalse(ambiguous.has("issueTypeTranslations"));
    }

    @Test
    public void archivedProjectsAreNotListed() {
        Project archived = project(3, "OLD", "Old system");
        when(archived.isArchived()).thenReturn(true);
        Project active = project(1, "PAY", "Payments");
        when(w.projectManager.getProjects()).thenReturn(Arrays.asList(active, archived));

        ProjectListResponse all = w.lookup.listProjects(null, null);

        assertEquals(1, all.getTotal());
        assertEquals(Arrays.asList("PAY"), keys(all));
    }

    @Test
    public void theListIsCutToTheLimitButTotalStillCountsEveryMatch() {
        List<Project> many = new ArrayList<Project>();
        for (int i = 0; i < 150; i++) {
            many.add(project(i, String.format("P%03d", i), "Project " + i));
        }
        when(w.projectManager.getProjects()).thenReturn(many);

        ProjectListResponse byDefault = w.lookup.listProjects(null, null);
        ProjectListResponse three = w.lookup.listProjects(null, 3);
        ProjectListResponse tooMany = w.lookup.listProjects(null, 100000);
        ProjectListResponse nonsense = w.lookup.listProjects(null, 0);

        assertEquals(150, byDefault.getTotal());
        assertEquals(LookupLimits.DEFAULT_PROJECT_LIST_SIZE, byDefault.getProjects().size());
        assertEquals(3, three.getProjects().size());
        assertEquals(LookupLimits.MAX_PROJECT_LIST_SIZE, tooMany.getProjects().size());
        assertEquals(LookupLimits.DEFAULT_PROJECT_LIST_SIZE, nonsense.getProjects().size());
    }

    // --- issue types -------------------------------------------------------------------------------------------

    @Test
    public void issueTypesAreSortedByNameAndSubtasksAreMarked() {
        char[] longText = new char[500];
        Arrays.fill(longText, 'x');
        IssueType task = issueType("10002", "task", false);
        when(task.getDescription()).thenReturn(new String(longText));
        IssueType subtask = issueType("10003", "Sub-task", true);
        IssueType bug = issueType("10004", "Bug", false);
        when(w.issueTypeManager.getIssueTypes()).thenReturn(Arrays.asList(task, subtask, bug));

        IssueTypeListResponse response = w.lookup.listIssueTypes(null, null);
        List<IssueTypeResponse> types = response.getIssueTypes();

        assertEquals(3, response.getTotal());
        assertEquals("Bug", types.get(0).getName());
        assertEquals("Sub-task", types.get(1).getName());
        assertTrue(types.get(1).isSubtask());
        assertEquals("task", types.get(2).getName());
        assertFalse(types.get(2).isSubtask());
        assertEquals(200, types.get(2).getDescription().length());
        assertEquals("", types.get(0).getDescription());
    }

    @Test
    public void issueTypeSearchIsFilteredAndBoundedButReportsEveryMatch() {
        List<IssueType> many = new ArrayList<IssueType>();
        for (int i = 0; i < 300; i++) {
            many.add(issueType(String.valueOf(10000 + i), String.format("Type %03d", i), false));
        }
        when(w.issueTypeManager.getIssueTypes()).thenReturn(many);

        IssueTypeListResponse byDefault = w.lookup.listIssueTypes(null, null);
        IssueTypeListResponse filtered = w.lookup.listIssueTypes("type 29", 3);
        IssueTypeListResponse tooMany = w.lookup.listIssueTypes(null, 100000);

        assertEquals(300, byDefault.getTotal());
        assertEquals(LookupLimits.DEFAULT_REFERENCE_LIST_SIZE, byDefault.getIssueTypes().size());
        assertEquals(10, filtered.getTotal());
        assertEquals(3, filtered.getIssueTypes().size());
        assertEquals("Type 290", filtered.getIssueTypes().get(0).getName());
        assertEquals(LookupLimits.MAX_REFERENCE_LIST_SIZE, tooMany.getIssueTypes().size());
    }

    @Test
    public void russianQueriesFindActualTypesByLocalizedNameOrDescription() {
        IssueType task = issueType("10002", "Task", false);
        IssueType bug = issueType("10004", "Bug", false);
        when(task.getNameTranslation()).thenReturn("Задача");
        when(bug.getNameTranslation()).thenReturn("Ошибка");
        when(bug.getDescription()).thenReturn("A software defect.");
        when(bug.getDescTranslation()).thenReturn("Дефект программы.");
        when(w.issueTypeManager.getIssueTypes()).thenReturn(Arrays.asList(task, bug));

        IssueTypeListResponse tasks = w.lookup.listIssueTypes("Задача", null);
        assertEquals(1, tasks.getTotal());
        assertEquals("Task", tasks.getIssueTypes().get(0).getName());
        assertEquals("Задача", tasks.getIssueTypes().get(0).getTranslatedName());
        ObjectMapper json = new ObjectMapper();
        for (String query : Arrays.asList("Ошибка", "  ШИБК  ", "дЕФЕКТ", "BUG", "software defect", "10004")) {
            IssueTypeListResponse bugs = w.lookup.listIssueTypes(query, null);
            assertEquals(query, 1, bugs.getTotal());
            JsonNode match = json.valueToTree(bugs.getIssueTypes().get(0));
            assertEquals("10004", match.path("id").asText());
            assertEquals("Bug", match.path("name").asText());
            assertEquals("Ошибка", match.path("translatedName").asText());
            assertEquals("A software defect.", match.path("description").asText());
            assertEquals("Дефект программы.", match.path("translatedDescription").asText());
        }
    }

    // --- who may look ------------------------------------------------------------------------------------------

    @Test
    public void onlyAdministratorsMayLookUpProjectsAndIssueTypes() {
        when(w.permissions.hasPermission(GlobalPermissionKey.ADMINISTER, w.admin)).thenReturn(false);

        try {
            w.lookup.listProjects(null, null);
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertFalse(expected.isAnonymous());
        }
        try {
            w.lookup.listIssueTypes(null, null);
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertFalse(expected.isAnonymous());
        }
    }

    private static List<String> keys(ProjectListResponse response) {
        List<String> keys = new ArrayList<String>();
        for (ru.rasulov.common.api.dto.ProjectResponse project : response.getProjects()) {
            keys.add(project.getKey());
        }
        return keys;
    }
}
