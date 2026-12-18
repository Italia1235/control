package ru.rasulov.workflow.impl.condition;

import com.atlassian.jira.issue.history.ChangeItemBean;
import org.junit.Test;
import ru.rasulov.workflow.impl.condition.PreviousStatusHistory.Mode;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** What the {@code previous_status} condition decides from the status history of one issue (AC-1). */
public class PreviousStatusHistoryTest {

    static final String A = "10000", B = "10001", C = "10002";
    static final Mode IMMEDIATE = Mode.IMMEDIATELY_PREVIOUS, ANY = Mode.ANY_PREVIOUS;

    /** A status change as Jira stores it: the IDs in from/to, the names that were current at that time in the strings. */
    static ChangeItemBean change(String from, String to, long created) {
        return new ChangeItemBean(ChangeItemBean.STATIC_FIELD, "status", from, "name of " + from, to, "name of " + to, new Timestamp(created));
    }

    /** A &rarr; B &rarr; C. */
    static List<ChangeItemBean> aToBToC() {
        return Arrays.asList(change(A, B, 1000), change(B, C, 2000));
    }

    private static boolean allows(List<ChangeItemBean> history, String status, Mode mode, boolean invert) {
        return PreviousStatusHistory.allows(history, status, mode, invert);
    }

    /** Asserts the answer of {@code status} in both modes, and the opposite one when inverted. */
    private static void assertAnswers(List<ChangeItemBean> history, String status, boolean immediate, boolean any) {
        assertEquals(status + " immediately previous", immediate, allows(history, status, IMMEDIATE, false));
        assertEquals(status + " any previous", any, allows(history, status, ANY, false));
        assertEquals(status + " immediately previous inverted", !immediate, allows(history, status, IMMEDIATE, true));
        assertEquals(status + " any previous inverted", !any, allows(history, status, ANY, true));
    }

    @Test
    public void anIssueThatWentThroughThreeStatusesHasLeftTheFirstTwoAndCameFromTheSecond() {
        assertAnswers(aToBToC(), A, false, true);
        assertAnswers(aToBToC(), B, true, true);
        assertAnswers(aToBToC(), C, false, false);
    }

    @Test
    public void anIssueThatReturnedToItsFirstStatusHasLeftItButCameFromTheSecond() {
        List<ChangeItemBean> history = Arrays.asList(change(A, B, 1000), change(B, A, 2000));
        assertAnswers(history, A, false, true);
        assertAnswers(history, B, true, true);
    }

    @Test
    public void aChangeThatLeavesTheStatusUnchangedDoesNotReplaceTheStatusTheIssueCameFrom() {
        List<ChangeItemBean> history = Arrays.asList(change(A, B, 1000), change(B, B, 2000));
        assertAnswers(history, A, true, true);
        assertAnswers(history, B, false, false);
    }

    @Test
    public void anIssueWithoutStatusChangesWasNeverInAnyStatusAndTheInvertedConditionPasses() {
        List<ChangeItemBean> none = new ArrayList<ChangeItemBean>();
        assertAnswers(none, A, false, false);
        assertAnswers(none, C, false, false);
    }

    @Test
    public void statusesAreComparedByIdAndNeverByTheNamesThatWereCurrentWhenTheChangeWasMade() {
        List<ChangeItemBean> renamed = Arrays.asList(
                new ChangeItemBean("jira", "status", A, "Old name of A", B, "Old name of B", new Timestamp(1000)),
                new ChangeItemBean("jira", "status", B, "Old name of B", C, "Old name of C", new Timestamp(2000)));
        assertAnswers(renamed, B, true, true);
        // A status that the current workflow does not have any more is counted like any other.
        assertAnswers(renamed, "999999999999999999", false, false);
        List<ChangeItemBean> gone = Arrays.asList(change("999999999999999999", A, 1000));
        assertAnswers(gone, "999999999999999999", true, true);
        assertAnswers(gone, A, false, false);
    }

    @Test
    public void changesAreTakenInTimeOrderWhateverOrderTheyAreGivenIn() {
        List<ChangeItemBean> shuffled = Arrays.asList(change(B, C, 2000), change(A, B, 1000));
        assertAnswers(shuffled, A, false, true);
        assertAnswers(shuffled, B, true, true);
        assertAnswers(shuffled, C, false, false);
        List<ChangeItemBean> newestFirst = Arrays.asList(change(B, A, 2000), change(A, B, 1000));
        assertAnswers(newestFirst, A, false, true);
        assertAnswers(newestFirst, B, true, true);
    }

    @Test
    public void changesWithTheSameTimeKeepTheOrderJiraGaveThem() {
        List<ChangeItemBean> history = Arrays.asList(change(A, B, 1000), change(B, C, 1000));
        assertAnswers(history, B, true, true);
        assertAnswers(history, A, false, true);
        List<ChangeItemBean> reversed = Arrays.asList(change(B, C, 1000), change(A, B, 1000));
        assertAnswers(reversed, A, true, true);
        assertAnswers(reversed, B, false, true);
    }

    @Test
    public void aHistoryThatCannotBeReadNeverAllowsTheTransitionWhetherOrNotTheConditionIsInverted() {
        for (boolean invert : new boolean[] {false, true}) {
            assertEquals(false, allows(null, A, IMMEDIATE, invert));
            assertEquals(false, allows(null, A, ANY, invert));
            assertEquals(false, allows(Arrays.asList(change(A, B, 1000), null), A, ANY, invert));
        }
    }

    @Test
    public void aLastChangeWithoutASourceStatusCannotTellWhereTheIssueCameFrom() {
        for (String from : new String[] {null, "", " "}) {
            List<ChangeItemBean> history = Arrays.asList(change(A, B, 1000), change(from, C, 2000));
            for (boolean invert : new boolean[] {false, true}) {
                assertEquals(from, false, allows(history, A, IMMEDIATE, invert));
                assertEquals(from, false, allows(history, C, IMMEDIATE, invert));
            }
        }
    }

    @Test
    public void aMissingSourceStatusOnlyMattersWhenNoChangeLeftTheStatusThatIsAskedAbout() {
        List<ChangeItemBean> history = Arrays.asList(change(null, A, 1000), change(A, B, 2000));
        // The issue left A last, so the unknown first source does not change the answer.
        assertAnswers(history, A, true, true);
        // Whether it was in B before is not known: the first source of the history is missing.
        for (boolean invert : new boolean[] {false, true}) assertEquals(false, allows(history, B, ANY, invert));
        // The last change is known, so the immediate answer is too.
        assertEquals(false, allows(history, B, IMMEDIATE, false));
        assertEquals(true, allows(history, B, IMMEDIATE, true));
    }

    @Test
    public void onlyTheExactFormOfTheArgumentsIsParsed() {
        PreviousStatusHistory.Spec spec = PreviousStatusHistory.parse(args(B, "ANY_PREVIOUS", "true"));
        assertNotNull(spec);
        assertEquals(B, spec.statusId());
        assertEquals(ANY, spec.mode());
        assertEquals(true, spec.invert());
        assertEquals(IMMEDIATE, PreviousStatusHistory.parse(args("123456789012345678", "IMMEDIATELY_PREVIOUS", "false")).mode());
        assertEquals(false, PreviousStatusHistory.parse(args("1", "IMMEDIATELY_PREVIOUS", "false")).invert());

        for (String status : new String[] {"", "abc", " 1", "1 ", "-1", "1234567890123456789", "1.0", null}) {
            assertNull("status " + status, PreviousStatusHistory.parse(args(status, "ANY_PREVIOUS", "false")));
        }
        for (String mode : new String[] {"", "LAST", "any_previous", "ANY_PREVIOUS ", null}) {
            assertNull("mode " + mode, PreviousStatusHistory.parse(args(B, mode, "false")));
        }
        for (String invert : new String[] {"", "yes", "TRUE", "on", "1", null}) {
            assertNull("invert " + invert, PreviousStatusHistory.parse(args(B, "ANY_PREVIOUS", invert)));
        }
        Map<String, Object> noClass = args(B, "ANY_PREVIOUS", "false");
        noClass.remove("class.name");
        assertNull(PreviousStatusHistory.parse(noClass));
        Map<String, Object> otherClass = args(B, "ANY_PREVIOUS", "false");
        otherClass.put("class.name", "com.atlassian.jira.workflow.condition.AllowOnlyReporter");
        assertNull(PreviousStatusHistory.parse(otherClass));
        Map<String, Object> noStatus = args(B, "ANY_PREVIOUS", "false");
        noStatus.remove("statusId");
        assertNull(PreviousStatusHistory.parse(noStatus));
        Map<String, Object> extra = args(B, "ANY_PREVIOUS", "false");
        extra.put("note", "x");
        assertNull(PreviousStatusHistory.parse(extra));
        Map<String, Object> typed = args(B, "ANY_PREVIOUS", "false");
        typed.put("invert", Boolean.FALSE);
        assertNull(PreviousStatusHistory.parse(typed));
        assertNull(PreviousStatusHistory.parse(null));
        assertNull(PreviousStatusHistory.parse(Collections.emptyMap()));
    }

    /** The arguments of the descriptor in the exact form. */
    static Map<String, Object> args(String statusId, String mode, String invert) {
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put("class.name", PreviousStatusHistory.CONDITION_CLASS);
        args.put("statusId", statusId);
        args.put("mode", mode);
        args.put("invert", invert);
        return args;
    }
}
