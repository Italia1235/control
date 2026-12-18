package ru.rasulov.workflow.impl.migrate;

import com.atlassian.jira.issue.MutableIssue;
import com.atlassian.jira.ofbiz.OfBizDelegator;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.opensymphony.workflow.StoreException;
import com.opensymphony.workflow.spi.WorkflowEntry;
import org.ofbiz.core.entity.EntityCondition;
import org.ofbiz.core.entity.EntityConditionList;
import org.ofbiz.core.entity.EntityExpr;
import org.ofbiz.core.entity.EntityFieldMap;
import org.ofbiz.core.entity.EntityOperator;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.workflow.impl.edit.StepOccupancy;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Native lookup of the issues whose current step in a workflow is a given step, without the issue index. An issue runs
 * a workflow through an osworkflow entry ({@code Issue.workflowId}); the entry holds the workflow name, and its
 * current step rows hold the step id. The entries are read page by page and every query is bounded by one page.
 */
@Named
public class StepIssues {
    private final OfBizDelegator delegator;
    private final StepOccupancy occupancy;
    private final WorkflowManager workflowManager;

    @Inject
    public StepIssues(@ComponentImport OfBizDelegator delegator, StepOccupancy occupancy,
                      @ComponentImport WorkflowManager workflowManager) {
        this.delegator = delegator;
        this.occupancy = occupancy;
        this.workflowManager = workflowManager;
    }

    /**
     * The issues of every project whose current step is {@code stepId} in an entry of {@code workflow}. Stops as soon
     * as more than {@code limit} are found: the result is then an overflow without issue ids.
     */
    public Selection select(String workflow, int stepId, int limit) {
        List<Long> issueIds = new ArrayList<Long>();
        Map<Long, Integer> byProject = new TreeMap<Long, Integer>();
        long after = 0;
        while (true) {
            List<Long> page = occupancy.entryPage(workflow, after);
            if (page.isEmpty()) break;
            for (GenericValue issue : issuesOnStep(page, stepId)) {
                issueIds.add(issue.getLong("id"));
                byProject.merge(issue.getLong("project"), 1, Integer::sum);
            }
            if (issueIds.size() > limit) {
                return new Selection(Collections.<Long>emptyList(), Collections.<Long, Integer>emptyMap(), true);
            }
            if (page.size() < StepOccupancy.PAGE_SIZE) break;
            after = page.get(page.size() - 1);
        }
        Collections.sort(issueIds);
        return new Selection(issueIds, byProject, false);
    }

    /** The native state of one issue: its entry's workflow, its status and its current steps. */
    public State state(MutableIssue issue) {
        Long entryId = issue.getWorkflowId();
        if (entryId == null) {
            throw new IllegalStateException("Issue " + issue.getKey() + " has no workflow entry");
        }
        WorkflowEntry entry;
        try {
            entry = workflowManager.getStore().findEntry(entryId);
        } catch (StoreException e) {
            throw new IllegalStateException("Could not read workflow entry " + entryId + " of issue "
                    + issue.getKey(), e);
        }
        if (entry == null) {
            throw new IllegalStateException("Missing workflow entry " + entryId + " of issue " + issue.getKey());
        }
        Set<Integer> steps = new TreeSet<Integer>();
        for (GenericValue row : delegator.findByCondition("OSCurrentStep", new EntityFieldMap(
                Collections.<String, Object>singletonMap("entryId", entryId), EntityOperator.AND),
                Collections.singletonList("stepId"), null)) {
            steps.add(row.getInteger("stepId"));
        }
        return new State(issue.getKey(), issue.getProjectId(), issue.getIssueTypeId(), entry.getWorkflowName(),
                issue.getStatus().getId(), new ArrayList<Integer>(steps));
    }

    /** Issue rows ({@code id}, {@code project}) of the entries of one page that are on the step. */
    private List<GenericValue> issuesOnStep(List<Long> entryPage, int stepId) {
        EntityCondition onStep = new EntityConditionList(Arrays.<EntityCondition>asList(
                new EntityExpr("entryId", EntityOperator.IN, entryPage),
                new EntityExpr("stepId", EntityOperator.EQUALS, stepId)), EntityOperator.AND);
        Set<Long> entries = new LinkedHashSet<Long>();
        for (GenericValue row : delegator.findByCondition("OSCurrentStep", onStep,
                Collections.singletonList("entryId"), null)) {
            entries.add(row.getLong("entryId"));
        }
        if (entries.isEmpty()) return Collections.emptyList();
        return delegator.findByCondition("Issue",
                new EntityExpr("workflowId", EntityOperator.IN, new ArrayList<Long>(entries)),
                Arrays.asList("id", "project"), Collections.singletonList("id ASC"));
    }

    /** Issues on one step: ids ascending, count per project id, or only the fact that there are more than the limit. */
    public static final class Selection {
        public final List<Long> issueIds;
        public final Map<Long, Integer> byProject;
        public final boolean overflow;

        public Selection(List<Long> issueIds, Map<Long, Integer> byProject, boolean overflow) {
            this.issueIds = issueIds;
            this.byProject = byProject;
            this.overflow = overflow;
        }
    }

    /** What the native state says about an issue right now. */
    public static final class State {
        public final String key;
        public final Long projectId;
        public final String typeId;
        public final String workflow;
        public final String statusId;
        public final List<Integer> stepIds;

        public State(String key, Long projectId, String typeId, String workflow, String statusId,
                     List<Integer> stepIds) {
            this.key = key;
            this.projectId = projectId;
            this.typeId = typeId;
            this.workflow = workflow;
            this.statusId = statusId;
            this.stepIds = stepIds;
        }
    }
}
