package ru.rasulov.workflow.impl.condition;

import com.atlassian.jira.issue.Issue;
import com.atlassian.jira.issue.changehistory.ChangeHistoryManager;
import com.atlassian.jira.issue.history.ChangeItemBean;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.condition.PreviousStatusHistoryTest.A;
import static ru.rasulov.workflow.impl.condition.PreviousStatusHistoryTest.B;
import static ru.rasulov.workflow.impl.condition.PreviousStatusHistoryTest.C;
import static ru.rasulov.workflow.impl.condition.PreviousStatusHistoryTest.args;
import static ru.rasulov.workflow.impl.condition.PreviousStatusHistoryTest.change;

/** The condition as Jira calls it: one issue, one read of its status history, descriptor arguments as they are stored (AC-1). */
public class PreviousStatusConditionTest {

    private final ChangeHistoryManager manager = mock(ChangeHistoryManager.class);
    private final Issue issue = mock(Issue.class);
    private final PreviousStatusCondition condition = new PreviousStatusCondition(manager);

    private Map<String, Object> variables() {
        Map<String, Object> variables = new HashMap<String, Object>();
        variables.put("originalissueobject", issue);
        return variables;
    }

    private boolean passes(String status, String mode, boolean invert) {
        return condition.passesCondition(variables(), args(status, mode, Boolean.toString(invert)), null);
    }

    private void history(List<ChangeItemBean> items) {
        when(issue.getId()).thenReturn(10001L);
        when(manager.getChangeItemsForField(issue, "status")).thenReturn(items);
    }

    @Test
    public void everyStatusOfAnIssueThatWentThroughThreeStatusesIsAnsweredInBothModesAndInverted() {
        history(PreviousStatusHistoryTest.aToBToC());
        String[][] expected = {{A, "false", "true"}, {B, "true", "true"}, {C, "false", "false"}};
        for (String[] row : expected) {
            boolean immediate = Boolean.parseBoolean(row[1]), any = Boolean.parseBoolean(row[2]);
            assertEquals(row[0], immediate, passes(row[0], "IMMEDIATELY_PREVIOUS", false));
            assertEquals(row[0], any, passes(row[0], "ANY_PREVIOUS", false));
            assertEquals(row[0], !immediate, passes(row[0], "IMMEDIATELY_PREVIOUS", true));
            assertEquals(row[0], !any, passes(row[0], "ANY_PREVIOUS", true));
        }
    }

    @Test
    public void anIssueThatReturnedToItsFirstStatusAndOneWithoutChangesAreAnsweredFromTheirHistories() {
        history(Arrays.asList(change(A, B, 1000), change(B, A, 2000)));
        assertEquals(false, passes(A, "IMMEDIATELY_PREVIOUS", false));
        assertEquals(true, passes(A, "ANY_PREVIOUS", false));
        assertEquals(true, passes(B, "IMMEDIATELY_PREVIOUS", false));
        assertEquals(true, passes(B, "ANY_PREVIOUS", false));

        history(Arrays.asList(change(A, B, 1000), change(B, B, 2000)));
        assertEquals("a change that left the status alone does not replace where the issue came from", true, passes(A, "IMMEDIATELY_PREVIOUS", false));

        history(Arrays.<ChangeItemBean>asList());
        for (String mode : new String[] {"IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS"}) {
            assertEquals(mode, false, passes(A, mode, false));
            assertEquals(mode, true, passes(A, mode, true));
        }
    }

    @Test
    public void aReadThatFailsNeverAllowsTheTransitionEvenWhenTheConditionIsInverted() {
        when(issue.getId()).thenReturn(10001L);
        when(manager.getChangeItemsForField(issue, "status")).thenThrow(new IllegalStateException("database is down"));
        for (String mode : new String[] {"IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS"}) {
            assertEquals(mode, false, passes(A, mode, false));
            assertEquals(mode, false, passes(A, mode, true));
        }
        org.mockito.Mockito.doReturn(null).when(manager).getChangeItemsForField(issue, "status");
        for (String mode : new String[] {"IMMEDIATELY_PREVIOUS", "ANY_PREVIOUS"}) {
            assertEquals(mode, false, passes(A, mode, false));
            assertEquals(mode, false, passes(A, mode, true));
        }
    }

    @Test
    public void anIssueWithoutAnIdIsNeverReadAndNeverAllowed() {
        when(issue.getId()).thenReturn(null);
        assertEquals(false, passes(A, "ANY_PREVIOUS", false));
        assertEquals(false, passes(A, "ANY_PREVIOUS", true));
        verifyNoInteractions(manager);
    }

    @Test
    public void argumentsThatAreNotInTheExactFormNeverAllowTheTransitionAndTheHistoryIsNotRead() {
        history(PreviousStatusHistoryTest.aToBToC());
        List<Map<String, Object>> forms = new java.util.ArrayList<Map<String, Object>>();
        Map<String, Object> missing = args(B, "ANY_PREVIOUS", "true");
        missing.remove("invert");
        forms.add(missing);
        Map<String, Object> extra = args(B, "ANY_PREVIOUS", "true");
        extra.put("FIELD_NOTES", "x");
        forms.add(extra);
        forms.add(args("abc", "ANY_PREVIOUS", "true"));
        forms.add(args("", "ANY_PREVIOUS", "false"));
        forms.add(args("1234567890123456789", "ANY_PREVIOUS", "false"));
        forms.add(args(B, "LAST", "false"));
        forms.add(args(B, "ANY_PREVIOUS", "yes"));
        for (Map<String, Object> form : forms) {
            assertFalse(form.toString(), condition.passesCondition(variables(), form, null));
        }
        assertFalse(condition.passesCondition(variables(), null, null));
        verifyNoInteractions(manager);
    }

    @Test
    public void aHistoryWithoutAnAnswerForTheQuestionNeverAllowsTheTransitionEvenWhenInverted() {
        history(Arrays.asList(change(A, B, 1000), change(null, C, 2000)));
        assertEquals(false, passes(A, "IMMEDIATELY_PREVIOUS", false));
        assertEquals(false, passes(A, "IMMEDIATELY_PREVIOUS", true));
        history(Arrays.asList(change(null, A, 1000), change(A, B, 2000)));
        assertEquals(false, passes(C, "ANY_PREVIOUS", false));
        assertEquals(false, passes(C, "ANY_PREVIOUS", true));
    }

    @Test
    public void theStatusHistoryOfThatOneIssueIsReadOnceAndNothingElseIsAsked() {
        history(PreviousStatusHistoryTest.aToBToC());
        assertEquals(true, passes(B, "IMMEDIATELY_PREVIOUS", false));
        verify(manager).getChangeItemsForField(issue, "status");
        verifyNoMoreInteractions(manager);
        verify(manager, never()).getChangeHistories(any(Issue.class));
        verify(manager, never()).getAllChangeItems(any(Issue.class));
        verify(manager, never()).getChangeItemsForField(any(Issue.class), anyString(), any(java.util.Date.class));
    }
}
