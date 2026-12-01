package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenFactory;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeManager;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenScheme;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenSchemeEntity;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenSchemeManager;
import ru.rasulov.common.impl.ActionPlanCodec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * In-memory Jira model for creating a Screen Scheme. Screens: 1 "Default screen", 2 "Create screen", 3 "Edit screen",
 * 4 "View screen", 6 named "8" (so the text "8" is a name, no screen has the id 8), 20 and 21 both named "Twin" (differing in
 * case), 100 "Hundred" and 101 named "100" (so "100" is the id of screen 100). Screen Schemes: 30 "Vacation Scheme"
 * (DEFAULT 1). Issue Type Screen Scheme 20 "Some ITSS" (DEFAULT 30). The scheme list and every read of the scheme by id are
 * what Jira stores; failure switches simulate Jira errors at one call, and the schemes created here live in {@link #stored}.
 */
final class ScreenSchemeCreateWorld {
    final FieldScreenFactory factory = mock(FieldScreenFactory.class);
    final FieldScreenSchemeManager fields = mock(FieldScreenSchemeManager.class);
    final FieldScreenManager screenManager = mock(FieldScreenManager.class);
    final IssueTypeScreenSchemeManager tops = mock(IssueTypeScreenSchemeManager.class);
    final ActionPlanCodec codec = new ActionPlanCodec();
    final Map<Long, FieldScreen> screens = new LinkedHashMap<Long, FieldScreen>();
    final Map<Long, String> screenNames = new HashMap<Long, String>();
    /** The Screen Schemes Jira stores (including a scheme that has no id). */
    final List<FieldScreenScheme> stored = new ArrayList<FieldScreenScheme>();
    final List<IssueTypeScreenScheme> topCatalog = new ArrayList<IssueTypeScreenScheme>();
    /** Every write, in order: {@code createScheme name}, {@code createItem id OPERATION}, {@code removeItems id}, {@code removeScheme id}. */
    final List<String> calls = new ArrayList<String>();
    final AtomicLong sequence = new AtomicLong(1000);
    final FieldScreenScheme vacation;
    final IssueTypeScreenScheme someTop;

    /** 1-based number of the call (over the whole test) that fails; 0 disables. */
    int failCreateScheme, failCreateSchemeAfterStore, failCreateItem, failCreateItemAfterStore;
    /** The scheme is created and stored but Jira returns no id. */
    boolean noIdOnCreate;
    /** The scheme list and the read by id fail this many times after the create call was made. */
    int failReadsAfterCreate;
    boolean failReadAfterDelete, failBindingCheck;
    boolean failRemoveItems, failRemoveScheme, failRemoveSchemeAfterRemoval, swallowRemoveScheme;
    /** Runs after the scheme is stored, and after each stored row (a concurrent editor). */
    Runnable afterSchemeStored, afterItemStored;
    int refreshCalls;
    private int schemeCalls, itemCalls, readsAfterCreate;
    private boolean attempted, deleted;

    ScreenSchemeCreateWorld() {
        screen(1, "Default screen"); screen(2, "Create screen"); screen(3, "Edit screen"); screen(4, "View screen");
        screen(6, "8"); screen(20, "Twin"); screen(21, "twin"); screen(100, "Hundred"); screen(101, "100");
        when(screenManager.getFieldScreen(anyLong())).thenAnswer(call -> screens.get(call.getArgument(0)));
        when(screenManager.getFieldScreens()).thenAnswer(call -> new ArrayList<FieldScreen>(screens.values()));

        vacation = OperationScreenWorld.fieldScheme(30L, "Vacation Scheme");
        vacation.getFieldScreenSchemeItems().add(OperationScreenWorld.item(vacation, null, screens.get(1L)));
        stored.add(vacation);
        someTop = OperationScreenWorld.topScheme(20L, "Some ITSS");
        someTop.getEntities().add(OperationScreenWorld.entity(someTop, null, vacation));
        topCatalog.add(someTop);

        when(factory.createFieldScreenScheme()).thenAnswer(call -> OperationScreenWorld.fieldScheme(null, null));
        when(factory.createFieldScreenSchemeItem()).thenAnswer(call -> OperationScreenWorld.item(null, null, null));
        when(fields.getFieldScreenSchemes()).thenAnswer(call -> { readGuard(); return new ArrayList<FieldScreenScheme>(stored); });
        when(fields.getFieldScreenScheme(anyLong())).thenAnswer(call -> {
            readGuard();
            for (FieldScreenScheme value : stored) if (Objects.equals(value.getId(), call.getArgument(0))) return value;
            return null;
        });
        doAnswer(call -> { refreshCalls++; return null; }).when(fields).refresh();
        doAnswer(call -> {
            FieldScreenScheme value = call.getArgument(0);
            attempted = true;
            calls.add("createScheme " + value.getName());
            if (++schemeCalls == failCreateScheme) throw new IllegalStateException("Jira cannot create the scheme");
            if (!noIdOnCreate) value.setId(sequence.incrementAndGet());
            stored.add(value);
            if (schemeCalls == failCreateSchemeAfterStore) throw new IllegalStateException("late error after the scheme was stored");
            if (afterSchemeStored != null) afterSchemeStored.run();
            return null;
        }).when(fields).createFieldScreenScheme(any());
        doAnswer(call -> {
            FieldScreenSchemeItem value = call.getArgument(0);
            calls.add("createItem " + value.getFieldScreenScheme().getId() + " " + operation(value));
            if (++itemCalls == failCreateItem) throw new IllegalStateException("Jira cannot store the row");
            value.getFieldScreenScheme().getFieldScreenSchemeItems().add(value);
            if (itemCalls == failCreateItemAfterStore) throw new IllegalStateException("late error after the row was stored");
            if (afterItemStored != null) afterItemStored.run();
            return null;
        }).when(fields).createFieldScreenSchemeItem(any());
        doAnswer(call -> {
            FieldScreenScheme value = call.getArgument(0);
            calls.add("removeItems " + value.getId());
            if (failRemoveItems) throw new IllegalStateException("Jira cannot remove the rows");
            value.getFieldScreenSchemeItems().clear();
            return null;
        }).when(fields).removeFieldSchemeItems(any());
        doAnswer(call -> {
            FieldScreenScheme value = call.getArgument(0);
            calls.add("removeScheme " + value.getId());
            deleted = true;
            if (failRemoveScheme) throw new IllegalStateException("Jira cannot remove the scheme");
            if (swallowRemoveScheme) return null;
            stored.remove(value);
            if (failRemoveSchemeAfterRemoval) throw new IllegalStateException("late error after the scheme was removed");
            return null;
        }).when(fields).removeFieldScreenScheme(any());
        when(tops.getIssueTypeScreenSchemes(any(FieldScreenScheme.class))).thenAnswer(call -> {
            if (failBindingCheck) throw new IllegalStateException("Jira cannot read the Issue Type Screen Schemes");
            FieldScreenScheme value = call.getArgument(0);
            List<IssueTypeScreenScheme> using = new ArrayList<IssueTypeScreenScheme>();
            for (IssueTypeScreenScheme top : topCatalog) {
                for (IssueTypeScreenSchemeEntity entity : top.getEntities()) {
                    FieldScreenScheme row = entity.getFieldScreenScheme();
                    if (row != null && Objects.equals(row.getId(), value.getId()) && !using.contains(top)) using.add(top);
                }
            }
            return using;
        });
    }

    private void readGuard() {
        if (deleted && failReadAfterDelete) throw new IllegalStateException("Jira cannot read the scheme after the removal");
        if (attempted && ++readsAfterCreate <= failReadsAfterCreate) throw new IllegalStateException("Jira cannot read the schemes");
    }

    FieldScreen screen(long id, String name) {
        FieldScreen value = mock(FieldScreen.class);
        screenNames.put(id, name);
        when(value.getId()).thenReturn(id);
        when(value.getName()).thenAnswer(call -> screenNames.get(id));
        screens.put(id, value);
        return value;
    }

    void renameScreen(long id, String name) { screenNames.put(id, name); }

    void deleteScreen(long id) { screens.remove(id); }

    /** A Screen Scheme created behind Control's back. */
    FieldScreenScheme addScheme(long id, String name) {
        FieldScreenScheme value = OperationScreenWorld.fieldScheme(id, name);
        value.getFieldScreenSchemeItems().add(OperationScreenWorld.item(value, null, screens.get(1L)));
        stored.add(value);
        return value;
    }

    /** The scheme created by Control: the last stored one. */
    FieldScreenScheme created() { return stored.get(stored.size() - 1); }

    /** Connects a scheme to Issue Type Screen Scheme 20 (another editor, behind Control's back). */
    void connect(FieldScreenScheme value) {
        someTop.getEntities().add(OperationScreenWorld.entity(someTop, "5", value));
    }

    /** The rows a scheme holds: operation to screen id. */
    static Map<String, Long> table(FieldScreenScheme value) {
        Map<String, Long> table = new TreeMap<String, Long>();
        for (FieldScreenSchemeItem item : value.getFieldScreenSchemeItems()) table.put(operation(item), item.getFieldScreen().getId());
        return table;
    }

    static String operation(FieldScreenSchemeItem item) { return ScreenSchemeOperationPlan.keyOf(item); }

    boolean wrote() { return !calls.isEmpty(); }

    int storedCount() { return stored.size(); }

    /** The scheme with the id, as Jira stores it now; null when it is gone. */
    FieldScreenScheme find(Long id) {
        for (FieldScreenScheme value : stored) if (Objects.equals(value.getId(), id)) return value;
        return null;
    }
}
