package ru.rasulov.workflow.impl.migrate;

import com.atlassian.jira.issue.MutableIssue;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.ofbiz.OfBizDelegator;
import com.atlassian.jira.workflow.WorkflowManager;
import com.opensymphony.workflow.spi.WorkflowEntry;
import com.opensymphony.workflow.spi.WorkflowStore;
import org.junit.Test;
import org.ofbiz.core.entity.EntityCondition;
import org.ofbiz.core.entity.EntityConditionList;
import org.ofbiz.core.entity.EntityExpr;
import org.ofbiz.core.entity.EntityFieldMap;
import org.ofbiz.core.entity.EntityOperator;
import org.ofbiz.core.entity.GenericValue;
import ru.rasulov.workflow.impl.edit.StepOccupancy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The native selection of issues by current step: bounded pages, ascending ids, per-project counts, the cap. */
public class StepIssuesTest {
    private final OfBizDelegator delegator = mock(OfBizDelegator.class);
    private final StepOccupancy occupancy = mock(StepOccupancy.class);
    private final WorkflowManager workflowManager = mock(WorkflowManager.class);
    private final StepIssues issues = new StepIssues(delegator, occupancy, workflowManager);

    /** OSWorkflowEntry id to its row: workflow name, current step, and the issue that runs the entry. */
    private final Map<Long, Entry> entries = new TreeMap<Long, Entry>();
    private final List<Long> pageStarts = new ArrayList<Long>();

    private static final class Entry {
        final String workflow;
        final int step;
        final long issueId;
        final long projectId;

        Entry(String workflow, int step, long issueId, long projectId) {
            this.workflow = workflow;
            this.step = step;
            this.issueId = issueId;
            this.projectId = projectId;
        }
    }

    @SuppressWarnings("unchecked")
    private void install() {
        when(occupancy.entryPage(anyString(), anyLong())).thenAnswer(call -> {
            String name = call.getArgument(0);
            long after = call.getArgument(1);
            pageStarts.add(after);
            List<Long> page = new ArrayList<Long>();
            for (Map.Entry<Long, Entry> entry : entries.entrySet()) {
                if (entry.getKey() > after && entry.getValue().workflow.equals(name)
                        && page.size() < StepOccupancy.PAGE_SIZE) page.add(entry.getKey());
            }
            return page;
        });
        when(delegator.findByCondition(eq("OSCurrentStep"), any(EntityCondition.class), any(), any()))
                .thenAnswer(call -> {
                    EntityConditionList condition = call.getArgument(1);
                    EntityExpr in = (EntityExpr) condition.getCondition(0);
                    EntityExpr step = (EntityExpr) condition.getCondition(1);
                    assertEquals("entryId", in.getLhs());
                    assertEquals(EntityOperator.IN, in.getOperator());
                    assertEquals("stepId", step.getLhs());
                    assertEquals(EntityOperator.EQUALS, step.getOperator());
                    List<Long> ids = (List<Long>) in.getRhs();
                    assertTrue("a bounded IN list: " + ids.size(), ids.size() <= StepOccupancy.PAGE_SIZE);
                    List<GenericValue> rows = new ArrayList<GenericValue>();
                    for (Long id : ids) {
                        if (entries.get(id).step == ((Number) step.getRhs()).intValue()) {
                            GenericValue row = mock(GenericValue.class);
                            when(row.getLong("entryId")).thenReturn(id);
                            rows.add(row);
                        }
                    }
                    return rows;
                });
        when(delegator.findByCondition(eq("Issue"), any(EntityCondition.class), any(), any())).thenAnswer(call -> {
            EntityExpr in = call.getArgument(1);
            assertEquals("workflowId", in.getLhs());
            assertEquals(EntityOperator.IN, in.getOperator());
            List<Long> ids = (List<Long>) in.getRhs();
            assertTrue("a bounded IN list: " + ids.size(), ids.size() <= StepOccupancy.PAGE_SIZE);
            List<GenericValue> rows = new ArrayList<GenericValue>();
            for (Long id : ids) {
                GenericValue row = mock(GenericValue.class);
                when(row.getLong("id")).thenReturn(entries.get(id).issueId);
                when(row.getLong("project")).thenReturn(entries.get(id).projectId);
                rows.add(row);
            }
            return rows;
        });
    }

    @Test
    public void selectsTheIssuesOfTheStepAcrossEntryPagesInAscendingIssueOrderWithPerProjectCounts() {
        // 1100 entries span three pages; the issue ids run against the entry ids, so only a final sort orders them.
        for (long entry = 1; entry <= 1100; entry++) {
            int step = entry % 3 == 0 ? 7 : 1;
            entries.put(entry, new Entry("Flow", step, 5000 - entry, entry % 2 == 0 ? 1 : 2));
        }
        entries.put(2000L, new Entry("Other", 7, 1L, 1));
        install();

        StepIssues.Selection selection = issues.select("Flow", 7, 10_000);

        assertFalse(selection.overflow);
        assertEquals(366, selection.issueIds.size());
        for (int i = 1; i < selection.issueIds.size(); i++) {
            assertTrue(selection.issueIds.get(i - 1) < selection.issueIds.get(i));
        }
        assertFalse("another workflow's issue is not selected", selection.issueIds.contains(1L));
        int total = 0;
        for (int count : selection.byProject.values()) total += count;
        assertEquals(366, total);
        assertEquals(Arrays.asList(0L, 500L, 1000L), pageStarts);
    }

    @Test
    public void moreIssuesThanTheLimitIsAnOverflowAndTheScanStopsAtOnce() {
        for (long entry = 1; entry <= 1100; entry++) entries.put(entry, new Entry("Flow", 1, entry, 1));
        install();

        StepIssues.Selection selection = issues.select("Flow", 1, 400);

        assertTrue(selection.overflow);
        assertTrue(selection.issueIds.isEmpty());
        assertEquals("the scan stopped after the page that crossed the limit", Arrays.asList(0L), pageStarts);
    }

    @Test
    public void exactlyTheLimitIsNotAnOverflow() {
        for (long entry = 1; entry <= 7; entry++) entries.put(entry, new Entry("Flow", 1, entry, 1));
        install();

        StepIssues.Selection selection = issues.select("Flow", 1, 7);

        assertFalse(selection.overflow);
        assertEquals(7, selection.issueIds.size());
    }

    @Test
    public void aWorkflowWithoutEntriesHasNoIssues() {
        install();

        StepIssues.Selection selection = issues.select("Flow", 1, 10);

        assertFalse(selection.overflow);
        assertTrue(selection.issueIds.isEmpty());
        assertTrue(selection.byProject.isEmpty());
    }

    @Test
    public void stateReadsTheNativeWorkflowStatusAndCurrentStepsOfOneIssue() throws Exception {
        MutableIssue issue = mock(MutableIssue.class);
        Status status = mock(Status.class);
        when(status.getId()).thenReturn("3");
        when(issue.getKey()).thenReturn("ABC-1");
        when(issue.getProjectId()).thenReturn(10L);
        when(issue.getIssueTypeId()).thenReturn("10001");
        when(issue.getStatus()).thenReturn(status);
        when(issue.getWorkflowId()).thenReturn(77L);
        WorkflowStore store = mock(WorkflowStore.class);
        WorkflowEntry entry = mock(WorkflowEntry.class);
        when(entry.getWorkflowName()).thenReturn("Flow");
        when(workflowManager.getStore()).thenReturn(store);
        when(store.findEntry(77L)).thenReturn(entry);
        GenericValue first = mock(GenericValue.class);
        when(first.getInteger("stepId")).thenReturn(4);
        GenericValue second = mock(GenericValue.class);
        when(second.getInteger("stepId")).thenReturn(2);
        when(delegator.findByCondition(eq("OSCurrentStep"), any(EntityFieldMap.class), any(), any()))
                .thenReturn(Arrays.asList(first, second));

        StepIssues.State state = issues.state(issue);

        assertEquals("ABC-1", state.key);
        assertEquals(Long.valueOf(10L), state.projectId);
        assertEquals("10001", state.typeId);
        assertEquals("Flow", state.workflow);
        assertEquals("3", state.statusId);
        assertEquals(Arrays.asList(2, 4), state.stepIds);
    }

    @Test
    public void stateOfAnIssueWithoutAWorkflowEntryIsAnError() throws Exception {
        MutableIssue issue = mock(MutableIssue.class);
        Status status = mock(Status.class);
        when(issue.getStatus()).thenReturn(status);
        when(issue.getWorkflowId()).thenReturn(77L);
        WorkflowStore store = mock(WorkflowStore.class);
        when(workflowManager.getStore()).thenReturn(store);
        when(store.findEntry(77L)).thenReturn(null);
        when(delegator.findByCondition(eq("OSCurrentStep"), any(EntityFieldMap.class), any(), any()))
                .thenReturn(Collections.<GenericValue>emptyList());

        try {
            issues.state(issue);
            fail("an issue without a workflow entry has no state");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("77"));
        }
    }
}
