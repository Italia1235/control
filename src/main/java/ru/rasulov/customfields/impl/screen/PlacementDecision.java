package ru.rasulov.customfields.impl.screen;

import ru.rasulov.common.api.dto.screen.FieldPlace;
import ru.rasulov.common.impl.screen.ScreenLayout;
import ru.rasulov.customfields.api.dto.screen.FieldPosition;
import ru.rasulov.customfields.api.dto.screen.PlacementFallback;

import java.util.ArrayList;
import java.util.List;

/**
 * Where a field belongs on a screen: right after the anchor on the anchor's tab; with no anchor on the screen, first
 * or last on the first tab. The one rule behind {@code placementStatus}/{@code targetPlacement} of
 * {@code plan_field_screens} and behind {@code ensurePlacement} of {@code add_field_to_screens}. Order is the native
 * position of tabs and of fields in a tab; a field or an anchor seen twice counts at its first place.
 */
final class PlacementDecision {

    /** A place on a screen: the index of the tab and of the item in it, both in native order. */
    record Spot(int tab, int index) { }

    /** First place of the field, {@code null} when it is not on the screen. */
    final Spot field;
    /** First place of the anchor, {@code null} when it is not on the screen. */
    final Spot anchor;
    /** The field is on the screen and stands where the rule puts it. */
    final boolean inPlace;
    /** Index of the tab the field belongs on: the anchor's, else the first. */
    final int targetTab;
    /** {@code AFTER} the anchor, else {@code FIRST} or {@code LAST} as the fallback says. */
    final FieldPlace place;

    private PlacementDecision(Spot field, Spot anchor, boolean inPlace, int targetTab, FieldPlace place) {
        this.field = field;
        this.anchor = anchor;
        this.inPlace = inPlace;
        this.targetTab = targetTab;
        this.place = place;
    }

    /** {@code tabs} must not be empty: a screen without tabs has no place for anything. */
    static PlacementDecision of(List<ScreenLayout.Tab> tabs, String fieldId, String anchorId, PlacementFallback fallback) {
        Spot field = find(tabs, fieldId);
        Spot anchor = find(tabs, anchorId);
        boolean inPlace;
        if (field == null) {
            inPlace = false;
        } else if (anchor != null) {
            inPlace = field.tab() == anchor.tab() && field.index() == anchor.index() + 1;
        } else if (fallback == PlacementFallback.LAST) {
            inPlace = field.tab() == 0 && field.index() == tabs.get(0).items().size() - 1;
        } else {
            inPlace = field.tab() == 0 && field.index() == 0;
        }
        FieldPlace place = anchor != null ? FieldPlace.AFTER
                : fallback == PlacementFallback.LAST ? FieldPlace.LAST : FieldPlace.FIRST;
        return new PlacementDecision(field, anchor, inPlace, anchor != null ? anchor.tab() : 0, place);
    }

    /** Index in the target tab at which the field is inserted once it has been taken out of its old place. */
    int insertionIndex(List<ScreenLayout.Tab> tabs) {
        ScreenLayout.Tab target = tabs.get(targetTab);
        boolean takenFromTarget = field != null && field.tab() == targetTab;
        switch (place) {
            case AFTER:
                boolean anchorShifts = takenFromTarget && field.index() < anchor.index();
                return anchor.index() - (anchorShifts ? 1 : 0) + 1;
            case LAST:
                return target.items().size() - (takenFromTarget ? 1 : 0);
            default:
                return 0;
        }
    }

    /** The first place of the field by tab order, then by position in the tab; {@code null} when it is not there. */
    static Spot find(List<ScreenLayout.Tab> tabs, String fieldId) {
        for (int t = 0; t < tabs.size(); t++) {
            List<ScreenLayout.Item> items = tabs.get(t).items();
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).fieldId().equals(fieldId)) {
                    return new Spot(t, i);
                }
            }
        }
        return null;
    }

    /** Tab and Jira's native position, as {@code get_screen_contents} shows them; {@code null} for no place. */
    static FieldPosition positionOf(List<ScreenLayout.Tab> tabs, Spot spot) {
        if (spot == null) {
            return null;
        }
        ScreenLayout.Tab tab = tabs.get(spot.tab());
        return new FieldPosition(tab.id(), tab.name(), tab.items().get(spot.index()).position());
    }

    /** The layout with the item at {@code spot} taken out and the tab renumbered; other tabs are as they were. */
    static ScreenLayout without(ScreenLayout layout, Spot spot) {
        List<ScreenLayout.Item> items = new ArrayList<ScreenLayout.Item>(layout.tabs().get(spot.tab()).items());
        items.remove(spot.index());
        return replace(layout, spot.tab(), items);
    }

    /**
     * The layout a successful move leaves: the item at {@code spot} taken out, then a new item (no layout id yet) for
     * the field inserted at {@code index} of tab {@code targetTab}. Positions of a changed tab are 0..n-1.
     */
    static ScreenLayout moved(ScreenLayout layout, Spot spot, String fieldId, int targetTab, int index, boolean shownWhenEmpty) {
        ScreenLayout without = without(layout, spot);
        List<ScreenLayout.Item> items = new ArrayList<ScreenLayout.Item>(without.tabs().get(targetTab).items());
        items.add(index, new ScreenLayout.Item(null, fieldId, index, shownWhenEmpty));
        return replace(without, targetTab, items);
    }

    /** Same tabs with the same fields in the same order; raw positions and item ids are not compared. */
    static boolean sameOrder(ScreenLayout a, ScreenLayout b) {
        if (a.tabs().size() != b.tabs().size()) return false;
        for (int t = 0; t < a.tabs().size(); t++) {
            ScreenLayout.Tab left = a.tabs().get(t), right = b.tabs().get(t);
            if (!java.util.Objects.equals(left.id(), right.id()) || left.items().size() != right.items().size()) return false;
            for (int i = 0; i < left.items().size(); i++) {
                if (!left.items().get(i).fieldId().equals(right.items().get(i).fieldId())) return false;
            }
        }
        return true;
    }

    private static ScreenLayout replace(ScreenLayout layout, int tab, List<ScreenLayout.Item> items) {
        List<ScreenLayout.Item> positioned = new ArrayList<ScreenLayout.Item>(items.size());
        for (int i = 0; i < items.size(); i++) {
            ScreenLayout.Item item = items.get(i);
            positioned.add(new ScreenLayout.Item(item.layoutItemId(), item.fieldId(), i, item.shownWhenEmpty()));
        }
        List<ScreenLayout.Tab> tabs = new ArrayList<ScreenLayout.Tab>(layout.tabs());
        ScreenLayout.Tab old = tabs.get(tab);
        tabs.set(tab, new ScreenLayout.Tab(old.id(), old.name(), old.position(), positioned));
        return new ScreenLayout(layout.id(), layout.name(), layout.description(), tabs);
    }
}
