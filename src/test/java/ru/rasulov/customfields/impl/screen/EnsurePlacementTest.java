package ru.rasulov.customfields.impl.screen;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import ru.rasulov.common.api.dto.screen.FieldPlace;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.DomainStatusProbe;
import ru.rasulov.customfields.api.dto.screen.AddToScreensRequest;
import ru.rasulov.customfields.api.dto.screen.AddToScreensResponse;
import ru.rasulov.customfields.api.dto.screen.PlacementRule;
import ru.rasulov.customfields.api.dto.screen.PlacementStatus;
import ru.rasulov.customfields.api.dto.screen.ScreenErrorCode;
import ru.rasulov.customfields.api.dto.screen.ScreenPlacement;
import ru.rasulov.customfields.api.dto.screen.ScreenResult;
import ru.rasulov.customfields.api.dto.screen.ScreenStatus;
import ru.rasulov.customfields.api.dto.screen.ScreenTarget;
import ru.rasulov.customfields.impl.screen.ScreenWorld.NativeTab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.ANCHOR;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.FIELD;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.ids;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.only;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.results;
import static ru.rasulov.customfields.impl.screen.ScreenWorld.targets;

/**
 * LOCAL-021 AC-2..AC-5: {@code add_field_to_screens} with {@code ensurePlacement} and {@code placement} on the real
 * service and writer over native-like screen doubles. The Jira failures of AC-4 are injected into the tabs' remove and
 * add around the real change, so the layout the service reads back is the one a failure really leaves.
 */
public class EnsurePlacementTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ScreenWorld w;
    private long nextScreen = 100;

    @Before
    public void setUp() throws Exception {
        w = new ScreenWorld();
    }

    @After
    public void close() {
        w.close();
    }

    // --- request helpers -------------------------------------------------------------------------------------------

    private static AddToScreensRequest mode(List<ScreenTarget> screens, String anchor, String fallback) {
        return new AddToScreensRequest(ids(FIELD), true, screens, null, true, new PlacementRule(anchor, fallback));
    }

    private AddToScreensResponse preview(List<ScreenTarget> screens, String anchor, String fallback) {
        return w.service.addToScreens(mode(screens, anchor, fallback));
    }

    /** Registers a screen of the tabs and returns the result of a one-screen preview of the rule. */
    private ScreenResult previewOne(String anchor, String fallback, NativeTab... tabs) {
        long id = nextScreen++;
        w.screen(id, "Screen " + id, tabs);
        return only(preview(targets(id), anchor, fallback));
    }

    private static void assertTo(ScreenResult result, long tabId, String tabName, FieldPlace place, String anchor) {
        assertNotNull(result.getTo());
        assertEquals(tabId, result.getTo().getTabId());
        assertEquals(tabName, result.getTo().getTabName());
        assertEquals(place, result.getTo().getPlace());
        assertEquals(anchor, result.getTo().getAnchor());
    }

    private static void assertFrom(ScreenResult result, long tabId, String tabName, int position) {
        assertNotNull(result.getFrom());
        assertEquals(tabId, result.getFrom().getTabId());
        assertEquals(tabName, result.getFrom().getTabName());
        assertEquals(position, result.getFrom().getPosition());
    }

    private static void assertSequential(NativeTab tab) {
        for (int i = 0; i < tab.items.size(); i++) assertEquals("position of item " + i, i, tab.items.get(i).getPosition());
    }

    private void assertInvalid(AddToScreensRequest request, String... mentions) {
        try {
            w.service.addToScreens(request);
            fail("expected InvalidRequestException");
        } catch (InvalidRequestException expected) {
            for (String mention : mentions) assertTrue(expected.getMessage(), expected.getMessage().contains(mention));
        }
    }

    // --- AC-2: input -----------------------------------------------------------------------------------------------

    @Test
    public void placementWithoutTheModeOrTheModeWithoutPlacementIsARequestError() {
        NativeTab tab = w.tab(11, "Main", "summary");
        w.screen(1, "S", tab);
        PlacementRule rule = new PlacementRule(ANCHOR, "FIRST");
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(1), null, null, rule), "placement", "ensurePlacement");
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(1), null, false, rule), "placement", "ensurePlacement");
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(1), null, true, null), "placement");
        verify(tab.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
    }

    @Test
    public void theModeTakesExactlyOneFieldAndScreensWithOnlyAScreenId() {
        w.screen(1, "S", w.tab(11, "Main", "summary"));
        PlacementRule rule = new PlacementRule(ANCHOR, "FIRST");
        assertInvalid(new AddToScreensRequest(ids(FIELD, "labels"), true, targets(1), null, true, rule), "one");
        assertInvalid(new AddToScreensRequest(ids(), true, targets(1), null, true, rule));
        for (ScreenTarget extra : Arrays.asList(new ScreenTarget(1L, "Main", null, null),
                new ScreenTarget(1L, null, FieldPlace.LAST, null),
                new ScreenTarget(1L, null, FieldPlace.AFTER, ANCHOR))) {
            assertInvalid(new AddToScreensRequest(ids(FIELD), true, Arrays.asList(extra), null, true, rule),
                    "screenId");
        }
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(1, 1), null, true, rule), "more than once");
    }

    @Test
    public void theAnchorMustBeAKnownOrderableFieldOtherThanTheFieldItself() {
        w.screen(1, "S", w.tab(11, "Main", "summary"));
        w.notOrderable("votes");
        for (String bad : new String[] {"", "  ", "customfield_99999", "votes", FIELD, "10500", "CustomField_10500", null}) {
            assertInvalid(mode(targets(1), bad, "FIRST"), "anchor");
        }
        // a bare number and the system id are fine
        assertEquals(ScreenStatus.WOULD_ADD, only(preview(targets(1), "10501", "FIRST")).getStatus());
        assertEquals(ScreenStatus.WOULD_ADD, only(preview(targets(1), "summary", "LAST")).getStatus());
    }

    @Test
    public void theFallbackMustBeFirstOrLast() {
        w.screen(1, "S", w.tab(11, "Main", "summary"));
        for (String bad : new String[] {"MIDDLE", "first", "", null, "BEFORE"}) {
            assertInvalid(mode(targets(1), ANCHOR, bad), "fallback");
        }
    }

    @Test
    public void anExplicitFalseKeepsTheOldBehaviourAndAFieldOnTheScreenIsNotMoved() {
        NativeTab tab = w.tab(11, "Main", ANCHOR, "description", FIELD);
        w.screen(1, "S", tab);
        AddToScreensResponse response = w.service.addToScreens(
                new AddToScreensRequest(ids(FIELD), true, targets(1), null, false, null));
        assertEquals(ScreenStatus.ALREADY_PRESENT, only(response).getStatus());
        assertNull(only(response).getFrom());
        assertNull(only(response).getTo());
        assertNull(response.getPlanId());
    }

    @Test
    public void theModeAllowsTwoHundredScreensAndPlainCallsStayAtOneHundred() {
        long[] many = new long[200];
        for (int i = 0; i < many.length; i++) many[i] = 5000 + i;
        AddToScreensResponse response = preview(targets(many), ANCHOR, "FIRST");
        assertEquals(200, results(response).size());
        assertNull("nothing to write: every screen is unknown", response.getPlanId());
        long[] tooMany = new long[201];
        for (int i = 0; i < tooMany.length; i++) tooMany[i] = 5000 + i;
        assertInvalid(mode(targets(tooMany), ANCHOR, "FIRST"), "201", "200");
        long[] plain = new long[101];
        for (int i = 0; i < plain.length; i++) plain[i] = 5000 + i;
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(plain)), "101", "maximum is 100");
        long[] twoHundred = new long[200];
        for (int i = 0; i < twoHundred.length; i++) twoHundred[i] = 5000 + i;
        assertInvalid(new AddToScreensRequest(ids(FIELD), true, targets(twoHundred), null, false, null), "maximum is 100");
    }

    @Test
    public void anUnknownFieldIsRefusedAndAnApplyCarriesNoPlacement() {
        assertInvalid(new AddToScreensRequest(ids("customfield_99999"), true, targets(1), null, true,
                new PlacementRule(ANCHOR, "FIRST")), "customfield_99999");
        assertInvalid(new AddToScreensRequest(null, false, null, "plan", true, new PlacementRule(ANCHOR, "FIRST")),
                "planId only");
        assertInvalid(new AddToScreensRequest(null, false, null, "plan", true, null), "planId only");
    }

    @Test
    public void theAdministratorIsCheckedBeforeAnythingElseOfTheMode() {
        when(w.permissions.hasPermission(GlobalPermissionKey.ADMINISTER, w.admin)).thenReturn(false);
        try {
            w.service.addToScreens(new AddToScreensRequest(ids(FIELD, "labels"), true, targets(1, 1), null, null,
                    new PlacementRule("", "MIDDLE")));
            fail("expected AccessException");
        } catch (AccessException expected) {
            assertFalse(expected.isAnonymous());
        }
    }

    // --- AC-3: preview ---------------------------------------------------------------------------------------------

    @Test
    public void anAbsentFieldIsAddedAfterTheAnchorOrByTheFallbackOnTheFirstTab() {
        NativeTab main = w.tab(11, "Main", "summary", ANCHOR, "description");
        w.screen(1, "Has anchor", main);
        w.screen(2, "No anchor", w.tab(21, "Main", "summary"), w.tab(22, "Details", "labels"));
        w.screen(3, "No anchor, last", w.tab(31, "Main", "summary", "description"), w.tab(32, "Details", "labels"));
        w.screen(4, "Anchor on 2nd tab", w.tab(41, "Main", "summary"), w.tab(42, "Details", ANCHOR, "labels"));

        AddToScreensResponse response = preview(targets(1, 2, 4), ANCHOR, "FIRST");
        assertNotNull(response.getPlanId());
        List<ScreenResult> results = results(response);
        for (ScreenResult result : results) {
            assertEquals(ScreenStatus.WOULD_ADD, result.getStatus());
            assertNull(result.getFrom());
        }
        assertEquals("Main", results.get(0).getTab());
        assertTo(results.get(0), 11, "Main", FieldPlace.AFTER, ANCHOR);
        assertTo(results.get(1), 21, "Main", FieldPlace.FIRST, null);
        assertTo(results.get(2), 42, "Details", FieldPlace.AFTER, ANCHOR);
        assertEquals("Details", results.get(2).getTab());

        ScreenResult last = only(preview(targets(3), ANCHOR, "LAST"));
        assertEquals(ScreenStatus.WOULD_ADD, last.getStatus());
        assertTo(last, 31, "Main", FieldPlace.LAST, null);
    }

    @Test
    public void aFieldRightAfterTheAnchorIsAlreadyOkAndEveryOtherPlaceIsWouldMove() {
        ScreenResult ok = previewOne(ANCHOR, "FIRST", w.tab(11, "Main", "summary", ANCHOR, FIELD, "description"));
        assertEquals(ScreenStatus.ALREADY_OK, ok.getStatus());
        assertFrom(ok, 11, "Main", 2);
        assertNull(ok.getTo());

        ScreenResult oneBetween = previewOne(ANCHOR, "FIRST", w.tab(21, "Main", ANCHOR, "description", FIELD));
        assertEquals(ScreenStatus.WOULD_MOVE, oneBetween.getStatus());
        assertFrom(oneBetween, 21, "Main", 2);
        assertTo(oneBetween, 21, "Main", FieldPlace.AFTER, ANCHOR);
        assertEquals("Main", oneBetween.getTab());

        ScreenResult before = previewOne(ANCHOR, "FIRST", w.tab(31, "Main", FIELD, ANCHOR));
        assertEquals(ScreenStatus.WOULD_MOVE, before.getStatus());
        assertFrom(before, 31, "Main", 0);
        assertTo(before, 31, "Main", FieldPlace.AFTER, ANCHOR);

        ScreenResult otherTab = previewOne(ANCHOR, "FIRST", w.tab(41, "Main", "summary", ANCHOR),
                w.tab(42, "Details", "labels", FIELD));
        assertEquals(ScreenStatus.WOULD_MOVE, otherTab.getStatus());
        assertFrom(otherTab, 42, "Details", 1);
        assertTo(otherTab, 41, "Main", FieldPlace.AFTER, ANCHOR);

        ScreenResult anchorOnSecond = previewOne(ANCHOR, "FIRST", w.tab(51, "Main", FIELD, "summary"),
                w.tab(52, "Details", ANCHOR));
        assertEquals("the anchor's tab wins over the first tab", ScreenStatus.WOULD_MOVE, anchorOnSecond.getStatus());
        assertTo(anchorOnSecond, 52, "Details", FieldPlace.AFTER, ANCHOR);
    }

    @Test
    public void withoutTheAnchorFirstMeansFirstOnTheFirstTabAndLastMeansLast() {
        assertEquals(ScreenStatus.ALREADY_OK, previewOne(ANCHOR, "FIRST", w.tab(11, "Main", FIELD, "summary")).getStatus());
        ScreenResult notFirst = previewOne(ANCHOR, "FIRST", w.tab(21, "Main", "summary", FIELD));
        assertEquals(ScreenStatus.WOULD_MOVE, notFirst.getStatus());
        assertFrom(notFirst, 21, "Main", 1);
        assertTo(notFirst, 21, "Main", FieldPlace.FIRST, null);
        ScreenResult otherTab = previewOne(ANCHOR, "FIRST", w.tab(31, "Main", "summary"), w.tab(32, "Details", FIELD));
        assertEquals("first on the second tab is not first on the first tab", ScreenStatus.WOULD_MOVE, otherTab.getStatus());
        assertTo(otherTab, 31, "Main", FieldPlace.FIRST, null);

        assertEquals(ScreenStatus.ALREADY_OK, previewOne(ANCHOR, "LAST", w.tab(41, "Main", "summary", FIELD),
                w.tab(42, "Details", "labels")).getStatus());
        ScreenResult notLast = previewOne(ANCHOR, "LAST", w.tab(51, "Main", FIELD, "summary"));
        assertEquals(ScreenStatus.WOULD_MOVE, notLast.getStatus());
        assertFrom(notLast, 51, "Main", 0);
        assertTo(notLast, 51, "Main", FieldPlace.LAST, null);
        ScreenResult lastOnSecond = previewOne(ANCHOR, "LAST", w.tab(61, "Main", "summary"), w.tab(62, "Details", FIELD));
        assertEquals(ScreenStatus.WOULD_MOVE, lastOnSecond.getStatus());
        assertTo(lastOnSecond, 61, "Main", FieldPlace.LAST, null);
    }

    @Test
    public void aSystemFieldCanBeTheAnchor() {
        ScreenResult ok = previewOne("summary", "FIRST", w.tab(11, "Main", "labels", "summary", FIELD));
        assertEquals(ScreenStatus.ALREADY_OK, ok.getStatus());
        ScreenResult add = previewOne("summary", "FIRST", w.tab(21, "Main", "labels", "summary", "description"));
        assertEquals(ScreenStatus.WOULD_ADD, add.getStatus());
        assertTo(add, 21, "Main", FieldPlace.AFTER, "summary");
    }

    @Test
    public void positionsAreNativeNotTheOrderOfTheListAndFromShowsTheNativeValue() {
        NativeTab tab = w.tab(11, "Main", FIELD, ANCHOR, "summary");
        tab.setPosition(0, 5);   // FIELD
        tab.setPosition(1, 1);   // ANCHOR, so by position the anchor comes first and the field right after it
        tab.setPosition(2, 9);
        ScreenResult ok = previewOne(ANCHOR, "FIRST", tab);
        assertEquals(ScreenStatus.ALREADY_OK, ok.getStatus());
        assertFrom(ok, 11, "Main", 5);

        NativeTab reversed = w.tab(21, "Main", ANCHOR, FIELD);
        reversed.setPosition(0, 7);  // ANCHOR
        reversed.setPosition(1, 2);  // FIELD stands before the anchor by position
        ScreenResult move = previewOne(ANCHOR, "FIRST", reversed);
        assertEquals(ScreenStatus.WOULD_MOVE, move.getStatus());
        assertFrom(move, 21, "Main", 2);
    }

    @Test
    public void aScreenWithoutTabsFailsWithUnknownTabAndOkOrFailedScreensGiveNoPlan() {
        w.screen(1, "Ok", w.tab(11, "Main", ANCHOR, FIELD));
        w.screen(2, "No tabs");
        AddToScreensResponse response = preview(targets(1, 2, 3), ANCHOR, "FIRST");
        List<ScreenResult> results = results(response);
        assertEquals(ScreenStatus.ALREADY_OK, results.get(0).getStatus());
        assertEquals(ScreenStatus.FAILED, results.get(1).getStatus());
        assertEquals(ScreenErrorCode.UNKNOWN_TAB, results.get(1).getErrorCode());
        assertNull(results.get(1).getFrom());
        assertNull(results.get(1).getTo());
        assertEquals(ScreenErrorCode.UNKNOWN_SCREEN, results.get(2).getErrorCode());
        assertNull("no WOULD_ADD or WOULD_MOVE: nothing to apply", response.getPlanId());
        w.screen(4, "Move", w.tab(41, "Main", FIELD, ANCHOR));
        assertNotNull(preview(targets(1, 4), ANCHOR, "FIRST").getPlanId());
    }

    @Test
    public void aFieldSeenTwiceCountsAtItsFirstPlace() {
        ScreenResult twice = previewOne(ANCHOR, "FIRST", w.tab(11, "Main", ANCHOR, FIELD, "summary"),
                w.tab(12, "Details", FIELD));
        assertEquals(ScreenStatus.ALREADY_OK, twice.getStatus());
        assertFrom(twice, 11, "Main", 1);
    }

    @Test
    public void theJsonOfTheResultsCarriesFromAndToOnlyWhereTheyBelong() throws Exception {
        w.screen(1, "Add", w.tab(11, "Main", ANCHOR));
        w.screen(2, "Move", w.tab(21, "Main", FIELD, ANCHOR));
        w.screen(3, "Ok", w.tab(31, "Main", ANCHOR, FIELD));
        w.screen(4, "First", w.tab(41, "Main", "summary"));
        JsonNode json = JSON.readTree(JSON.writeValueAsString(preview(targets(1, 2, 3, 4), ANCHOR, "FIRST")));
        JsonNode results = json.get("fields").get(0).get("results");
        assertEquals(JSON.readTree("{\"tabId\":11,\"tabName\":\"Main\",\"place\":\"AFTER\",\"anchor\":\"" + ANCHOR + "\"}"),
                results.get(0).get("to"));
        assertFalse(results.get(0).has("from"));
        assertEquals(JSON.readTree("{\"tabId\":21,\"tabName\":\"Main\",\"position\":0}"), results.get(1).get("from"));
        assertEquals(JSON.readTree("{\"tabId\":21,\"tabName\":\"Main\",\"place\":\"AFTER\",\"anchor\":\"" + ANCHOR + "\"}"),
                results.get(1).get("to"));
        assertEquals("ALREADY_OK", results.get(2).get("status").textValue());
        assertEquals(JSON.readTree("{\"tabId\":31,\"tabName\":\"Main\",\"position\":1}"), results.get(2).get("from"));
        assertFalse(results.get(2).has("to"));
        assertEquals(JSON.readTree("{\"tabId\":41,\"tabName\":\"Main\",\"place\":\"FIRST\"}"),
                results.get(3).get("to"));
    }

    /** The decisions of the write tool are the decisions of plan_field_screens (LOCAL-020) for the same layouts. */
    @Test
    public void decisionsAgreeWithPlanFieldScreensForTheFirstFallback() {
        List<NativeTab[]> layouts = new ArrayList<>();
        layouts.add(new NativeTab[] {w.tab(1001, "Main", "summary", ANCHOR)});
        layouts.add(new NativeTab[] {w.tab(1002, "Main", "summary", ANCHOR, FIELD)});
        layouts.add(new NativeTab[] {w.tab(1003, "Main", ANCHOR, "summary", FIELD)});
        layouts.add(new NativeTab[] {w.tab(1004, "Main", FIELD, ANCHOR)});
        layouts.add(new NativeTab[] {w.tab(1005, "Main", "summary"), w.tab(1006, "Details", ANCHOR, "labels")});
        layouts.add(new NativeTab[] {w.tab(1007, "Main", "summary"), w.tab(1008, "Details", "labels", FIELD)});
        layouts.add(new NativeTab[] {w.tab(1009, "Main", "summary", FIELD)});
        layouts.add(new NativeTab[] {w.tab(1010, "Main", FIELD, "summary")});
        layouts.add(new NativeTab[] {w.tab(1011, "Main", "summary"), w.tab(1012, "Details", FIELD)});
        layouts.add(new NativeTab[] {w.tab(1013, "Main", FIELD, "summary"), w.tab(1014, "Details", ANCHOR)});
        layouts.add(new NativeTab[] {w.tab(1015, "Main", ANCHOR, FIELD), w.tab(1016, "Details", FIELD)});
        layouts.add(new NativeTab[] {w.tab(1017, "Main")});
        for (NativeTab[] tabs : layouts) {
            long id = nextScreen++;
            FieldScreen screen = w.screen(id, "Screen " + id, tabs);
            ScreenPlacement planned = ScreenPlanner.placementOf(screen, FIELD, ANCHOR);
            ScreenResult result = only(preview(targets(id), ANCHOR, "FIRST"));
            String where = Arrays.toString(tabs.length == 0 ? new Object[0] : new Object[] {tabs[0].fieldIds(),
                    tabs.length > 1 ? tabs[1].fieldIds() : ""});
            ScreenStatus expected = planned.getPlacementStatus() == PlacementStatus.MISSING ? ScreenStatus.WOULD_ADD
                    : planned.getPlacementStatus() == PlacementStatus.MISPLACED ? ScreenStatus.WOULD_MOVE
                    : ScreenStatus.ALREADY_OK;
            assertEquals(where, expected, result.getStatus());
            if (planned.getTargetPlacement() != null) {
                assertEquals(where, Long.parseLong(planned.getTargetPlacement().getTab()), result.getTo().getTabId());
                assertEquals(where, planned.getTargetPlacement().getPlace(), result.getTo().getPlace());
                assertEquals(where, planned.getTargetPlacement().getAnchor(), result.getTo().getAnchor());
                assertEquals(where, planned.getTargetTabName(), result.getTo().getTabName());
            } else {
                assertNull(where, result.getTo());
            }
            if (planned.getFieldPlacement() != null) {
                assertEquals(where, planned.getFieldPlacement().getTabId(), result.getFrom().getTabId());
                assertEquals(where, planned.getFieldPlacement().getPosition(), result.getFrom().getPosition());
            } else {
                assertNull(where, result.getFrom());
            }
        }
    }

    // --- AC-4: writing ---------------------------------------------------------------------------------------------

    @Test
    public void anAbsentFieldIsAddedAtItsPlaceAndAnOkScreenIsNotWritten() {
        NativeTab add = w.tab(11, "Main", "summary", ANCHOR, "description");
        NativeTab ok = w.tab(21, "Main", ANCHOR, FIELD);
        NativeTab first = w.tab(31, "Main", "summary", "labels");
        w.screen(1, "Add", add);
        w.screen(2, "Ok", ok);
        w.screen(3, "No anchor", first, w.tab(32, "Details", "description"));
        AddToScreensResponse applied = w.apply(preview(targets(1, 2, 3), ANCHOR, "FIRST"));
        assertEquals(null, applied.getErrorCode());
        List<ScreenResult> results = results(applied);
        assertEquals(ScreenStatus.ADDED, results.get(0).getStatus());
        assertEquals(ScreenStatus.ALREADY_OK, results.get(1).getStatus());
        assertEquals(ScreenStatus.ADDED, results.get(2).getStatus());
        assertTo(results.get(0), 11, "Main", FieldPlace.AFTER, ANCHOR);
        assertEquals(Arrays.asList("summary", ANCHOR, FIELD, "description"), add.fieldIds());
        assertEquals(Arrays.asList(ANCHOR, FIELD), ok.fieldIds());
        assertEquals(Arrays.asList(FIELD, "summary", "labels"), first.fieldIds());
        assertSequential(add);
        assertSequential(first);
        verify(ok.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
        verify(ok.tab, never()).removeFieldScreenLayoutItem(anyInt());
        assertEquals("MIXED", DomainStatusProbe.of(applied));
    }

    @Test
    public void aMisplacedFieldIsRemovedThenInsertedOnTheSameTab() {
        NativeTab tab = w.tab(11, "Main", ANCHOR, "description", FIELD, "labels");
        w.screen(1, "S", tab);
        AddToScreensResponse applied = w.apply(preview(targets(1), ANCHOR, "FIRST"));
        ScreenResult result = only(applied);
        assertEquals(ScreenStatus.MOVED, result.getStatus());
        assertEquals(Arrays.asList(ANCHOR, FIELD, "description", "labels"), tab.fieldIds());
        assertSequential(tab);
        InOrder order = inOrder(tab.tab);
        order.verify(tab.tab).removeFieldScreenLayoutItem(2);
        order.verify(tab.tab).addFieldScreenLayoutItem(FIELD, 1);
        assertFrom(result, 11, "Main", 2);
        assertTo(result, 11, "Main", FieldPlace.AFTER, ANCHOR);
        assertEquals("MOVED", DomainStatusProbe.of(applied));
    }

    @Test
    public void aFieldBeforeTheAnchorLandsAfterItWithTheShiftOfTheRemovalCounted() {
        NativeTab tab = w.tab(11, "Main", FIELD, "summary", ANCHOR, "labels");
        w.screen(1, "S", tab);
        assertEquals(ScreenStatus.MOVED, only(w.apply(preview(targets(1), ANCHOR, "FIRST"))).getStatus());
        assertEquals(Arrays.asList("summary", ANCHOR, FIELD, "labels"), tab.fieldIds());
        assertSequential(tab);
    }

    @Test
    public void aFieldMovesBetweenTabsAndTheTargetTabWithGapsIsRenumbered() {
        NativeTab main = w.tab(11, "Main", "summary", ANCHOR, "description");
        main.setPosition(0, 0);
        main.setPosition(1, 10);
        main.setPosition(2, 20);
        NativeTab details = w.tab(12, "Details", "labels", FIELD);
        w.screen(1, "S", main, details);
        ScreenResult result = only(w.apply(preview(targets(1), ANCHOR, "FIRST")));
        assertEquals(ScreenStatus.MOVED, result.getStatus());
        assertEquals(Arrays.asList("summary", ANCHOR, FIELD, "description"), main.fieldIds());
        assertEquals(Arrays.asList("labels"), details.fieldIds());
        assertSequential(main);
        assertSequential(details);
        assertFrom(result, 12, "Details", 1);
        assertTo(result, 11, "Main", FieldPlace.AFTER, ANCHOR);
        verify(details.tab).removeFieldScreenLayoutItem(1);
        verify(main.tab).addFieldScreenLayoutItem(FIELD, 2);
    }

    @Test
    public void theFallbacksMoveToTheStartOrTheEndOfTheFirstTab() {
        NativeTab first = w.tab(11, "Main", "summary", FIELD, "labels");
        NativeTab last = w.tab(21, "Main", FIELD, "summary", "labels");
        w.screen(1, "First", first);
        w.screen(2, "Last", last);
        assertEquals(ScreenStatus.MOVED, only(w.apply(preview(targets(1), ANCHOR, "FIRST"))).getStatus());
        assertEquals(Arrays.asList(FIELD, "summary", "labels"), first.fieldIds());
        assertEquals(ScreenStatus.MOVED, only(w.apply(preview(targets(2), ANCHOR, "LAST"))).getStatus());
        assertEquals(Arrays.asList("summary", "labels", FIELD), last.fieldIds());
        assertSequential(first);
        assertSequential(last);
    }

    /** Two screens: the first one fails as set up by the test, the second one is a plain add that must not be started. */
    private AddToScreensResponse failOnFirstOfTwo(NativeTab failing, NativeTab second) {
        w.screen(1, "Failing", failing);
        w.screen(2, "Second", second);
        AddToScreensResponse preview = preview(targets(1, 2), ANCHOR, "FIRST");
        assertEquals(ScreenStatus.WOULD_MOVE, results(preview).get(0).getStatus());
        assertEquals(ScreenStatus.WOULD_ADD, results(preview).get(1).getStatus());
        return w.apply(preview);
    }

    private static void assertSecondNotStarted(AddToScreensResponse response, NativeTab second) {
        assertEquals(ScreenStatus.NOT_ATTEMPTED, results(response).get(1).getStatus());
        assertEquals(Arrays.asList("summary", ANCHOR), second.fieldIds());
        verify(second.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
    }

    @Test
    public void aFailureBeforeTheRemovalChangesNothingAndIsFailedWithoutRestoration() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.beforeRemove = t -> { throw new IllegalStateException("Jira down"); };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.FAILED, result.getStatus());
        assertEquals(ScreenErrorCode.JIRA_ERROR, result.getErrorCode());
        assertTrue(result.getMessage(), result.getMessage().contains("Jira down"));
        assertTrue(result.getMessage(), result.getMessage().contains("Nothing was changed"));
        assertEquals(Arrays.asList(ANCHOR, "description", FIELD), failing.fieldIds());
        assertEquals("no blind re-adding", 0, failing.adds);
        assertSecondNotStarted(response, second);
        assertEquals("FAILED", DomainStatusProbe.of(response));
    }

    @Test
    public void aFailureAfterTheRemovalWithTheExactLayoutPutsTheFieldBackOnceAndIsFailed() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> { throw new IllegalStateException("Jira down"); };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.FAILED, result.getStatus());
        assertEquals(ScreenErrorCode.JIRA_ERROR, result.getErrorCode());
        assertTrue(result.getMessage(), result.getMessage().contains("returned to its previous place"));
        assertTrue(result.getMessage(), result.getMessage().contains("Jira down"));
        assertEquals(Arrays.asList(ANCHOR, "description", FIELD), failing.fieldIds());
        assertSequential(failing);
        assertEquals("one restoring insertion, the move's own insertion was never reached", 1, failing.adds);
        verify(failing.tab).addFieldScreenLayoutItem(FIELD, 2);
        assertSecondNotStarted(response, second);
        assertEquals("FAILED", DomainStatusProbe.of(response));
    }

    @Test
    public void aFailureOfTheInsertionAfterTheRemovalIsRestoredOnceOnTheFormerTab() {
        NativeTab main = w.tab(11, "Main", "summary", ANCHOR);
        NativeTab details = w.tab(12, "Details", "labels", FIELD, "description");
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        main.beforeAdd = t -> { throw new IllegalStateException("insert failed"); };
        w.screen(1, "Failing", main, details);
        w.screen(2, "Second", second);
        AddToScreensResponse response = w.apply(preview(targets(1, 2), ANCHOR, "FIRST"));
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.FAILED, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().contains("returned to its previous place"));
        assertEquals(Arrays.asList("summary", ANCHOR), main.fieldIds());
        assertEquals(Arrays.asList("labels", FIELD, "description"), details.fieldIds());
        assertSequential(details);
        assertEquals(1, details.adds);
        verify(details.tab).addFieldScreenLayoutItem(FIELD, 1);
        assertSecondNotStarted(response, second);
    }

    @Test
    public void aRestorationThatDoesNotReadBackAsTheOriginalIsUnknownAndIsNotRepeated() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", "labels", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> { throw new IllegalStateException("Jira down"); };
        failing.afterAdd = t -> {
            FieldScreenLayoutItemSwap.swap(t, 0, 1);
        };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.UNKNOWN, result.getStatus());
        assertEquals(1, failing.adds);
        assertSecondNotStarted(response, second);
        assertEquals("UNKNOWN", DomainStatusProbe.of(response));
    }

    @Test
    public void aRestorationThatThrowsIsUnknown() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> { throw new IllegalStateException("Jira down"); };
        failing.beforeAdd = t -> { throw new IllegalStateException("still down"); };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        assertEquals(ScreenStatus.UNKNOWN, results(response).get(0).getStatus());
        assertEquals("one attempt only", 1, failing.adds);
        assertSecondNotStarted(response, second);
    }

    @Test
    public void aForeignChangeAfterTheRemovalIsUnknownAndNothingIsInserted() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab details = w.tab(12, "Details", "labels", "summary");
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> {
            details.items.remove(0);
            details.resequence(0);
            throw new IllegalStateException("Jira down");
        };
        w.screen(1, "Failing", failing, details);
        w.screen(2, "Second", second);
        AddToScreensResponse response = w.apply(preview(targets(1, 2), ANCHOR, "FIRST"));
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.UNKNOWN, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("read the screen"));
        assertEquals("a foreign change forbids any insertion", 0, failing.adds);
        assertSecondNotStarted(response, second);
    }

    @Test
    public void aDuplicateOfTheFieldOnAnotherTabForbidsTheRestorationAndIsUnknown() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab details = w.tab(12, "Details", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> { throw new IllegalStateException("Jira down"); };
        w.screen(1, "Failing", failing, details);
        w.screen(2, "Second", second);
        AddToScreensResponse response = w.apply(preview(targets(1, 2), ANCHOR, "FIRST"));
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.UNKNOWN, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().toLowerCase().contains("read the screen"));
        assertEquals("the field is still on the other tab: nothing may be inserted", 0, failing.adds);
        assertEquals(0, details.adds);
        assertEquals(Arrays.asList(ANCHOR, "description"), failing.fieldIds());
        assertEquals(Arrays.asList(FIELD), details.fieldIds());
        assertSecondNotStarted(response, second);
        assertEquals("UNKNOWN", DomainStatusProbe.of(response));
    }

    @Test
    public void aScreenThatCannotBeReadAfterTheFailureIsUnknownWithoutAnyWrite() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterRemove = t -> {
            doThrow(new IllegalStateException("unreadable")).when(w.screenManager).getFieldScreen(1L);
            throw new IllegalStateException("Jira down");
        };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        assertEquals(ScreenStatus.UNKNOWN, results(response).get(0).getStatus());
        assertEquals(0, failing.adds);
        assertSecondNotStarted(response, second);
    }

    @Test
    public void aFailureAfterTheSavedInsertionIsMovedBecauseTheWholeLayoutReadsBack() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterAdd = t -> { throw new IllegalStateException("Jira down"); };
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        ScreenResult result = results(response).get(0);
        assertEquals(ScreenStatus.MOVED, result.getStatus());
        assertTrue(result.getMessage(), result.getMessage().contains("Jira down"));
        assertEquals(Arrays.asList(ANCHOR, FIELD, "description"), failing.fieldIds());
        assertFrom(result, 11, "Main", 2);
        assertTo(result, 11, "Main", FieldPlace.AFTER, ANCHOR);
        assertEquals("the restoration is not attempted", 1, failing.adds);
        assertSecondNotStarted(response, second);
        assertEquals("PARTIAL", DomainStatusProbe.of(response));
    }

    @Test
    public void aReadbackThatDiffersWithoutAnExceptionIsUnknown() {
        NativeTab failing = w.tab(11, "Main", ANCHOR, "description", "labels", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.afterAdd = t -> FieldScreenLayoutItemSwap.swap(t, 2, 3);
        AddToScreensResponse response = failOnFirstOfTwo(failing, second);
        assertEquals(ScreenStatus.UNKNOWN, results(response).get(0).getStatus());
        assertEquals(1, failing.adds);
        assertSecondNotStarted(response, second);
    }

    @Test
    public void aFailureOfAnAdditionIsUnknownAndStopsTheNextScreens() {
        NativeTab failing = w.tab(11, "Main", "summary", ANCHOR, "description");
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        failing.beforeAdd = t -> { throw new IllegalStateException("Jira down"); };
        w.screen(1, "Failing", failing);
        w.screen(2, "Second", second);
        AddToScreensResponse preview = preview(targets(1, 2), ANCHOR, "FIRST");
        assertTo(results(preview).get(0), 11, "Main", FieldPlace.AFTER, ANCHOR);
        AddToScreensResponse response = w.apply(preview);
        assertEquals(ScreenStatus.UNKNOWN, results(response).get(0).getStatus());
        assertSecondNotStarted(response, second);
        assertEquals("UNKNOWN", DomainStatusProbe.of(response));
    }

    @Test
    public void theOperationStatusFollowsTheScreenStatusesOfTheCall() {
        // success next to a failure is PARTIAL, and ALREADY_OK counts as a success without a write
        NativeTab ok = w.tab(11, "Main", ANCHOR, FIELD);
        NativeTab failing = w.tab(21, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(31, "Main", "summary", ANCHOR);
        failing.beforeRemove = t -> { throw new IllegalStateException("Jira down"); };
        w.screen(1, "Ok", ok);
        w.screen(2, "Failing", failing);
        w.screen(3, "Second", second);
        AddToScreensResponse response = w.apply(preview(targets(1, 2, 3), ANCHOR, "FIRST"));
        assertEquals(Arrays.asList(ScreenStatus.ALREADY_OK, ScreenStatus.FAILED, ScreenStatus.NOT_ATTEMPTED),
                statuses(response));
        assertEquals("PARTIAL", DomainStatusProbe.of(response));
    }

    @Test
    public void aMoveAndAnAdditionOfOneCallAreMixed() {
        NativeTab moved = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab second = w.tab(21, "Main", "summary", ANCHOR);
        w.screen(1, "Moved", moved);
        w.screen(2, "Added", second);
        AddToScreensResponse response = w.apply(preview(targets(1, 2), ANCHOR, "FIRST"));
        assertEquals(Arrays.asList(ScreenStatus.MOVED, ScreenStatus.ADDED), statuses(response));
        assertEquals("MIXED", DomainStatusProbe.of(response));
    }

    private static List<ScreenStatus> statuses(AddToScreensResponse response) {
        List<ScreenStatus> statuses = new ArrayList<>();
        for (ScreenResult result : results(response)) statuses.add(result.getStatus());
        return statuses;
    }

    // --- AC-5: stale previews --------------------------------------------------------------------------------------

    @Test
    public void anyChangeOfALayoutOfThePlanAfterThePreviewMakesTheApplyStale() {
        for (int change = 0; change < 5; change++) {
            ScreenWorld world;
            try {
                world = new ScreenWorld();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            try {
                NativeTab toAdd = world.tab(11, "Main", "summary", ANCHOR, "description");
                NativeTab ok = world.tab(21, "Main", ANCHOR, FIELD, "labels", "description");
                world.screen(1, "Add", toAdd);
                world.screen(2, "Ok", ok);
                AddToScreensResponse preview = world.service.addToScreens(mode(targets(1, 2), ANCHOR, "FIRST"));
                assertNotNull(preview.getPlanId());
                switch (change) {
                    case 0: // a foreign field of an ALREADY_OK screen is reordered: no status changes
                        java.util.Collections.swap(ok.items, 2, 3);
                        ok.resequence(0);
                        break;
                    case 1: // the anchor moves on the screen to write
                        java.util.Collections.swap(toAdd.items, 0, 1);
                        toAdd.resequence(0);
                        break;
                    case 2: // a foreign field is added
                        toAdd.insert("labels", 3);
                        break;
                    case 3: // a foreign field is removed
                        toAdd.items.remove(2);
                        toAdd.resequence(0);
                        break;
                    default: // the field itself is moved on the OK screen so that it is no longer OK
                        java.util.Collections.swap(ok.items, 1, 2);
                        ok.resequence(0);
                        break;
                }
                AddToScreensResponse applied = world.service.addToScreens(
                        new AddToScreensRequest(null, false, null, preview.getPlanId()));
                assertEquals("change " + change, "PREVIEW_STALE", applied.getErrorCode());
                assertFalse("change " + change, toAdd.fieldIds().contains(FIELD));
                verify(toAdd.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
            } finally {
                world.close();
            }
        }
    }

    @Test
    public void anUnchangedLayoutAppliesAndTheConsumedPlanIsStale() {
        NativeTab toAdd = w.tab(11, "Main", "summary", ANCHOR, "description");
        w.screen(1, "Add", toAdd);
        AddToScreensResponse preview = preview(targets(1), ANCHOR, "FIRST");
        assertEquals(ScreenStatus.ADDED, only(w.apply(preview)).getStatus());
        assertEquals("PREVIEW_STALE", w.service.addToScreens(
                new AddToScreensRequest(null, false, null, preview.getPlanId())).getErrorCode());
        assertEquals(Arrays.asList("summary", ANCHOR, FIELD, "description"), toAdd.fieldIds());
    }

    @Test
    public void aPreviewWritesNothing() {
        NativeTab toAdd = w.tab(11, "Main", ANCHOR, "description", FIELD);
        NativeTab other = w.tab(21, "Main", "summary", ANCHOR);
        w.screen(1, "Move", toAdd);
        w.screen(2, "Add", other);
        AddToScreensResponse response = preview(targets(1, 2), ANCHOR, "FIRST");
        assertEquals(Arrays.asList(ScreenStatus.WOULD_MOVE, ScreenStatus.WOULD_ADD), statuses(response));
        verify(toAdd.tab, never()).removeFieldScreenLayoutItem(anyInt());
        verify(toAdd.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
        verify(other.tab, never()).addFieldScreenLayoutItem(anyString(), anyInt());
        assertEquals(Arrays.asList(ANCHOR, "description", FIELD), toAdd.fieldIds());
    }

    /** A layout change of the two tabs of a test double: swaps two items and renumbers. */
    private static final class FieldScreenLayoutItemSwap {
        static void swap(NativeTab tab, int a, int b) {
            java.util.Collections.swap(tab.items, a, b);
            tab.resequence(0);
        }
    }
}
