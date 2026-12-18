package ru.rasulov.workflow.impl.condition;

import com.atlassian.jira.component.ComponentAccessor;
import com.atlassian.jira.issue.Issue;
import com.atlassian.jira.issue.changehistory.ChangeHistoryManager;
import com.atlassian.jira.issue.history.ChangeItemBean;
import com.atlassian.jira.workflow.condition.AbstractJiraCondition;
import com.opensymphony.module.propertyset.PropertySet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The workflow condition behind the {@code previous_status} template of {@code configure_workflow}: lets a transition
 * run only when the issue came from a status, or has been in it before (or, inverted, when it has not). It reads the
 * status history of the one issue that is being checked, with one call to {@link ChangeHistoryManager}, and decides
 * with {@link PreviousStatusHistory}. An issue or history that cannot be read never allows the transition.
 */
public class PreviousStatusCondition extends AbstractJiraCondition {

    private static final Logger LOG = LoggerFactory.getLogger(PreviousStatusCondition.class);
    private static final String STATUS = "status";

    private final Supplier<ChangeHistoryManager> history;

    /** Created by Jira from the workflow descriptor. */
    public PreviousStatusCondition() {
        this(ComponentAccessor::getChangeHistoryManager);
    }

    PreviousStatusCondition(ChangeHistoryManager history) {
        this(() -> history);
    }

    private PreviousStatusCondition(Supplier<ChangeHistoryManager> history) {
        this.history = history;
    }

    @Override
    @SuppressWarnings("rawtypes")
    public boolean passesCondition(Map transientVars, Map args, PropertySet ps) {
        PreviousStatusHistory.Spec spec = PreviousStatusHistory.parse(args);
        if (spec == null) return PreviousStatusHistory.unreadable("arguments of the condition are not in the exact form");
        List<ChangeItemBean> items;
        try {
            Issue issue = getIssue(transientVars);
            if (issue == null || issue.getId() == null) return PreviousStatusHistory.unreadable("no issue to check");
            items = history.get().getChangeItemsForField(issue, STATUS);
        } catch (RuntimeException e) {
            LOG.debug("previous_status: reading the history failed", e);
            return PreviousStatusHistory.unreadable("reading failed: " + e.getClass().getSimpleName());
        }
        return PreviousStatusHistory.allows(items, spec.statusId(), spec.mode(), spec.invert());
    }
}
