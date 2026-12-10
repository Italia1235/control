package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.api.LookupLimits;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.screens.api.dto.ScreenListEntry;
import ru.rasulov.screens.api.dto.ScreenListResponse;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** The screens Jira has, whether or not any project's screen scheme uses them: what {@code list_screens} shows. */
@Named
public class ScreenCatalog {
    private final AdministratorGuard guard;
    private final FieldScreenManager screens;

    @Inject
    public ScreenCatalog(AdministratorGuard guard, @ComponentImport FieldScreenManager screens) {
        this.guard = guard;
        this.screens = screens;
    }

    /**
     * @param query case-insensitive substring of the screen id or name; null or blank matches every screen
     * @param limit 1..100 entries to return; null means 20
     */
    public ScreenListResponse list(String query, Integer limit) {
        guard.requireAdministrator();
        int size = size(limit);
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<FieldScreen> matching = new ArrayList<FieldScreen>();
        for (FieldScreen screen : screens.getFieldScreens()) {
            if (screen != null && matches(screen, needle)) matching.add(screen);
        }
        matching.sort(Comparator.comparing((FieldScreen screen) -> lower(screen.getName()))
                .thenComparing(FieldScreen::getId, Comparator.nullsLast(Comparator.<Long>naturalOrder())));
        List<ScreenListEntry> page = new ArrayList<ScreenListEntry>();
        // Tabs and fields are read for the returned page only, never for every match.
        for (int i = 0; i < matching.size() && i < size; i++) page.add(entry(matching.get(i)));
        return new ScreenListResponse(matching.size(), page);
    }

    private static boolean matches(FieldScreen screen, String needle) {
        if (needle.isEmpty()) return true;
        return String.valueOf(screen.getId()).contains(needle) || lower(screen.getName()).contains(needle);
    }

    private static ScreenListEntry entry(FieldScreen screen) {
        int tabs = 0, fields = 0;
        for (FieldScreenTab tab : screen.getTabs()) {
            tabs++;
            fields += tab.getFieldScreenLayoutItems().size();
        }
        return new ScreenListEntry(screen.getId(), screen.getName(), screen.getDescription(), tabs, fields);
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static int size(Integer limit) {
        if (limit == null) return LookupLimits.DEFAULT_REFERENCE_LIST_SIZE;
        if (limit < 1 || limit > LookupLimits.MAX_REFERENCE_LIST_SIZE) {
            throw new InvalidRequestException("The argument 'limit' must be a whole number from 1 to "
                    + LookupLimits.MAX_REFERENCE_LIST_SIZE + ".");
        }
        return limit;
    }
}
