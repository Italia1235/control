package ru.rasulov.customfields.impl.screen;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.common.impl.screen.ScreenLayout;
import ru.rasulov.customfields.api.dto.screen.FieldDestination;
import ru.rasulov.customfields.api.dto.screen.FieldPosition;
import ru.rasulov.customfields.api.dto.screen.PlacementFallback;
import ru.rasulov.customfields.api.dto.screen.ScreenErrorCode;
import ru.rasulov.customfields.api.dto.screen.ScreenResult;
import ru.rasulov.customfields.api.dto.screen.ScreenTarget;
import ru.rasulov.common.api.dto.screen.FieldPlace;
import ru.rasulov.common.impl.screen.ScreenTabPositions;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Adds an absent field to an existing tab at an index; an omitted place means LAST. Gapped tabs are renumbered first.
 * {@link #ensure} also moves a present field to the place a {@link PlacementDecision} gives, with a read-back of the
 * whole layout and a classified outcome when Jira fails in the middle.
 */
@Named
public class ScreenWriter {

    private static final Logger log = LoggerFactory.getLogger(ScreenWriter.class);

    private final FieldScreenManager screenManager;

    @Inject
    public ScreenWriter(@ComponentImport FieldScreenManager screenManager) {
        this.screenManager = screenManager;
    }

    /**
     * Never throws for a bad screen or tab: the problem is the result, so the other screens still get done. A failure of
     * the Jira call itself is a result too, never an exception: the caller must keep what earlier screens already got.
     * Before the first write it is FAILED ("nothing was changed"); once a write may have started it is UNKNOWN.
     */
    public ScreenResult add(String fieldId, ScreenTarget target, boolean dryRun) {
        Progress progress = new Progress();
        if (dryRun) return addChecked(fieldId, target, true, progress);
        try {
            return addChecked(fieldId, target, false, progress);
        } catch (RuntimeException failure) {
            return interrupted(fieldId, target.getScreenId(), progress, failure);
        }
    }

    /**
     * The result of {@link #ensure} for one screen. {@code stop} is set whenever Jira failed on this screen, whatever
     * the classified outcome is: nothing may be written to the screens after it.
     */
    public record Placement(ScreenResult result, boolean stop) { }

    /**
     * Puts the field where the rule gives: added when it is absent, moved when it is on the screen but not there, left
     * alone when it already is. Like {@link #add}, never throws for Jira's failures: the result says what is known.
     * {@code anchorId} is the normalized id of the anchor field.
     */
    public Placement ensure(String fieldId, Long screenId, String anchorId, PlacementFallback fallback, boolean dryRun) {
        if (screenId == null) {
            return new Placement(ScreenResult.failed(null, null, ScreenErrorCode.VALIDATION_ERROR,
                    "A screen needs a 'screenId' from the screen plan."), false);
        }
        Progress progress = new Progress();
        Move move = new Move();
        if (dryRun) {
            return new Placement(ensureChecked(fieldId, screenId, anchorId, fallback, true, progress, move), false);
        }
        try {
            return new Placement(ensureChecked(fieldId, screenId, anchorId, fallback, false, progress, move), false);
        } catch (RuntimeException failure) {
            ScreenResult result;
            try {
                result = move.before == null
                        ? interrupted(fieldId, screenId, progress, failure)
                        : afterFailedMove(fieldId, screenId, progress, move, failure);
            } catch (RuntimeException unclassified) {
                log.error("Could not classify the failure of {} on screen {}", fieldId, screenId, unclassified);
                result = ScreenResult.unknown(screenId, progress.screenName, "The write to screen " + screenId
                        + " failed and the screen could not be examined: " + (failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage()) + ". Read the screen before any retry.");
            }
            return new Placement(result, true);
        }
    }

    private static final class Progress {
        String screenName;
        boolean writeStarted;
    }

    /** What a move in progress needs to classify a failure: the layout before, the one it should leave, the old place. */
    private static final class Move {
        ScreenLayout before;
        ScreenLayout expected;
        PlacementDecision.Spot spot;
        Long sourceTabId;
        Long targetTabId;
        int sourceIndex;
        boolean shownWhenEmpty;
        FieldPosition from;
        FieldDestination to;
    }

    private ScreenResult interrupted(String fieldId, Long screenId, Progress progress, RuntimeException failure) {
        String why = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        log.error("Adding {} to screen {} failed (write started: {})", fieldId, screenId, progress.writeStarted, failure);
        if (!progress.writeStarted) {
            return ScreenResult.failed(screenId, progress.screenName, ScreenErrorCode.JIRA_ERROR,
                    "Jira failed before any change to screen " + screenId + ": " + why + ". Nothing was changed on this screen.");
        }
        return ScreenResult.unknown(screenId, progress.screenName, "The write to screen " + screenId
                + " started but was not confirmed: " + why + ". " + observed(fieldId, screenId)
                + " Read the screen before any retry.");
    }

    private String observed(String fieldId, Long screenId) {
        try {
            screenManager.refresh();
            FieldScreen now = screenManager.getFieldScreen(screenId);
            if (now == null) return "The screen could not be found afterwards.";
            return now.containsField(fieldId) ? "The field is on the screen now." : "The field is not on the screen now.";
        } catch (RuntimeException unreadable) {
            return "The screen could not be read afterwards.";
        }
    }

    private ScreenResult addChecked(String fieldId, ScreenTarget target, boolean dryRun, Progress progress) {
        Long screenId = target == null ? null : target.getScreenId();
        if (screenId == null) {
            return ScreenResult.failed(null, null, ScreenErrorCode.VALIDATION_ERROR,
                    "A screen needs a 'screenId' from the screen plan.");
        }
        String problem = placementProblem(target);
        if (problem != null) return ScreenResult.failed(screenId, null, ScreenErrorCode.VALIDATION_ERROR, problem);
        screenManager.refresh();
        FieldScreen screen = screenManager.getFieldScreen(screenId);
        if (screen == null) {
            return ScreenResult.failed(screenId, null, ScreenErrorCode.UNKNOWN_SCREEN,
                    "No screen has the id " + screenId + ". Use an id from the screen plan.");
        }
        progress.screenName = screen.getName();
        if (screen.containsField(fieldId)) {
            return ScreenResult.alreadyPresent(screenId, screen.getName());
        }
        FieldScreenTab tab = chooseTab(screen, target.getTab());
        if (tab == null) {
            return ScreenResult.failed(screenId, screen.getName(), ScreenErrorCode.UNKNOWN_TAB, tabProblem(screen, target));
        }
        ScreenLayout before = ScreenLayout.of(screen);
        // An omitted place is LAST: the same normalized indexed insertion, so the field really ends up last.
        int index = insertionIndex(before.tab(tab.getId()), target);
        if (index < 0) return ScreenResult.failed(screenId, screen.getName(), ScreenErrorCode.UNKNOWN_ANCHOR,
                "The anchor '" + target.getAnchor() + "' is not on target tab '" + tab.getName() + "'. Use an exact field ID from get_screen_contents.");
        if (dryRun) {
            return ScreenResult.wouldAdd(screenId, screen.getName(), tab.getName());
        }
        insertChecked(fieldId, screenId, tab, before, index, progress);
        log.info("Added {} to screen {} ({}), tab '{}'", fieldId, screenId, screen.getName(), tab.getName());
        return ScreenResult.added(screenId, screen.getName(), tab.getName());
    }

    /** The write of an absent field at {@code index} of the tab, renumbering a gapped tab first, with a full readback. */
    private void insertChecked(String fieldId, Long screenId, FieldScreenTab tab, ScreenLayout before, int index,
                               Progress progress) {
        Long tabId = tab.getId();
        verifyIndices(tab, before.tab(tabId));
        progress.writeStarted = true;
        // Jira's indexed add renumbers only the tail: make the tab's positions 0..n-1 first (order unchanged).
        if (ScreenTabPositions.normalize(tab)) verifyIndices(tab, before.tab(tabId));
        // SPIKE §9 п.3: indexed add inserts and stores per bytecode; live persistence is unverified.
        tab.addFieldScreenLayoutItem(fieldId, index);
        verifyScreen(before, screenId, tabId, fieldId, index);
    }

    private ScreenResult ensureChecked(String fieldId, Long screenId, String anchorId, PlacementFallback fallback,
                                       boolean dryRun, Progress progress, Move move) {
        screenManager.refresh();
        FieldScreen screen = screenManager.getFieldScreen(screenId);
        if (screen == null) {
            return ScreenResult.failed(screenId, null, ScreenErrorCode.UNKNOWN_SCREEN,
                    "No screen has the id " + screenId + ". Use an id from the screen plan.");
        }
        progress.screenName = screen.getName();
        ScreenLayout before = ScreenLayout.of(screen);
        if (before.tabs().isEmpty()) {
            return ScreenResult.failed(screenId, screen.getName(), ScreenErrorCode.UNKNOWN_TAB,
                    "The screen has no tab to put the field on.");
        }
        PlacementDecision decision = PlacementDecision.of(before.tabs(), fieldId, anchorId, fallback);
        ScreenLayout.Tab targetTab = before.tabs().get(decision.targetTab);
        int index = decision.insertionIndex(before.tabs());
        FieldDestination to = new FieldDestination(targetTab.id(), targetTab.name(), decision.place,
                decision.place == FieldPlace.AFTER ? anchorId : null);
        if (decision.field == null) {
            if (dryRun) return ScreenResult.wouldAdd(screenId, screen.getName(), to);
            insertChecked(fieldId, screenId, nativeTab(screen, targetTab.id()), before, index, progress);
            log.info("Added {} to screen {} ({}), tab '{}'", fieldId, screenId, screen.getName(), targetTab.name());
            return ScreenResult.added(screenId, screen.getName(), to);
        }
        FieldPosition from = PlacementDecision.positionOf(before.tabs(), decision.field);
        if (decision.inPlace) return ScreenResult.alreadyOk(screenId, screen.getName(), from);
        if (dryRun) return ScreenResult.wouldMove(screenId, screen.getName(), from, to);

        ScreenLayout.Tab sourceTab = before.tabs().get(decision.field.tab());
        boolean shown = sourceTab.items().get(decision.field.index()).shownWhenEmpty();
        move.before = before;
        move.expected = PlacementDecision.moved(before, decision.field, fieldId, decision.targetTab, index, shown);
        move.spot = decision.field;
        move.sourceTabId = sourceTab.id();
        move.targetTabId = targetTab.id();
        move.sourceIndex = decision.field.index();
        move.shownWhenEmpty = shown;
        move.from = from;
        move.to = to;
        moveChecked(fieldId, screenId, screen, move, index, progress);
        log.info("Moved {} on screen {} ({}) to tab '{}'", fieldId, screenId, screen.getName(), targetTab.name());
        return ScreenResult.moved(screenId, screen.getName(), from, to, null);
    }

    /** Remove from the old place, insert at the new one, read the whole layout back and compare it with the expected. */
    private void moveChecked(String fieldId, Long screenId, FieldScreen screen, Move move, int index, Progress progress) {
        FieldScreenTab source = nativeTab(screen, move.sourceTabId);
        FieldScreenTab target = nativeTab(screen, move.targetTabId);
        verifyIndices(source, move.before.tab(move.sourceTabId));
        verifyIndices(target, move.before.tab(move.targetTabId));
        progress.writeStarted = true;
        // Jira's indexed add renumbers only the tail: renumber the target tab 0..n-1 first (order unchanged), before the
        // removal, so that a failure here cannot leave the field off the screen.
        if (ScreenTabPositions.normalize(target)) verifyIndices(target, move.before.tab(move.targetTabId));
        // SPIKE §9 п.2: native remove resequences and stores; live persistence remains unverified.
        source.removeFieldScreenLayoutItem(move.sourceIndex);
        // SPIKE §9 п.3: indexed add inserts and stores per bytecode; live persistence is unverified.
        target.addFieldScreenLayoutItem(fieldId, index);
        keepShownWhenEmpty(target, index, fieldId, move.shownWhenEmpty);
        // SPIKE §9 п.6: local refresh/readback is assumed sufficient; second-node DC propagation is unverified.
        screenManager.refresh();
        FieldScreen persisted = screenManager.getFieldScreen(screenId);
        if (persisted == null) throw new IllegalStateException("Screen disappeared after the move: " + screenId);
        if (!matchesMove(move, ScreenLayout.of(persisted))) {
            throw new IllegalStateException("Screen changed beyond the requested move.");
        }
    }

    /** The new item keeps what the old one showed when empty. */
    private static void keepShownWhenEmpty(FieldScreenTab tab, int index, String fieldId, boolean shownWhenEmpty) {
        FieldScreenLayoutItem item = tab.getFieldScreenLayoutItem(index);
        if (item == null || !fieldId.equals(item.getFieldId())) {
            throw new IllegalStateException("The inserted field is not at index " + index + ".");
        }
        if (item.isShownWhenEmpty() != shownWhenEmpty) {
            item.setShowWhenEmpty(shownWhenEmpty);
            item.store();
        }
    }

    /** The whole layout is the expected one and the two tabs the move touched have positions 0..n-1. */
    private static boolean matchesMove(Move move, ScreenLayout actual) {
        return move.expected.matches(actual)
                && ScreenTabPositions.isSequential(actual.tab(move.sourceTabId))
                && ScreenTabPositions.isSequential(actual.tab(move.targetTabId));
    }

    /**
     * Jira failed in the middle of a move, or the layout read back is not the expected one. The screen is read again and
     * only what it shows decides; nothing is ever added blindly. The four outcomes: nothing changed (FAILED); the move was
     * saved (MOVED, the whole layout confirms it); the field is gone and everything else is as it was (one restoration,
     * FAILED when it reads back as the original, UNKNOWN otherwise); anything else (UNKNOWN, nothing is written).
     */
    private ScreenResult afterFailedMove(String fieldId, Long screenId, Progress progress, Move move,
                                         RuntimeException failure) {
        String why = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        log.error("Moving {} on screen {} failed", fieldId, screenId, failure);
        ScreenLayout actual;
        try {
            screenManager.refresh();
            FieldScreen now = screenManager.getFieldScreen(screenId);
            if (now == null) {
                return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: "
                        + why + ". The screen could not be found afterwards. Read the screen before any retry.");
            }
            actual = ScreenLayout.of(now);
        } catch (RuntimeException unreadable) {
            return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: "
                    + why + ". The screen could not be read afterwards. Read the screen before any retry.");
        }
        if (PlacementDecision.sameOrder(actual, move.before)) {
            return ScreenResult.failed(screenId, progress.screenName, ScreenErrorCode.JIRA_ERROR,
                    "Jira failed while moving the field on screen " + screenId + ": " + why
                            + ". Nothing was changed on this screen: the field is where it was.");
        }
        if (matchesMove(move, actual)) {
            return ScreenResult.moved(screenId, progress.screenName, move.from, move.to,
                    "Jira reported an error after the move was saved (" + why + "); the whole layout was read back "
                            + "and the field is in its new place.");
        }
        // "Gone" means gone from the whole screen: a duplicate left on another tab is not a field to put back.
        if (PlacementDecision.find(actual.tabs(), fieldId) == null
                && PlacementDecision.sameOrder(actual, PlacementDecision.without(move.before, move.spot))) {
            return restore(fieldId, screenId, progress, move, why);
        }
        return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: " + why
                + ". The screen is neither as it was nor as planned, so nothing more was written. "
                + "Read the screen before any retry.");
    }

    /** The field was taken out and nothing else changed: one attempt to put it back on its old tab at its old index. */
    private ScreenResult restore(String fieldId, Long screenId, Progress progress, Move move, String why) {
        try {
            FieldScreen screen = screenManager.getFieldScreen(screenId);
            ScreenLayout current = ScreenLayout.of(screen);
            FieldScreenTab tab = nativeTab(screen, move.sourceTabId);
            verifyIndices(tab, current.tab(move.sourceTabId));
            ScreenTabPositions.normalize(tab);
            tab.addFieldScreenLayoutItem(fieldId, move.sourceIndex);
            keepShownWhenEmpty(tab, move.sourceIndex, fieldId, move.shownWhenEmpty);
            screenManager.refresh();
            FieldScreen persisted = screenManager.getFieldScreen(screenId);
            if (persisted == null) {
                return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: "
                        + why + ". The field was put back, but the screen could not be found afterwards. "
                        + "Read the screen before any retry.");
            }
            ScreenLayout actual = ScreenLayout.of(persisted);
            if (PlacementDecision.sameOrder(actual, move.before)
                    && ScreenTabPositions.isSequential(actual.tab(move.sourceTabId))) {
                log.info("Restored {} on screen {} after a failed move", fieldId, screenId);
                return ScreenResult.failed(screenId, progress.screenName, ScreenErrorCode.JIRA_ERROR,
                        "Jira failed while moving the field on screen " + screenId + ": " + why
                                + ". The field was returned to its previous place; the screen is as it was.");
            }
            return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: "
                    + why + ". The field was put back, but the layout read back differs from the original. "
                    + "Read the screen before any retry.");
        } catch (RuntimeException restoreFailure) {
            log.error("Restoring {} on screen {} failed", fieldId, screenId, restoreFailure);
            return ScreenResult.unknown(screenId, progress.screenName, "The move on screen " + screenId + " failed: "
                    + why + ". Putting the field back failed too: " + (restoreFailure.getMessage() == null
                    ? restoreFailure.getClass().getSimpleName() : restoreFailure.getMessage())
                    + ". The field may be missing from the screen. Read the screen before any retry.");
        }
    }

    private static FieldScreenTab nativeTab(FieldScreen screen, Long id) {
        for (FieldScreenTab tab : screen.getTabs()) if (Objects.equals(id, tab.getId())) return tab;
        throw new IllegalStateException("Screen tab disappeared: " + id);
    }

    private void verifyScreen(ScreenLayout before, Long screenId, Long tabId, String fieldId, int index) {
        // SPIKE §9 п.6: local refresh/readback is assumed sufficient; second-node DC cache propagation is unverified.
        screenManager.refresh();
        FieldScreen persisted = screenManager.getFieldScreen(screenId);
        if (persisted == null) throw new IllegalStateException("Screen disappeared after field addition: " + screenId);
        // Read by saved position, as the screen itself does: expected order, new field in place, positions 0..n-1.
        ScreenLayout actual = ScreenLayout.of(persisted);
        if (!before.insert(tabId, fieldId, index, false).matches(actual)
                || !ScreenTabPositions.isSequential(actual.tab(tabId)))
            throw new IllegalStateException("Screen changed beyond the requested field addition.");
    }

    /** Canonical raw-position snapshots for positioned add plans, read after one refresh; null for a missing screen. */
    public List<String> fingerprints(List<Long> screenIds) {
        screenManager.refresh();
        List<String> result = new ArrayList<String>(screenIds.size());
        for (Long id : screenIds) {
            FieldScreen screen = id == null ? null : screenManager.getFieldScreen(id);
            result.add(screen == null ? null : ScreenLayout.of(screen).fingerprint());
        }
        return result;
    }

    private static String placementProblem(ScreenTarget target) {
        FieldPlace place = target.getPlace();
        if (place == FieldPlace.UP || place == FieldPlace.DOWN) return "UP and DOWN are only supported by edit_screen_layout moves.";
        boolean anchored = place == FieldPlace.BEFORE || place == FieldPlace.AFTER;
        if (anchored && (target.getAnchor() == null || target.getAnchor().trim().isEmpty()))
            return "BEFORE and AFTER require a nonblank anchor field ID.";
        if (!anchored && target.getAnchor() != null) return "anchor is only allowed with BEFORE or AFTER.";
        return null;
    }

    private static int insertionIndex(ScreenLayout.Tab tab, ScreenTarget target) {
        if (target.getPlace() == null) return tab.items().size();
        return switch (target.getPlace()) {
            case FIRST -> 0;
            case LAST -> tab.items().size();
            case BEFORE, AFTER -> {
                String anchor = target.getAnchor().trim();
                if (anchor.chars().allMatch(c -> c >= '0' && c <= '9')) anchor = "customfield_" + anchor;
                int found = -1;
                for (int i = 0; i < tab.items().size(); i++) if (anchor.equals(tab.items().get(i).fieldId())) { found = i; break; }
                yield found < 0 ? -1 : found + (target.getPlace() == FieldPlace.AFTER ? 1 : 0);
            }
            default -> throw new IllegalArgumentException("Unsupported add placement.");
        };
    }

    private static void verifyIndices(FieldScreenTab tab, ScreenLayout.Tab expected) {
        List<FieldScreenLayoutItem> items = tab.getFieldScreenLayoutItems();
        if (items.size() != expected.items().size()) throw new IllegalStateException("Target tab size changed before field addition.");
        for (int i = 0; i < items.size(); i++) {
            FieldScreenLayoutItem indexed = tab.getFieldScreenLayoutItem(i);
            String field = expected.items().get(i).fieldId();
            if (!field.equals(items.get(i).getFieldId()) || indexed == null || !field.equals(indexed.getFieldId()))
                throw new IllegalStateException("Target tab index changed before field addition.");
        }
    }

    /** The first tab when none is asked for; else by id or by name ignoring case. {@code null} if there is none. */
    private static FieldScreenTab chooseTab(FieldScreen screen, String wanted) {
        List<FieldScreenTab> tabs = screen.getTabs();
        if (tabs.isEmpty()) {
            return null;
        }
        String text = wanted == null ? "" : wanted.trim();
        if (text.isEmpty()) {
            return tabs.get(0);
        }
        for (FieldScreenTab tab : tabs) {
            if (text.equals(String.valueOf(tab.getId())) || text.equalsIgnoreCase(tab.getName())) {
                return tab;
            }
        }
        return null;
    }

    private static String tabProblem(FieldScreen screen, ScreenTarget target) {
        List<String> names = new ArrayList<String>();
        for (FieldScreenTab tab : screen.getTabs()) {
            names.add("'" + tab.getName() + "'");
        }
        if (names.isEmpty()) {
            return "The screen has no tab to put the field on.";
        }
        return "The screen has no tab '" + target.getTab() + "'. Its tabs: " + String.join(", ", names)
                + ". Leave 'tab' out to use the first one.";
    }
}
