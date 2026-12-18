package ru.rasulov.workflow.impl.condition;

import com.atlassian.jira.issue.history.ChangeItemBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The decision of the {@code previous_status} workflow condition, without any Jira service: from the status changes of
 * one issue, whether the issue came into its current status directly from a status, or has left a status at least once.
 * The status is compared by ID only. Whatever cannot be read for certain gives {@code false} whether the condition is
 * inverted or not: a transition is never allowed on a history that could not be read.
 */
public final class PreviousStatusHistory {

    /** The class stored in the {@code class.name} argument of the condition descriptor. */
    public static final String CONDITION_CLASS = "ru.rasulov.workflow.impl.condition.PreviousStatusCondition";
    public static final String ARG_CLASS = "class.name";
    public static final String ARG_STATUS_ID = "statusId";
    public static final String ARG_MODE = "mode";
    public static final String ARG_INVERT = "invert";
    /** The only arguments of the condition descriptor. */
    public static final Set<String> ARGS = Set.of(ARG_CLASS, ARG_STATUS_ID, ARG_MODE, ARG_INVERT);
    /** The Jira ID of a status: 1 to 18 digits. */
    public static final Pattern STATUS_ID = Pattern.compile("[0-9]{1,18}");

    private static final Logger LOG = LoggerFactory.getLogger(PreviousStatusHistory.class);

    /** Which statuses of the history count. */
    public enum Mode {
        /** The status the issue came from at its last status change. */
        IMMEDIATELY_PREVIOUS,
        /** Any status the issue has left; the current stay does not count. */
        ANY_PREVIOUS;

        /** The mode of this exact name; null for anything else. */
        public static Mode of(String name) {
            for (Mode mode : values()) if (mode.name().equals(name)) return mode;
            return null;
        }
    }

    /** The arguments of a condition in the exact form: the status ID, the mode and whether the answer is inverted. */
    public record Spec(String statusId, Mode mode, boolean invert) { }

    private PreviousStatusHistory() { }

    /** The arguments in the exact form of the descriptor (no missing and no extra argument, valid values); null for any other. */
    public static Spec parse(Map<?, ?> args) {
        if (args == null || !ARGS.equals(args.keySet())) return null;
        for (Object value : args.values()) if (!(value instanceof String)) return null;
        if (!CONDITION_CLASS.equals(args.get(ARG_CLASS))) return null;
        String statusId = (String) args.get(ARG_STATUS_ID);
        Mode mode = Mode.of((String) args.get(ARG_MODE));
        String invert = (String) args.get(ARG_INVERT);
        if (!STATUS_ID.matcher(statusId).matches() || mode == null) return null;
        if (!"true".equals(invert) && !"false".equals(invert)) return null;
        return new Spec(statusId, mode, "true".equals(invert));
    }

    /**
     * Whether the transition is allowed for an issue with these status changes ({@code status} items of one issue).
     * The items are taken in time order (the order Jira gives is kept for equal times), and an item whose status did not
     * change is dropped. False without a status change is read as "never in any status"; false, for either value of
     * {@code invert}, when the list is missing or an item cannot tell where the issue came from.
     */
    public static boolean allows(List<ChangeItemBean> items, String statusId, Mode mode, boolean invert) {
        if (items == null || statusId == null || mode == null) return unreadable("no history or arguments");
        List<ChangeItemBean> changes = new ArrayList<ChangeItemBean>(items.size());
        for (ChangeItemBean item : items) {
            if (item == null) return unreadable("empty history item");
            if (!blank(item.getFrom()) && !blank(item.getTo()) && item.getFrom().equals(item.getTo())) continue;
            changes.add(item);
        }
        changes.sort(Comparator.comparing(ChangeItemBean::getCreated, Comparator.nullsFirst(Comparator.<Timestamp>naturalOrder())));
        boolean found;
        if (mode == Mode.IMMEDIATELY_PREVIOUS) {
            if (changes.isEmpty()) {
                found = false;
            } else {
                String from = changes.get(changes.size() - 1).getFrom();
                if (blank(from)) return unreadable("last status change without a source status");
                found = from.equals(statusId);
            }
        } else {
            found = false;
            boolean unknown = false;
            for (ChangeItemBean change : changes) {
                if (blank(change.getFrom())) unknown = true;
                else if (change.getFrom().equals(statusId)) found = true;
            }
            if (!found && unknown) return unreadable("status change without a source status");
        }
        return found != invert;
    }

    /** Logs a refusal to answer (never the content of the issue) and gives the answer for it: the transition is not allowed. */
    static boolean unreadable(String reason) {
        LOG.warn("previous_status: the issue history cannot be read ({}); the transition is not available.", reason);
        return false;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
