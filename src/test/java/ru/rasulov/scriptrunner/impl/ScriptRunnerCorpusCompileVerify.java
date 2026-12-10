package ru.rasulov.scriptrunner.impl;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Mandatory gate verification (excluded from default Surefire *Test runs; run explicitly via
 * verify.ps1 -Mode Test -Test ScriptRunnerCorpusCompileVerify). Compiles all contract.* and reference.*
 * Groovy blocks offline without execution on exact Jira 10.3.24 / ScriptRunner 9.47.0 / Groovy 4.0.29 classpath.
 */
public class ScriptRunnerCorpusCompileVerify {

    @Test
    public void allContractAndReferenceGroovyBlocksCompileOfflineOnTargetClasspath() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var snippets = ScriptRunnerCorpusCompileSupport.collectCorpusSnippets(corpus);
        assertFalse("Expected at least one Groovy block in contract.* and reference.*", snippets.isEmpty());

        Map<String, Integer> blockCountsByCard = new LinkedHashMap<>();
        for (var snippet : snippets) {
            blockCountsByCard.merge(snippet.cardId(), 1, Integer::sum);
        }
        for (String kind : ScriptRunnerCorpusCompileSupport.PRIORITY_KINDS) {
            String contractId = "contract." + kind.replace('_', '-');
            int count = blockCountsByCard.getOrDefault(contractId, 0);
            if (kind.equals("listener")) {
                assertEquals("contract.listener must retain exactly 2 Groovy blocks", 2, count);
            } else {
                assertTrue("Priority contract " + contractId + " must contain at least 1 Groovy skeleton block", count >= 1);
            }
        }

        List<Path> classpath = ScriptRunnerCorpusCompileSupport.resolveTargetClasspath(
                System.getenv(ScriptRunnerCorpusCompileSupport.ENV_TARGET_CLASSPATH),
                ScriptRunnerCorpusCompileSupport.defaultStandDirectory());
        var run = ScriptRunnerCorpusCompileSupport.runOfflineCompiler(
                classpath,
                ScriptRunnerCorpusCompileSupport.DEFAULT_LAUNCHER,
                snippets,
                ScriptRunnerCorpusCompileSupport.CORPUS_ALLOWLIST);
        assertEquals(ScriptRunnerCorpusCompileSupport.TARGET_JIRA, run.jiraVersion());
        assertEquals(ScriptRunnerCorpusCompileSupport.TARGET_SR, run.scriptRunnerVersion());
        assertEquals(ScriptRunnerCorpusCompileSupport.TARGET_GROOVY, run.groovyVersion());
        assertEquals(snippets.size(), run.results().size());
    }

    @Test
    public void priorityContractSkeletonsPassCompileStaticOnTypedBindingsAndWrongOverloadFails() throws Exception {
        var corpus = KnowledgeCorpus.load();
        var target = new KnowledgeCorpus.Target(
                ScriptRunnerCorpusCompileSupport.TARGET_JIRA,
                ScriptRunnerCorpusCompileSupport.TARGET_SR);

        List<ScriptRunnerCorpusCompileSupport.Snippet> wrappedSnippets = new ArrayList<>(
                prepareStaticContractSnippets(corpus, target));

        // Static API verification for public signatures cited in the 3 fact matrices (AC-3).
        // Honest scope: verifies receiver types and method signatures on Jira 10.3.24 / SR 9.47.0 classpath;
        // does not claim static typing for unchanged dynamic listener / reference.hapi.* examples.
        wrappedSnippets.add(new ScriptRunnerCorpusCompileSupport.Snippet(
                "reference.matrix.api-signatures", "reference", 1, matrixApiSignaturesStaticProbe()));

        List<Path> classpath = ScriptRunnerCorpusCompileSupport.resolveTargetClasspath(
                System.getenv(ScriptRunnerCorpusCompileSupport.ENV_TARGET_CLASSPATH),
                ScriptRunnerCorpusCompileSupport.defaultStandDirectory());
        var run = ScriptRunnerCorpusCompileSupport.runOfflineCompiler(
                classpath,
                ScriptRunnerCorpusCompileSupport.DEFAULT_LAUNCHER,
                wrappedSnippets,
                List.of());
        assertEquals(wrappedSnippets.size(), run.results().size());

        // Negative proof (AC-2 / R7): mutate the REAL contract.post-function.md card in memory and pass it through
        // the exact same KnowledgeCorpus + prepareStaticContractSnippets pipeline used by the positive check.
        Path kb = Path.of("control-scriptrunner", "src", "main", "resources", "llm", "scriptrunner", "kb");
        Map<String, String> mutatedFiles = new LinkedHashMap<>();
        for (String rel : Files.readAllLines(kb.resolve("index.txt"), StandardCharsets.UTF_8)) {
            mutatedFiles.put(rel, Files.readString(kb.resolve(rel), StandardCharsets.UTF_8));
        }
        String postFunctionPath = "contract/contract.post-function.md";
        String originalCard = mutatedFiles.get(postFunctionPath);
        assertNotNull(originalCard);
        String brokenCard = originalCard.replace("issue.getCustomFieldValue(tierField)", "issue.getCustomFieldValue(tierField, 2)");
        assertFalse("Expected real contract.post-function.md to contain issue.getCustomFieldValue(tierField)",
                originalCard.equals(brokenCard));
        mutatedFiles.put(postFunctionPath, brokenCard);

        var mutatedCorpus = new KnowledgeCorpus(mutatedFiles);
        var mutatedWrapped = prepareStaticContractSnippets(mutatedCorpus, target);
        AssertionError overloadErr = ScriptRunnerCorpusCompileSupport.expectThrows(AssertionError.class, () ->
                ScriptRunnerCorpusCompileSupport.runOfflineCompiler(
                        classpath, ScriptRunnerCorpusCompileSupport.DEFAULT_LAUNCHER, mutatedWrapped, List.of()));
        assertTrue(overloadErr.getMessage(), overloadErr.getMessage().contains("contract.post-function.static#1"));
        assertTrue(overloadErr.getMessage(), overloadErr.getMessage().contains("getCustomFieldValue"));
    }

    private static List<ScriptRunnerCorpusCompileSupport.Snippet> prepareStaticContractSnippets(
            KnowledgeCorpus corpus, KnowledgeCorpus.Target target) {
        List<ScriptRunnerCorpusCompileSupport.Snippet> wrappedSnippets = new ArrayList<>();
        for (String kind : ScriptRunnerCorpusCompileSupport.STATIC_TYPED_CONTRACT_KINDS) {
            var contract = corpus.contract(kind, target);
            var blocks = ScriptRunnerCorpusCompileSupport.extractGroovyBlocks(
                    contract.text().id(), contract.text().type(), contract.text().body());
            assertFalse("Expected Groovy skeleton in " + contract.text().id(), blocks.isEmpty());
            for (var block : blocks) {
                String wrapped = ScriptRunnerCorpusCompileSupport.wrapForStaticCheck(kind, block.code());
                wrappedSnippets.add(new ScriptRunnerCorpusCompileSupport.Snippet(
                        block.cardId() + ".static", block.cardType(), block.blockIndex(), wrapped));
            }
        }
        return wrappedSnippets;
    }

    private static String matrixApiSignaturesStaticProbe() {
        return """
                import com.adaptavist.hapi.jira.groups.Groups
                import com.adaptavist.hapi.jira.issues.Issues
                import com.adaptavist.hapi.jira.mail.Mail
                import com.adaptavist.hapi.jira.users.Users
                import com.adaptavist.hapi.platform.exceptions.InvalidUserKeyException
                import com.adaptavist.hapi.platform.exceptions.InvalidUsernameException
                import com.atlassian.crowd.embedded.api.Group
                import com.atlassian.jira.event.issue.DelegatingJiraIssueEvent
                import com.atlassian.jira.event.issue.IssueEvent
                import com.atlassian.jira.event.issue.IssueEventBundle
                import com.atlassian.jira.event.issue.JiraIssueEvent
                import com.atlassian.jira.event.type.EventType
                import com.atlassian.jira.issue.Issue
                import com.atlassian.jira.issue.MutableIssue
                import com.atlassian.jira.issue.priority.Priority
                import com.atlassian.jira.permission.GlobalPermissionKey
                import com.atlassian.jira.permission.ProjectPermissions
                import com.atlassian.jira.security.roles.ProjectRole
                import com.atlassian.jira.user.ApplicationUser
                import com.onresolve.jira.groovy.user.FieldBehaviours
                import com.onresolve.jira.groovy.user.FormField
                import com.opensymphony.workflow.InvalidInputException
                import com.opensymphony.workflow.loader.ActionDescriptor
                import java.sql.Timestamp
                import java.time.LocalDate

                @groovy.transform.CompileStatic
                class MatrixApiSignaturesProbe {
                    boolean checkEventBundleGuard(IssueEventBundle bundle) {
                        return bundle != null && bundle.events.any { JiraIssueEvent included ->
                            Object unwrapped = included instanceof DelegatingJiraIssueEvent
                                    ? ((DelegatingJiraIssueEvent) included).asIssueEvent()
                                    : included
                            unwrapped instanceof IssueEvent && ((IssueEvent) unwrapped).eventTypeId == EventType.ISSUE_CREATED_ID
                        }
                    }

                    void checkHapiAndJira(Issue issue, MutableIssue mutable, Issue other,
                                          IssueEvent event, ApplicationUser user, Timestamp due, ProjectRole role) {
                        Object cfByName = issue.getCustomFieldValue('Business Impact')
                        Object cfById = issue.getCustomFieldValue(10100L)
                        mutable.set {
                            setCustomFieldValue('Business Impact', 'High')
                            clearCustomField('Business Impact')
                            setDueDate { set(LocalDate.now().plusDays(3)) }
                            setDueDate { set(due) }
                            setDueDate('2026-12-31')
                            setLabels {
                                add('escalated')
                                remove('stale')
                            }
                        }
                        issue.update {
                            setSummary('Updated')
                            setCustomFieldValue('Business Impact', 'High')
                            clearCustomField('Business Impact')
                            setLabels { add('triaged') }
                        }
                        issue.addComment('Public note')
                        issue.addComment('Internal note') { internal() }
                        issue.addComment('Silent note') { setDispatchEvent(false) }
                        issue.link('relates to', other)
                        issue.unlink('relates to', other)
                        issue.addWatcher('jdoe')
                        issue.removeWatcher('jdoe')
                        Collection<ApplicationUser> watchers = issue.watchers
                        issue.transition('Done')
                        issue.transition('Done') { setComment('Closed') }
                        issue.createSubTask('Sub-task') { setSummary('Child') }
                        Issues.getByKey('PROJ-1')
                        Issues.search('project = PROJ')
                        Issues.count('project = PROJ')
                        Issues.create('PROJ', 'Task') { setSummary('New') }
                        ApplicationUser loggedIn = Users.loggedInUser
                        ApplicationUser loggedInGetter = Users.getLoggedInUser()
                        ApplicationUser byName = Users.getByName('jdoe')
                        ApplicationUser byKey = Users.getByKey('jdoe')
                        Class<?> invalidNameEx = InvalidUsernameException
                        Class<?> invalidKeyEx = InvalidUserKeyException
                        Users.runAs('jdoe') { Issues.getByKey('PROJ-1') }
                        boolean canSee = user.canView(issue)
                        boolean canSeeProject = user.canView(issue.projectObject)
                        boolean canMove = user.hasPermission(ProjectPermissions.MOVE_ISSUES, issue)
                        boolean canBrowseProject = user.hasPermission(ProjectPermissions.BROWSE_PROJECTS, issue.projectObject)
                        boolean canBulk = user.hasPermission(GlobalPermissionKey.BULK_CHANGE)
                        Group group = Groups.getByName('jira-administrators')
                        boolean inGroup = user.isMemberOfGroup('jira-users')
                        boolean inGroupObj = user.isMemberOfGroup(group)
                        boolean inRole = user.isMemberOfRole('Developers', issue.projectObject)
                        boolean inRoleObj = user.isMemberOfRole(role, issue.projectObject)
                        Mail.send {
                            setTo('ops@example.test')
                            setSubject('Alert')
                            setBody('Body')
                        }
                        Priority p = issue.priority
                        String pid = p?.id
                        String pname = p?.name
                        Long[] eventIds = [
                                EventType.ISSUE_CREATED_ID,
                                EventType.ISSUE_UPDATED_ID,
                                EventType.ISSUE_ASSIGNED_ID,
                                EventType.ISSUE_COMMENTED_ID,
                                EventType.ISSUE_GENERICEVENT_ID
                        ] as Long[]
                        InvalidInputException err = new InvalidInputException('field', 'reason')
                    }

                    void checkBehaviour(FieldBehaviours fb) {
                        FormField field = fb.getFieldById('priority')
                        FormField byName = fb.getFieldByName('Priority')
                        Object typedVal = field.getValue()
                        Object formVal = field.getFormValue()
                        field.setHidden(true)
                        field.setRequired(false)
                        field.setReadOnly(true)
                        ActionDescriptor action = fb.getAction()
                        String actionName = fb.getActionName()
                        Issue underlying = fb.getUnderlyingIssue()
                        def ctx = fb.getIssueContext()
                    }
                }
                """;
    }
}
