package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.screens.api.dto.ScreenListEntry;
import ru.rasulov.screens.api.dto.ScreenListResponse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ScreenCatalogTest {
    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final FieldScreenManager manager = mock(FieldScreenManager.class);
    private final List<FieldScreen> all = new ArrayList<>();
    private final ScreenCatalog catalog = new ScreenCatalog(guard, manager);

    private FieldScreen screen(long id, String name, String description, FieldScreenTab... tabs) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(id);
        when(screen.getName()).thenReturn(name);
        when(screen.getDescription()).thenReturn(description);
        when(screen.getTabs()).thenReturn(Arrays.asList(tabs));
        all.add(screen);
        when(manager.getFieldScreens()).thenReturn(new ArrayList<>(all));
        return screen;
    }

    private static FieldScreenTab tab(int fields) {
        FieldScreenTab tab = mock(FieldScreenTab.class);
        List<FieldScreenLayoutItem> items = new ArrayList<>();
        for (int i = 0; i < fields; i++) items.add(mock(FieldScreenLayoutItem.class));
        when(tab.getFieldScreenLayoutItems()).thenReturn(items);
        return tab;
    }

    private static List<Long> ids(ScreenListResponse response) {
        return response.getScreens().stream().map(ScreenListEntry::getId).collect(Collectors.toList());
    }

    @Test
    public void findsEmptyCommentScreenByNameSubstringInAnyCase() {
        screen(10418L, "Review Screen", "transition", tab(3));
        screen(10500L, "! Comment Screen - 2", null);
        screen(10501L, "Other", "", tab(1), tab(0));

        ScreenListResponse response = catalog.list("  cOmMeNt screen ", null);

        assertEquals(1, response.getTotal());
        ScreenListEntry entry = response.getScreens().get(0);
        assertEquals(Long.valueOf(10500L), entry.getId());
        assertEquals("! Comment Screen - 2", entry.getName());
        assertNull(entry.getDescription());
        assertEquals(0, entry.getTabCount());
        assertEquals(0, entry.getFieldCount());
    }

    @Test
    public void findsByIdSubstringAndCountsFieldsAcrossAllTabs() {
        screen(10418L, "Review", "d", tab(3), tab(0), tab(2));
        screen(20000L, "Zzz", null, tab(9));

        ScreenListResponse response = catalog.list("0418", 5);

        assertEquals(1, response.getTotal());
        ScreenListEntry entry = response.getScreens().get(0);
        assertEquals(3, entry.getTabCount());
        assertEquals(5, entry.getFieldCount());
        assertEquals("d", entry.getDescription());
    }

    @Test
    public void totalCountsEveryMatchWhileLimitCutsTheListOrderedByNameThenId() {
        screen(3L, "b screen", null);
        screen(2L, "B screen", null);
        screen(1L, "c screen", null);
        screen(4L, "A screen", null);
        screen(5L, "unrelated", null);

        ScreenListResponse response = catalog.list("SCREEN", 3);

        assertEquals(4, response.getTotal());
        assertEquals(Arrays.asList(4L, 2L, 3L), ids(response));
    }

    @Test
    public void blankOrMissingQueryListsEverythingWithDefaultLimit20() {
        for (long i = 1; i <= 25; i++) screen(i, String.format("S%02d", i), null);

        assertEquals(25, catalog.list(null, null).getTotal());
        assertEquals(20, catalog.list(null, null).getScreens().size());
        assertEquals(25, catalog.list("   ", null).getTotal());
        assertEquals(25, catalog.list("", 100).getScreens().size());
        assertEquals(1, catalog.list(null, 1).getScreens().size());
    }

    @Test
    public void queryIsALiteralNotARegexOrWildcard() {
        screen(1L, "a.b", null);
        screen(2L, "axb", null);
        screen(3L, "Fix (v1)", null);

        assertEquals(Collections.singletonList(1L), ids(catalog.list("a.b", null)));
        assertEquals(0, catalog.list(".*", null).getTotal());
        assertEquals(Collections.singletonList(3L), ids(catalog.list("(v1)", null)));
    }

    @Test
    public void tabsAreReadOnlyForTheReturnedPage() {
        FieldScreen first = screen(1L, "a", null, tab(1));
        FieldScreen second = screen(2L, "b", null, tab(1));

        catalog.list(null, 1);

        verify(first).getTabs();
        verify(second, never()).getTabs();
    }

    @Test
    public void invalidLimitIsRejected() {
        screen(1L, "a", null);
        for (int limit : new int[] {0, -1, 101}) {
            try { catalog.list(null, limit); fail("limit " + limit); }
            catch (InvalidRequestException expected) { }
        }
    }

    @Test
    public void nonAdministratorIsRefusedBeforeAnyRead() {
        doThrow(new SecurityException("admin only")).when(guard).requireAdministrator();
        try { catalog.list(null, null); fail(); }
        catch (SecurityException expected) { }
        verifyNoInteractions(manager);
    }

    @Test
    public void responseShapeHasNoFieldList() throws Exception {
        screen(1L, "a", null, tab(2));
        JsonNode json = new ObjectMapper().valueToTree(catalog.list(null, null));
        assertEquals(1, json.get("total").asInt());
        JsonNode entry = json.get("screens").get(0);
        assertEquals(Arrays.asList("description", "fieldCount", "id", "name", "tabCount"),
                new ArrayList<>(new java.util.TreeSet<>(iterate(entry))));
    }

    private static List<String> iterate(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
