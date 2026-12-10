package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.user.ApplicationUser;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import ru.rasulov.common.impl.ActionPlanStore;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.screens.api.dto.CreateScreenSchemeRequest;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.ErrorCode;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Resolution;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Row;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Source;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Status;

import java.util.*;
import java.util.function.Supplier;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Real planner/writer/executor over the in-memory model of {@link ScreenSchemeCreateWorld}: AC-1 .. AC-5 of LOCAL-019. */
public class ScreenSchemeCreatorImplTest {
    private final ScreenSchemeCreateWorld world = new ScreenSchemeCreateWorld();
    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final NamedLock lock = mock(NamedLock.class);
    private final ActionPlanStore plans = mock(ActionPlanStore.class);
    private final ApplicationUser admin = mock(ApplicationUser.class);
    private final ApplicationUser other = mock(ApplicationUser.class);
    private final Map<String, ActionPlanStore.Plan> savedPlans = new HashMap<String, ActionPlanStore.Plan>();
    private final Map<String, String> planActors = new HashMap<String, String>();
    private ScreenSchemeCreatorImpl service;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() {
        when(admin.getKey()).thenReturn("admin"); when(other.getKey()).thenReturn("other");
        when(guard.requireAdministrator()).thenReturn(admin);
        when(lock.run(anyString(), anyString(), any())).thenAnswer(call -> ((Supplier<Object>) call.getArgument(2)).get());
        when(plans.issue(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            String id = "plan-" + world.sequence.incrementAndGet();
            ActionPlanStore.Plan plan = new ActionPlanStore.Plan(id, call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), Long.MAX_VALUE);
            savedPlans.put(id, plan); planActors.put(id, call.getArgument(1)); return plan;
        });
        when(plans.find(anyString(), anyString(), anyString())).thenAnswer(call -> {
            String id = call.getArgument(2); return Objects.equals(planActors.get(id), call.getArgument(1)) ? savedPlans.get(id) : null;
        });
        doAnswer(call -> { savedPlans.remove(call.getArgument(0)); return null; }).when(plans).remove(anyString());
        service = new ScreenSchemeCreatorImpl(guard, lock, new ScreenSchemeCreatePlanner(world.fields, world.screenManager, world.codec),
                new ScreenSchemeCreateWriter(world.factory, world.fields, world.tops), new PreviewPlanExecutor(plans, world.codec));
    }

    // ---- AC-1: preview -------------------------------------------------------------------------------------

    @Test
    public void previewShowsTheSavedNameDescriptionAndEveryOperationWithItsScreenAndSource() {
        CreateScreenSchemeResponse preview = service.create(request("  HRX Vacation  ", "Vacation screens",
                screens("DEFAULT", "Default screen", "CREATE", "2")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertTrue(preview.isDryRun());
        assertNull(preview.getErrorCode());
        assertTrue(preview.getPlanId() != null && preview.getExpiresAt() != null);
        assertEquals("the name as it will be saved", "HRX Vacation", preview.getName());
        assertEquals("Vacation screens", preview.getDescription());
        assertEquals(Arrays.asList("DEFAULT", "CREATE", "EDIT", "VIEW"), operations(preview));
        Row def = preview.getRows().get(0), create = preview.getRows().get(1), edit = preview.getRows().get(2), view = preview.getRows().get(3);
        assertEquals(Source.EXPLICIT, def.getSource()); assertEquals(Resolution.BY_NAME, def.getResolvedBy());
        assertEquals(Long.valueOf(1), def.getScreen().getId()); assertEquals("Default screen", def.getScreen().getName());
        assertEquals(Source.EXPLICIT, create.getSource()); assertEquals(Resolution.BY_ID, create.getResolvedBy());
        assertEquals(Long.valueOf(2), create.getScreen().getId()); assertEquals("Create screen", create.getScreen().getName());
        for (Row row : Arrays.asList(edit, view)) {
            assertEquals(row.getOperation(), Source.VIA_DEFAULT, row.getSource());
            assertNull(row.getResolvedBy());
            assertEquals("Jira takes the DEFAULT screen", Long.valueOf(1), row.getScreen().getId());
            assertEquals("Default screen", row.getScreen().getName());
        }
        assertEquals(1, preview.getWarnings().size());
        assertEquals("NOT_ASSIGNED", preview.getWarnings().get(0).getCode());
        assertTrue(preview.getWarnings().get(0).getMessage(), preview.getWarnings().get(0).getMessage().contains("set_issue_type_screen_scheme_mappings"));
        assertEquals("a preview writes nothing", Collections.<String>emptyList(), world.calls);
        assertEquals(1, world.storedCount());
    }

    @Test
    public void descriptionIsOptionalAndAnAllExplicitRequestHasNoViaDefaultRow() {
        CreateScreenSchemeResponse preview = service.create(request("All rows", null,
                screens("DEFAULT", "1", "CREATE", "2", "EDIT", "3", "VIEW", "4")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertNull(preview.getDescription());
        for (Row row : preview.getRows()) assertEquals(Source.EXPLICIT, row.getSource());
        assertEquals(Arrays.asList(1L, 2L, 3L, 4L), screenIds(preview));
    }

    @Test
    public void aCreateScreenEqualToDefaultStaysAnExplicitRowAsRequested() {
        CreateScreenSchemeResponse preview = service.create(request("Same", null, screens("DEFAULT", "1", "CREATE", "Default screen")));
        assertEquals(Source.EXPLICIT, preview.getRows().get(1).getSource());
        assertEquals(Source.VIA_DEFAULT, preview.getRows().get(2).getSource());
        CreateScreenSchemeResponse result = apply(preview);
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        Map<String, Long> expected = new TreeMap<String, Long>();
        expected.put("DEFAULT", 1L); expected.put("CREATE", 1L);
        assertEquals("the CREATE row is stored although it equals DEFAULT", expected, ScreenSchemeCreateWorld.table(world.created()));
    }

    // ---- AC-2: validation, no plan and no write ------------------------------------------------------------

    @Test
    public void aNameThatIsBlankTooLongOrHasControlCharactersIsAValidationErrorWithoutPlanOrWrite() {
        for (String name : Arrays.asList(null, "", "   ", repeat('n', 256), " " + repeat('n', 256) + " ", "a\u0007b", "a\nb", "tab\there")) {
            CreateScreenSchemeResponse response = service.create(request(name, null, screens("DEFAULT", "1")));
            assertInvalid(response, ErrorCode.VALIDATION_ERROR, String.valueOf(name));
        }
        assertTrue(savedPlans.isEmpty());
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aNameOfExactlyThe255AllowedCharactersAfterTrimIsAccepted() {
        CreateScreenSchemeResponse preview = service.create(request("  " + repeat('n', 255) + "  ", null, screens("DEFAULT", "1")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertEquals(repeat('n', 255), preview.getName());
    }

    @Test
    public void aDescriptionOver255CharactersOrWithControlCharactersIsAValidationError() {
        for (String description : Arrays.asList(repeat('d', 256), "line1\nline2", "bell\u0007")) {
            assertInvalid(service.create(request("Name", description, screens("DEFAULT", "1"))), ErrorCode.VALIDATION_ERROR, "description");
        }
        CreateScreenSchemeResponse longest = service.create(request("Name", repeat('d', 255), screens("DEFAULT", "1")));
        assertEquals(longest.getMessage(), Status.WOULD_CREATE, longest.getStatus());
        assertTrue(savedPlans.size() == 1);
    }

    @Test
    public void aNameEqualToAnExistingSchemeIsNameTakenWithTheOccupyingIdAndNoSuffix() {
        for (String name : Arrays.asList("Vacation Scheme", "  Vacation Scheme  ")) {
            CreateScreenSchemeResponse response = service.create(request(name, null, screens("DEFAULT", "1")));
            assertInvalid(response, ErrorCode.NAME_TAKEN, name);
            assertEquals(Long.valueOf(30), response.getExistingScreenSchemeId());
            assertTrue(response.getMessage(), response.getMessage().contains("Vacation Scheme"));
        }
        assertTrue(savedPlans.isEmpty());
    }

    @Test
    public void aNameThatDiffersOnlyInCaseIsAllowedAndSavedAsDictated() {
        CreateScreenSchemeResponse preview = service.create(request("vacation scheme", null, screens("DEFAULT", "1")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertEquals("vacation scheme", preview.getName());
        CreateScreenSchemeResponse result = apply(preview);
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        assertEquals("vacation scheme", world.created().getName());
        assertEquals("the existing scheme is untouched", "Vacation Scheme", world.find(30L).getName());
    }

    @Test
    public void aMissingDefaultRowIsDefaultRowRequired() {
        assertInvalid(service.create(request("N", null, null)), ErrorCode.DEFAULT_ROW_REQUIRED, "screens null");
        assertInvalid(service.create(request("N", null, new LinkedHashMap<String, String>())), ErrorCode.DEFAULT_ROW_REQUIRED, "screens empty");
        assertInvalid(service.create(request("N", null, screens("CREATE", "2"))), ErrorCode.DEFAULT_ROW_REQUIRED, "only CREATE");
        assertInvalid(service.create(request("N", null, screens("DEFAULT", ""))), ErrorCode.DEFAULT_ROW_REQUIRED, "blank DEFAULT");
        assertTrue(savedPlans.isEmpty());
    }

    @Test
    public void anUnknownOperationKeyOrABlankScreenReferenceIsAValidationError() {
        assertInvalid(service.create(request("N", null, screens("DEFAULT", "1", "TRANSITION", "2"))), ErrorCode.VALIDATION_ERROR, "TRANSITION");
        assertInvalid(service.create(request("N", null, screens("DEFAULT", "1", "create", "2"))), ErrorCode.VALIDATION_ERROR, "create");
        assertInvalid(service.create(request("N", null, screens("DEFAULT", "1", "EDIT", "  "))), ErrorCode.VALIDATION_ERROR, "blank EDIT");
        assertTrue(savedPlans.isEmpty());
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aNonAdministratorIsRefusedByTheGuardBeforeAnythingIsReadOrWritten() {
        when(guard.requireAdministrator()).thenThrow(new IllegalStateException("administrator required"));
        try { service.create(request("N", null, screens("DEFAULT", "1"))); fail("preview"); }
        catch (IllegalStateException expected) { assertEquals("administrator required", expected.getMessage()); }
        try { service.create(new CreateScreenSchemeRequest(false, null, null, null, "plan-1")); fail("apply"); }
        catch (IllegalStateException expected) { assertEquals("administrator required", expected.getMessage()); }
        verifyNoInteractions(world.fields, world.screenManager, world.tops, lock, plans);
    }

    @Test
    public void aScreenReferenceOfDigitsThatIsAnIdSelectsByIdAndNeverChecksNames() {
        CreateScreenSchemeResponse preview = service.create(request("By id", null, screens("DEFAULT", "100")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertEquals(Resolution.BY_ID, preview.getRows().get(0).getResolvedBy());
        assertEquals("screen 100, not the screen named '100'", Long.valueOf(100), preview.getRows().get(0).getScreen().getId());
        assertEquals("Hundred", preview.getRows().get(0).getScreen().getName());
    }

    @Test
    public void aScreenReferenceThatIsNotAnIdIsFoundByNameWithoutRegardToCase() {
        CreateScreenSchemeResponse preview = service.create(request("By name", null,
                screens("DEFAULT", "8", "CREATE", "hundred", "EDIT", "EDIT SCREEN")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        assertEquals("digits that are not an id are a name", Long.valueOf(6), preview.getRows().get(0).getScreen().getId());
        assertEquals(Resolution.BY_NAME, preview.getRows().get(0).getResolvedBy());
        assertEquals(Long.valueOf(100), preview.getRows().get(1).getScreen().getId());
        assertEquals(Resolution.BY_NAME, preview.getRows().get(1).getResolvedBy());
        assertEquals(Long.valueOf(3), preview.getRows().get(2).getScreen().getId());
    }

    @Test
    public void severalScreensWithTheNameAreAmbiguousAndListTheirIds() {
        CreateScreenSchemeResponse response = service.create(request("N", null, screens("DEFAULT", "1", "VIEW", "Twin")));
        assertInvalid(response, ErrorCode.SCREEN_AMBIGUOUS, "Twin");
        assertTrue(response.getMessage(), response.getMessage().contains("20") && response.getMessage().contains("21")
                && response.getMessage().contains("VIEW"));
    }

    @Test
    public void aScreenThatCannotBeFoundIsScreenNotFoundForAnIdALongNumberAndANonPositiveNumber() {
        for (String reference : Arrays.asList("No such screen", "999", "0", "-5", "99999999999999999999")) {
            CreateScreenSchemeResponse response = service.create(request("N", null, screens("DEFAULT", "1", "EDIT", reference)));
            assertInvalid(response, ErrorCode.SCREEN_NOT_FOUND, reference);
            assertTrue(response.getMessage(), response.getMessage().contains("EDIT"));
        }
    }

    @Test
    public void theModeIsCheckedFirstPreviewTakesNoPlanIdAndApplyTakesOnlyThePlanId() {
        assertInvalid(service.create(new CreateScreenSchemeRequest(null, "N", null, screens("DEFAULT", "1"), null)), ErrorCode.VALIDATION_ERROR, "dryRun null");
        assertInvalid(service.create(new CreateScreenSchemeRequest(true, "N", null, screens("DEFAULT", "1"), "plan-x")), ErrorCode.VALIDATION_ERROR, "preview with planId");
        assertInvalid(service.create(new CreateScreenSchemeRequest(false, null, null, null, null)), ErrorCode.VALIDATION_ERROR, "apply without planId");
        assertInvalid(service.create(new CreateScreenSchemeRequest(false, null, null, null, "  ")), ErrorCode.VALIDATION_ERROR, "apply blank planId");
        assertInvalid(service.create(new CreateScreenSchemeRequest(false, "N", null, null, "plan-x")), ErrorCode.VALIDATION_ERROR, "apply with name");
        assertInvalid(service.create(new CreateScreenSchemeRequest(false, null, "d", null, "plan-x")), ErrorCode.VALIDATION_ERROR, "apply with description");
        assertInvalid(service.create(new CreateScreenSchemeRequest(false, null, null, screens("DEFAULT", "1"), "plan-x")), ErrorCode.VALIDATION_ERROR, "apply with screens");
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void anUnreadableJiraAtPreviewIsAJiraErrorWithoutPlan() {
        when(world.screenManager.getFieldScreens()).thenThrow(new IllegalStateException("db down"));
        CreateScreenSchemeResponse response = service.create(request("N", null, screens("DEFAULT", "Default screen")));
        assertInvalid(response, ErrorCode.JIRA_ERROR, "db down");
        assertTrue(savedPlans.isEmpty());
    }

    // ---- AC-3: apply ---------------------------------------------------------------------------------------

    @Test
    public void applyCreatesTheSchemeUnderTheLockWritesDefaultFirstThenRefreshesAndRereadsById() {
        CreateScreenSchemeResponse preview = service.create(request("HRX Vacation", "Vacation screens",
                screens("VIEW", "4", "EDIT", "Edit screen", "CREATE", "2", "DEFAULT", "Default screen")));
        CreateScreenSchemeResponse result = apply(preview);
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        assertFalse(result.isDryRun());
        assertNull(result.getErrorCode());
        assertNull(result.getPlanId());
        assertEquals(Boolean.TRUE, result.getReadBack());
        FieldScreenScheme created = world.created();
        assertEquals(created.getId(), result.getScreenSchemeId());
        assertEquals("HRX Vacation", result.getName()); assertEquals("HRX Vacation", created.getName());
        assertEquals("Vacation screens", result.getDescription()); assertEquals("Vacation screens", created.getDescription());
        assertEquals(Arrays.asList("DEFAULT", "CREATE", "EDIT", "VIEW"), operations(result));
        assertEquals(Arrays.asList("createScheme HRX Vacation", "createItem " + created.getId() + " DEFAULT",
                "createItem " + created.getId() + " CREATE", "createItem " + created.getId() + " EDIT",
                "createItem " + created.getId() + " VIEW"), world.calls);
        Map<String, Long> expected = new TreeMap<String, Long>();
        expected.put("DEFAULT", 1L); expected.put("CREATE", 2L); expected.put("EDIT", 3L); expected.put("VIEW", 4L);
        assertEquals(expected, ScreenSchemeCreateWorld.table(created));
        assertEquals("NOT_ASSIGNED", result.getWarnings().get(0).getCode());
        assertEquals("the scheme is connected to nothing", Collections.<Long>emptyList(), result.getIssueTypeScreenSchemeIds());
        verify(lock).run(eq(ScreenSchemeServiceImpl.LOCK_NAME), anyString(), any());
        InOrder order = inOrder(world.fields);
        order.verify(world.fields).createFieldScreenScheme(any());
        order.verify(world.fields, times(4)).createFieldScreenSchemeItem(any());
        order.verify(world.fields, atLeastOnce()).refresh();
        order.verify(world.fields, atLeastOnce()).getFieldScreenScheme(created.getId());
    }

    @Test
    public void onlyTheRequestedRowsAreStoredAndNothingElseIsTouched() {
        CreateScreenSchemeResponse result = apply(service.create(request("Only default", null, screens("DEFAULT", "1"))));
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        assertEquals(Collections.singletonMap("DEFAULT", 1L), ScreenSchemeCreateWorld.table(world.created()));
        assertEquals(2, world.storedCount());
        assertEquals(Collections.singletonMap("DEFAULT", 1L), ScreenSchemeCreateWorld.table(world.vacation));
        verify(world.fields, never()).updateFieldScreenScheme(any());
        verify(world.fields, never()).removeFieldScreenScheme(any());
        verify(world.fields, never()).updateFieldScreenSchemeItem(any());
        verify(world.tops, never()).createIssueTypeScreenScheme(any());
        verify(world.tops, never()).createIssueTypeScreenSchemeEntity(any());
        verify(world.tops, never()).updateIssueTypeScreenSchemeEntity(any());
        verify(world.tops, never()).addSchemeAssociation(any(com.atlassian.jira.project.Project.class), any());
        assertEquals(1, world.someTop.getEntities().size());
    }

    @Test
    public void aPlanIsSingleUseAndAnotherActorCannotApplyIt() {
        CreateScreenSchemeResponse preview = service.create(request("Once", null, screens("DEFAULT", "1")));
        assertEquals(Status.CREATED, apply(preview).getStatus());
        int writes = world.calls.size();
        assertStale(apply(preview));
        assertEquals("a consumed plan writes nothing", writes, world.calls.size());

        CreateScreenSchemeResponse foreign = service.create(request("Foreign", null, screens("DEFAULT", "1")));
        when(guard.requireAdministrator()).thenReturn(other);
        assertStale(apply(foreign));
        assertEquals(writes, world.calls.size());
    }

    // ---- AC-4: stale preview, one test per source ------------------------------------------------------------

    @Test
    public void aSchemeWithExactlyTheSameNameThatAppearedMakesThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Race", null, screens("DEFAULT", "1")));
        world.addScheme(77, "Race");
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aSchemeWhoseNameDiffersOnlyInCaseDoesNotMakeThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Race", null, screens("DEFAULT", "1")));
        world.addScheme(77, "RACE");
        assertEquals(Status.CREATED, apply(preview).getStatus());
    }

    @Test
    public void aScreenSelectedByIdThatWasDeletedMakesThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Gone by id", null, screens("DEFAULT", "1", "CREATE", "2")));
        world.deleteScreen(2);
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aScreenSelectedByIdThatWasRenamedMakesThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Renamed by id", null, screens("DEFAULT", "1", "CREATE", "2")));
        world.renameScreen(2, "Create screen v2");
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aScreenSelectedByNameThatWasDeletedMakesThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Gone by name", null, screens("DEFAULT", "Default screen", "EDIT", "Edit screen")));
        world.deleteScreen(3);
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aScreenSelectedByNameThatWasRenamedMakesThePreviewStale() {
        CreateScreenSchemeResponse preview = service.create(request("Renamed by name", null, screens("DEFAULT", "Default screen", "EDIT", "Edit screen")));
        world.renameScreen(3, "Edit screen v2");
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aNewScreenWithTheSameNameMakesAChoiceByNameStaleWithoutRegardToCase() {
        CreateScreenSchemeResponse preview = service.create(request("Dup by name", null, screens("DEFAULT", "Default screen", "VIEW", "View screen")));
        world.screen(50, "VIEW SCREEN");
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
    }

    @Test
    public void aNewScreenWithTheSameNameDoesNotMakeAChoiceByIdStale() {
        CreateScreenSchemeResponse preview = service.create(request("Dup by id", null, screens("DEFAULT", "1", "VIEW", "4")));
        world.screen(50, "View screen");
        CreateScreenSchemeResponse result = apply(preview);
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        assertEquals(Long.valueOf(4), ScreenSchemeCreateWorld.table(world.created()).get("VIEW"));
    }

    @Test
    public void aPlanThatCannotBeReplannedBecauseJiraIsUnreadableIsStale() {
        CreateScreenSchemeResponse preview = service.create(request("Unreadable", null, screens("DEFAULT", "Default screen")));
        when(world.screenManager.getFieldScreens()).thenThrow(new IllegalStateException("db down"));
        assertStale(apply(preview));
        assertEquals(Collections.<String>emptyList(), world.calls);
        assertTrue("the plan is consumed", savedPlans.isEmpty());
    }

    // ---- AC-5: write failures, one test per row of the table ------------------------------------------------------

    @Test
    public void row1CreateThrewAndNoSchemeWithTheNameExistsIsFailedAndNothingIsDeleted() {
        world.failCreateScheme = 1;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertEquals(ErrorCode.JIRA_ERROR, result.getErrorCode());
        assertEquals(Boolean.TRUE, result.getReadBack());
        assertNull(result.getScreenSchemeId());
        assertEquals(Collections.singletonList("createScheme Fresh"), world.calls);
        assertEquals(1, world.storedCount());
    }

    @Test
    public void row2CreateThrewButASchemeWithTheNameExistsIsUnknownWithTheNameAndNothingIsDeleted() {
        world.failCreateSchemeAfterStore = 1;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().contains("Fresh"));
        assertEquals("Fresh", result.getName());
        assertEquals(Collections.singletonList("createScheme Fresh"), world.calls);
        assertEquals("the scheme stays", 2, world.storedCount());
    }

    @Test
    public void row2CreateReturnedNoIdAndASchemeWithTheNameExistsIsUnknownAndNothingIsDeleted() {
        world.noIdOnCreate = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertNull(result.getScreenSchemeId());
        assertTrue(result.getMessage(), result.getMessage().contains("Fresh"));
        assertEquals(Collections.singletonList("createScheme Fresh"), world.calls);
        assertEquals(2, world.storedCount());
    }

    @Test
    public void row2CreateThrewAndTheNameCannotBeReadIsUnknownAndNothingIsDeleted() {
        world.failCreateScheme = 1; world.failReadsAfterCreate = 1;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(Boolean.FALSE, result.getReadBack());
        assertTrue(result.getMessage(), result.getMessage().contains("Fresh"));
        assertEquals(Collections.singletonList("createScheme Fresh"), world.calls);
    }

    @Test
    public void row3ARowFailedAndTheSchemeIsConnectedToAnItssIsUnknownWithTheIdAndNothingIsDeleted() {
        world.afterSchemeStored = () -> world.connect(world.created());
        world.failCreateItem = 2;
        CreateScreenSchemeResponse result = applyAllRows();
        assertConnectedAndKept(result);
    }

    @Test
    public void row3TheReadBackFailedAndTheSchemeIsConnectedToAnItssIsUnknownWithTheIdAndNothingIsDeleted() {
        world.afterSchemeStored = () -> world.connect(world.created());
        world.failReadsAfterCreate = 1;
        CreateScreenSchemeResponse result = applyAllRows();
        assertConnectedAndKept(result);
        assertEquals(Boolean.FALSE, result.getReadBack());
    }

    @Test
    public void row3TheReadBackDiffersFromThePreviewAndTheSchemeIsConnectedToAnItssIsUnknownAndNothingIsDeleted() {
        world.afterSchemeStored = () -> world.connect(world.created());
        world.afterItemStored = this::driftLastRow;
        CreateScreenSchemeResponse result = applyAllRows();
        assertConnectedAndKept(result);
    }

    @Test
    public void row4ARowFailedAndTheBindingCheckFailedIsUnknownWithTheIdAndNothingIsDeleted() {
        world.failCreateItem = 2; world.failBindingCheck = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("connect"));
        assertNoDeletion();
    }

    @Test
    public void row5ARowFailedAndTheSchemeIsNotConnectedIsDeletedWithItsRowsAndTheOutcomeIsFailed() {
        world.failCreateItem = 2;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertEquals(ErrorCode.JIRA_ERROR, result.getErrorCode());
        assertTrue(result.getMessage(), result.getMessage().contains("created and deleted"));
        assertNull("nothing is left in Jira", world.find(result.getScreenSchemeId()));
        assertEquals(1, world.storedCount());
        List<String> writes = world.calls;
        Long id = result.getScreenSchemeId();
        assertEquals(Arrays.asList("createScheme Fresh", "createItem " + id + " DEFAULT", "createItem " + id + " CREATE",
                "removeItems " + id, "removeScheme " + id), writes);
        verify(world.tops, atLeastOnce()).getIssueTypeScreenSchemes(any(FieldScreenScheme.class));
    }

    @Test
    public void row5TheReadBackFailedAndTheSchemeIsNotConnectedIsDeletedAndFailed() {
        world.failReadsAfterCreate = 1;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertNull(world.find(result.getScreenSchemeId()));
        assertEquals(1, world.storedCount());
    }

    @Test
    public void row5TheReadBackDiffersFromThePreviewAndTheSchemeIsNotConnectedIsDeletedAndFailed() {
        world.afterItemStored = this::driftLastRow;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertNull(world.find(result.getScreenSchemeId()));
        assertEquals(1, world.storedCount());
    }

    @Test
    public void row5TheDeletionThrewButTheSchemeIsGoneIsStillFailed() {
        world.failCreateItem = 2; world.failRemoveSchemeAfterRemoval = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().contains("created and deleted"));
        assertNull(world.find(result.getScreenSchemeId()));
    }

    @Test
    public void row6TheDeletionReturnedWithoutErrorButTheSchemeRemainsIsUnknownWithTheId() {
        world.failCreateItem = 2; world.swallowRemoveScheme = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("admin"));
        assertEquals(2, world.storedCount());
    }

    @Test
    public void row6TheDeletionThrewAndTheSchemeRemainsIsUnknownWithTheId() {
        world.failCreateItem = 2; world.failRemoveScheme = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertEquals(2, world.storedCount());
    }

    @Test
    public void row6TheRowRemovalThrewButTheSchemeIsGoneIsFailed() {
        world.failCreateItem = 2; world.failRemoveItems = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.FAILED, result.getStatus());
        assertEquals(1, world.storedCount());
    }

    @Test
    public void row6TheSchemeCannotBeReadAfterTheDeletionIsUnknownWithTheId() {
        world.failCreateItem = 2; world.failReadAfterDelete = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(Boolean.FALSE, result.getReadBack());
        assertNotNull(result.getScreenSchemeId());
    }

    @Test
    public void row7TheRowsAndReadBackMatchButTheSchemeIsConnectedToAnItssIsUnknownWithTheIdAndNotDeleted() {
        world.afterSchemeStored = () -> world.connect(world.created());
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertEquals(Collections.singletonList(20L), result.getIssueTypeScreenSchemeIds());
        assertEquals(Boolean.TRUE, result.getReadBack());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("connected"));
        for (CreateScreenSchemeResponse.Warning warning : result.getWarnings()) assertFalse("NOT_ASSIGNED".equals(warning.getCode()));
        assertNoDeletion();
        assertEquals(3, ScreenSchemeCreateWorld.table(world.created()).size());
    }

    @Test
    public void row8TheRowsAndReadBackMatchButTheBindingCheckFailedIsUnknownWithTheIdAndNotDeleted() {
        world.failBindingCheck = true;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertFalse(Status.CREATED == result.getStatus());
        assertNoDeletion();
        assertEquals(3, ScreenSchemeCreateWorld.table(world.created()).size());
    }

    @Test
    public void anErrorFromAWriteThatLeftTheSchemeEqualToThePreviewIsCreatedBecauseOnlyTheReadBackDecides() {
        world.failCreateItemAfterStore = 3;
        CreateScreenSchemeResponse result = applyAllRows();
        assertEquals(result.getMessage(), Status.CREATED, result.getStatus());
        assertEquals(Boolean.TRUE, result.getReadBack());
        assertNoDeletion();
        assertEquals(3, ScreenSchemeCreateWorld.table(world.created()).size());
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    /** Name "Fresh"; DEFAULT, CREATE and EDIT rows (three writes), VIEW via DEFAULT. */
    private CreateScreenSchemeResponse applyAllRows() {
        CreateScreenSchemeResponse preview = service.create(request("Fresh", "d",
                screens("DEFAULT", "Default screen", "CREATE", "2", "EDIT", "Edit screen")));
        assertEquals(preview.getMessage(), Status.WOULD_CREATE, preview.getStatus());
        return apply(preview);
    }

    /** A concurrent editor re-points the DEFAULT row of the scheme after it was written. */
    private void driftLastRow() {
        world.created().getFieldScreenSchemeItems().iterator().next().setFieldScreen(world.screens.get(4L));
    }

    private void assertConnectedAndKept(CreateScreenSchemeResponse result) {
        assertEquals(result.getMessage(), Status.UNKNOWN, result.getStatus());
        assertEquals(world.created().getId(), result.getScreenSchemeId());
        assertEquals(Collections.singletonList(20L), result.getIssueTypeScreenSchemeIds());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("connected"));
        assertNoDeletion();
        assertEquals("the scheme stays in Jira", 2, world.storedCount());
    }

    private void assertNoDeletion() {
        for (String call : world.calls) assertFalse(call, call.startsWith("remove"));
        verify(world.fields, never()).removeFieldScreenScheme(any());
        verify(world.fields, never()).removeFieldSchemeItems(any());
    }

    private CreateScreenSchemeResponse apply(CreateScreenSchemeResponse preview) {
        assertNotNull("the preview has no plan: " + preview.getMessage(), preview.getPlanId());
        return service.create(new CreateScreenSchemeRequest(false, null, null, null, preview.getPlanId()));
    }

    private static void assertStale(CreateScreenSchemeResponse response) {
        assertEquals(response.getMessage(), Status.FAILED, response.getStatus());
        assertEquals(response.getMessage(), ErrorCode.PREVIEW_STALE, response.getErrorCode());
        assertNull(response.getScreenSchemeId());
    }

    private void assertInvalid(CreateScreenSchemeResponse response, ErrorCode code, String why) {
        assertEquals(why + ": " + response.getMessage(), Status.FAILED, response.getStatus());
        assertEquals(why + ": " + response.getMessage(), code, response.getErrorCode());
        assertNull(why, response.getPlanId());
        assertTrue(why, response.getMessage() != null && !response.getMessage().isEmpty());
        assertEquals(why, Collections.<String>emptyList(), world.calls);
    }

    private static CreateScreenSchemeRequest request(String name, String description, Map<String, String> screens) {
        return new CreateScreenSchemeRequest(true, name, description, screens, null);
    }

    private static Map<String, String> screens(String... pairs) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
        return map;
    }

    private static List<String> operations(CreateScreenSchemeResponse response) {
        List<String> result = new ArrayList<String>();
        for (Row row : response.getRows()) result.add(row.getOperation());
        return result;
    }

    private static List<Long> screenIds(CreateScreenSchemeResponse response) {
        List<Long> result = new ArrayList<Long>();
        for (Row row : response.getRows()) result.add(row.getScreen().getId());
        return result;
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }
}
