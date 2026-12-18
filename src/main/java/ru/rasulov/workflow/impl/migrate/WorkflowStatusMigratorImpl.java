package ru.rasulov.workflow.impl.migrate;

import com.atlassian.jira.config.StatusManager;
import com.atlassian.jira.issue.IssueManager;
import com.atlassian.jira.issue.MutableIssue;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.issue.status.category.StatusCategory;
import com.atlassian.jira.ofbiz.OfBizDelegator;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowException;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.opensymphony.workflow.loader.StepDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.common.impl.undo.JournalCancelledException;
import ru.rasulov.common.impl.undo.JournalCapacityException;
import ru.rasulov.workflow.api.WorkflowAssignLimits;
import ru.rasulov.workflow.api.WorkflowStatusMigrator;
import ru.rasulov.workflow.api.dto.migrate.MigrateProjectCount;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatus;
import ru.rasulov.workflow.api.dto.migrate.MigrateStatusErrorCode;
import ru.rasulov.workflow.api.dto.migrate.MigrateStepView;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusRequest;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusResponse;
import ru.rasulov.workflow.impl.assign.WorkflowAssignerImpl;
import ru.rasulov.workflow.impl.edit.DescriptorDiff;
import ru.rasulov.workflow.impl.edit.StepOccupancy;
import ru.rasulov.workflow.impl.undo.WorkflowSnapshots;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Orchestration of {@code migrate_workflow_status}: the issues on one step of an active workflow move to another step
 * of the same workflow with Jira's native migration, without transitions. A write is done under the workflow lock and
 * is planned again under it. The plan is bound to the main version, the two steps and the exact set of issues; a draft
 * is not part of it. Issues are moved one by one in ascending id order; each is compared with the plan just before
 * and read back just after its move. Nothing is repaired, retried or rolled back: a move that cannot be confirmed
 * ends the run as {@code UNKNOWN}.
 */
@ExportAsService(WorkflowStatusMigrator.class)
@Named
public class WorkflowStatusMigratorImpl implements WorkflowStatusMigrator {

    static final String TOOL = "migrate_workflow_status";
    private static final String STATUS_META = "jira.status.id";
    private static final Logger log = LoggerFactory.getLogger(WorkflowStatusMigratorImpl.class);

    private static final String NATIVE_NOTE = "The move is native: transitions, validators, post-functions, events, "
            + "emails and Automation do not run, no status change is written to the issue history, and it cannot "
            + "be undone through Undo.";

    private final AdministratorGuard guard;
    private final NamedLock namedLock;
    private final WorkflowManager workflowManager;
    private final StatusManager statusManager;
    private final ProjectManager projectManager;
    private final IssueManager issueManager;
    private final OfBizDelegator delegator;
    private final StepIssues issues;
    private final StepOccupancy occupancy;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec planCodec;
    private final ChangeJournal journal;

    @Inject
    public WorkflowStatusMigratorImpl(AdministratorGuard guard, NamedLock namedLock,
                                      @ComponentImport WorkflowManager workflowManager,
                                      @ComponentImport StatusManager statusManager,
                                      @ComponentImport ProjectManager projectManager,
                                      @ComponentImport IssueManager issueManager,
                                      @ComponentImport OfBizDelegator delegator, StepIssues issues,
                                      StepOccupancy occupancy, PreviewPlanExecutor executor, ActionPlanCodec planCodec,
                                      ChangeJournal journal) {
        this.guard = guard;
        this.namedLock = namedLock;
        this.workflowManager = workflowManager;
        this.statusManager = statusManager;
        this.projectManager = projectManager;
        this.issueManager = issueManager;
        this.delegator = delegator;
        this.issues = issues;
        this.occupancy = occupancy;
        this.executor = executor;
        this.planCodec = planCodec;
        this.journal = journal;
    }

    @Override
    public MigrateWorkflowStatusResponse migrate(MigrateWorkflowStatusRequest request) {
        ApplicationUser user = guard.requireAdministrator();
        requireMode(request);
        if (request.isDryRun()) {
            Planned current = plan(request.getWorkflow(), request.getFromStepId(), request.getToStepId());
            if (current.preview.getStatus() != MigrateStatus.WOULD_MIGRATE) return current.preview;
            return executor.issue(TOOL, user.getKey(), request, current.fingerprint, current.preview::withPlan);
        }
        return journal.execute(TOOL, user.getKey(), () -> namedLock.run(WorkflowAssignerImpl.LOCK_NAME,
                "workflow status migrations", () -> apply(request.getPlanId(), user)));
    }

    private static void requireMode(MigrateWorkflowStatusRequest request) {
        if (request == null || request.isDryRun() == null) {
            throw new InvalidRequestException("'dryRun' must be explicitly true or false.");
        }
        if (request.isDryRun() && request.getPlanId() != null) {
            throw new InvalidRequestException("Preview takes the workflow and the two step ids, not planId.");
        }
        if (!request.isDryRun() && (request.getWorkflow() != null || request.getFromStepId() != null
                || request.getToStepId() != null || request.getPlanId() == null
                || request.getPlanId().trim().isEmpty())) {
            throw new InvalidRequestException("Apply takes dryRun=false and planId only.");
        }
    }

    private MigrateWorkflowStatusResponse apply(String planId, ApplicationUser user) {
        return executor.apply(TOOL, user.getKey(), planId, MigrateWorkflowStatusRequest.class,
                MigrateWorkflowStatusResponse::stale,
                preview -> plan(preview.getWorkflow(), preview.getFromStepId(), preview.getToStepId()),
                current -> current.fingerprint != null, current -> current.fingerprint, this::write);
    }

    // ---- plan ---------------------------------------------------------------------------------------------------

    /** Everything the preview shows and the plan is bound to; read again under the lock before writing. */
    private Planned plan(String requested, Integer fromStepId, Integer toStepId) {
        String name = requested == null ? "" : requested.trim();
        if (name.isEmpty()) {
            return refusal(null, MigrateStatusErrorCode.VALIDATION_ERROR,
                    "'workflow' is blank. Give the exact name of the active workflow, as get_workflow shows it.");
        }
        if (fromStepId == null || toStepId == null) {
            return refusal(name, MigrateStatusErrorCode.VALIDATION_ERROR, "'fromStepId' and 'toStepId' are required: "
                    + "stepId values of the main (active) version, from get_workflow with version ACTIVE.");
        }
        JiraWorkflow main = workflowManager.getWorkflow(name);
        if (main == null) {
            return refusal(name, MigrateStatusErrorCode.UNKNOWN_WORKFLOW, "No workflow is named '" + name
                    + "'. Names are exact; use get_project_workflows to find them.");
        }
        boolean active = isActive(main);
        if (!active) {
            return refusal(main.getName(), MigrateStatusErrorCode.VALIDATION_ERROR, "The workflow '" + main.getName()
                    + "' is not active: no project uses it, so no issue is on its steps. Change an inactive workflow "
                    + "in place with configure_workflow REPLACE_STATUS.");
        }
        if (fromStepId.intValue() == toStepId.intValue()) {
            return refusal(main.getName(), MigrateStatusErrorCode.VALIDATION_ERROR, "'fromStepId' and 'toStepId' are "
                    + "both " + fromStepId + ". Give two different steps.");
        }
        StepDescriptor fromStep = step(main, fromStepId);
        StepDescriptor toStep = step(main, toStepId);
        if (fromStep == null || toStep == null) {
            int missing = fromStep == null ? fromStepId : toStepId;
            return refusal(main.getName(), MigrateStatusErrorCode.UNKNOWN_STEP, "Step " + missing + " is not a step of "
                    + "the active version of '" + main.getName() + "'; its steps are "
                    + DescriptorDiff.stepIds(main.getDescriptor()) + ". Read get_workflow with version ACTIVE. A step "
                    + "that exists only in a draft holds no issues and is not a target.");
        }
        Status fromStatus = status(fromStep);
        Status toStatus = status(toStep);
        if (fromStatus == null || toStatus == null) {
            int broken = fromStatus == null ? fromStepId : toStepId;
            return refusal(main.getName(), MigrateStatusErrorCode.UNKNOWN_STEP, "Step " + broken + " of '"
                    + main.getName() + "' is not linked to an existing status.");
        }
        StepIssues.Selection selection = issues.select(main.getName(), fromStepId, WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE);
        if (selection.overflow) {
            return refusal(main.getName(), MigrateStatusErrorCode.TOO_MANY_ISSUES, "More than "
                    + WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE + " issues are on step " + fromStepId + " of '"
                    + main.getName() + "'. One plan moves at most " + WorkflowAssignLimits.MAX_ISSUES_TO_MIGRATE
                    + "; nothing was planned.");
        }
        return new Planned(main, active, fromStepId, toStepId, fromStatus, toStatus, selection);
    }

    private boolean isActive(JiraWorkflow workflow) {
        try {
            return workflowManager.isActive(workflow);
        } catch (WorkflowException e) {
            throw new IllegalStateException("Could not read the state of workflow '" + workflow.getName() + "'", e);
        }
    }

    private Status status(StepDescriptor step) {
        @SuppressWarnings("unchecked")
        Map<String, String> meta = step.getMetaAttributes();
        String id = meta == null ? null : meta.get(STATUS_META);
        return id == null ? null : statusManager.getStatus(id);
    }

    private static StepDescriptor step(JiraWorkflow workflow, int stepId) {
        for (Object step : workflow.getDescriptor().getSteps()) {
            if (((StepDescriptor) step).getId() == stepId) return (StepDescriptor) step;
        }
        return null;
    }

    private Planned refusal(String workflow, MigrateStatusErrorCode code, String message) {
        return new Planned(MigrateWorkflowStatusResponse.failed(true, workflow, null, null, code, message));
    }

    private static String category(Status status) {
        StatusCategory category = status.getStatusCategory();
        return category == null ? null : category.getKey();
    }

    private static MigrateStepView view(int stepId, Status status) {
        return new MigrateStepView(stepId, status.getId(), status.getName(), category(status));
    }

    private final class Planned {
        private final String name;
        private final JiraWorkflow main;
        private final int fromStep;
        private final int toStep;
        private final Status fromStatus;
        private final Status toStatus;
        private final MigrateStepView fromView;
        private final MigrateStepView toView;
        private final StepIssues.Selection selection;
        private final List<String> warnings;
        private final MigrateWorkflowStatusResponse preview;
        private final String fingerprint;

        private Planned(MigrateWorkflowStatusResponse refusal) {
            this.name = refusal.getWorkflow();
            this.main = null;
            this.fromStep = 0;
            this.toStep = 0;
            this.fromStatus = null;
            this.toStatus = null;
            this.fromView = null;
            this.toView = null;
            this.selection = null;
            this.warnings = Collections.emptyList();
            this.preview = refusal;
            this.fingerprint = null;
        }

        private Planned(JiraWorkflow main, boolean active, int fromStep, int toStep, Status fromStatus,
                        Status toStatus, StepIssues.Selection selection) {
            this.name = main.getName();
            this.main = main;
            this.fromStep = fromStep;
            this.toStep = toStep;
            this.fromStatus = fromStatus;
            this.toStatus = toStatus;
            this.fromView = view(fromStep, fromStatus);
            this.toView = view(toStep, toStatus);
            this.selection = selection;
            this.warnings = warnings(main, fromStatus, toStatus);
            int count = selection.issueIds.size();
            if (count == 0) {
                this.preview = MigrateWorkflowStatusResponse.unchanged(name, fromView, toView, warnings,
                        "No issue is on step " + fromStep + " (" + fromStatus.getName() + ") of '" + name
                                + "'. Nothing to move.");
                this.fingerprint = null;
                return;
            }
            List<MigrateProjectCount> projects = projects(selection.byProject);
            int total = selection.byProject.size();
            List<MigrateProjectCount> shown = projects.size() > WorkflowAssignLimits.MAX_PROJECTS_SHOWN
                    ? new ArrayList<MigrateProjectCount>(projects.subList(0, WorkflowAssignLimits.MAX_PROJECTS_SHOWN))
                    : projects;
            this.preview = MigrateWorkflowStatusResponse.wouldMigrate(name, fromView, toView, count, shown, total,
                    shownKeys(selection.issueIds), warnings, "Moves " + count + " issue(s) of " + total
                            + " project(s) from step " + fromStep + " (" + fromStatus.getName() + ") to step "
                            + toStep + " (" + toStatus.getName() + ") of the active workflow '" + name + "'. "
                            + NATIVE_NOTE);
            Map<String, Object> confirmation = new TreeMap<String, Object>();
            confirmation.put("workflow", name);
            confirmation.put("main", WorkflowSnapshots.workflowFingerprint(main, delegator));
            confirmation.put("active", active);
            Map<String, String> steps = new TreeMap<String, String>();
            steps.put(String.valueOf(fromStep), fromStatus.getId());
            steps.put(String.valueOf(toStep), toStatus.getId());
            confirmation.put("steps", steps);
            confirmation.put("issues", WorkflowSnapshots.hash(WorkflowSnapshots.json(selection.issueIds)));
            this.fingerprint = planCodec.fingerprint(confirmation);
        }
    }

    private List<String> warnings(JiraWorkflow main, Status from, Status to) {
        List<String> warnings = new ArrayList<String>();
        if (!Objects.equals(category(from), category(to))) {
            warnings.add("The status categories differ (" + category(from) + " -> " + category(to) + "): the "
                    + "Resolution of the moved issues is not changed, so an issue may keep a Resolution in a "
                    + "category that has none, or lack one in the 'done' category.");
        }
        if (workflowManager.getDraftWorkflow(main.getName()) != null) {
            warnings.add("The workflow has a draft. The move does not change it; publish_workflow_draft checks the "
                    + "occupancy of the steps the draft removes again.");
        }
        return warnings;
    }

    private List<MigrateProjectCount> projects(Map<Long, Integer> byProject) {
        List<MigrateProjectCount> projects = new ArrayList<MigrateProjectCount>();
        for (Map.Entry<Long, Integer> entry : byProject.entrySet()) {
            Project project = projectManager.getProjectObj(entry.getKey());
            projects.add(new MigrateProjectCount(project == null ? "id " + entry.getKey() : project.getKey(),
                    entry.getValue()));
        }
        projects.sort((a, b) -> a.getIssueCount() != b.getIssueCount()
                ? Integer.compare(b.getIssueCount(), a.getIssueCount()) : a.getKey().compareTo(b.getKey()));
        return projects;
    }

    private List<String> shownKeys(List<Long> issueIds) {
        List<String> keys = new ArrayList<String>();
        for (Long id : issueIds.subList(0, Math.min(issueIds.size(), WorkflowAssignLimits.MAX_ISSUE_KEYS_SHOWN))) {
            MutableIssue issue = issueManager.getIssueObject(id);
            keys.add(issue == null ? "id " + id : issue.getKey());
        }
        return keys;
    }

    // ---- write --------------------------------------------------------------------------------------------------

    private MigrateWorkflowStatusResponse write(Planned plan) {
        List<Long> ids = plan.selection.issueIds;
        int migrated = 0;
        for (int i = 0; i < ids.size(); i++) {
            Long id = ids.get(i);
            try {
                journal.checkpoint();
            } catch (JournalCancelledException | JournalCapacityException e) {
                if (migrated == 0) throw e;
                return partial(plan, migrated, "The operation was stopped before issue id " + id + ".", ids, i);
            }
            MutableIssue issue;
            StepIssues.State before;
            try {
                issue = issueManager.getIssueObject(id);
                before = issue == null ? null : issues.state(issue);
            } catch (RuntimeException e) {
                log.error("Could not read issue {} before moving it from step {} of workflow '{}'", id, plan.fromStep,
                        plan.name, e);
                return migrated == 0 ? failed(plan, MigrateStatusErrorCode.JIRA_ERROR, "Jira could not read issue id "
                        + id + " before it was moved (details are in the Jira log). Nothing was moved.")
                        : partial(plan, migrated, "Jira could not read issue id " + id + " (details are in the Jira "
                                + "log).", ids, i);
            }
            String changed = disagreement(plan, id, before);
            if (changed != null) {
                return migrated == 0 ? failed(plan, MigrateStatusErrorCode.PREVIEW_STALE, changed
                        + " Nothing was moved. Run preview again.")
                        : partial(plan, migrated, changed, ids, i);
            }
            try {
                workflowManager.migrateIssueToWorkflow(issue, plan.main, plan.toStatus);
            } catch (RuntimeException e) {
                log.error("Jira failed moving issue {} to step {} of workflow '{}'", before.key, plan.toStep,
                        plan.name, e);
                return unknown(plan, migrated, before.key + " was being moved when Jira failed (details are in the "
                        + "Jira log); whether it was moved is not known.", ids, i);
            }
            String unconfirmed = unconfirmed(plan, id, before);
            if (unconfirmed != null) {
                return unknown(plan, migrated, unconfirmed, ids, i);
            }
            migrated++;
        }
        return finished(plan, migrated);
    }

    /** Why the issue no longer matches the plan, or {@code null}. */
    private static String disagreement(Planned plan, Long id, StepIssues.State now) {
        if (now == null) return "Issue id " + id + " no longer exists.";
        String where = " changed after the preview: ";
        if (!plan.name.equals(now.workflow)) return now.key + where + "it runs workflow '" + now.workflow + "'.";
        if (!plan.fromStatus.getId().equals(now.statusId)) return now.key + where + "its status is " + now.statusId
                + ", not " + plan.fromStatus.getId() + " (" + plan.fromStatus.getName() + ").";
        if (!now.stepIds.equals(Collections.singletonList(plan.fromStep))) return now.key + where
                + "its current steps are " + now.stepIds + ", not " + plan.fromStep + ".";
        return null;
    }

    /** Reads the issue back after the native move; why the move is not confirmed, or {@code null}. */
    private String unconfirmed(Planned plan, Long id, StepIssues.State before) {
        StepIssues.State now;
        try {
            MutableIssue issue = issueManager.getIssueObject(id);
            now = issue == null ? null : issues.state(issue);
        } catch (RuntimeException e) {
            log.error("Could not read issue {} back after moving it", before.key, e);
            return before.key + " was moved, or Jira failed while moving it, and it could not be read back "
                    + "(details are in the Jira log).";
        }
        if (now == null) return before.key + " could not be found after the move.";
        if (!before.workflow.equals(now.workflow) || !plan.toStatus.getId().equals(now.statusId)
                || !now.stepIds.equals(Collections.singletonList(plan.toStep))
                || !Objects.equals(before.projectId, now.projectId) || !Objects.equals(before.typeId, now.typeId)
                || !Objects.equals(before.key, now.key)) {
            return "After the move " + before.key + " is in workflow '" + now.workflow + "', status " + now.statusId
                    + ", steps " + now.stepIds + ", not in status " + plan.toStatus.getId() + " on step "
                    + plan.toStep + " of '" + before.workflow + "'.";
        }
        return null;
    }

    private MigrateWorkflowStatusResponse finished(Planned plan, int migrated) {
        List<String> warnings = new ArrayList<String>(plan.warnings);
        Integer remaining = null;
        try {
            remaining = occupancy.occupied(plan.name, Collections.singleton(plan.fromStep))
                    .getOrDefault(plan.fromStep, 0L).intValue();
        } catch (RuntimeException e) {
            log.error("Could not count the issues left on step {} of workflow '{}'", plan.fromStep, plan.name, e);
            warnings.add("The issues left on step " + plan.fromStep + " could not be counted (details are in the "
                    + "Jira log).");
        }
        String message = "Moved " + migrated + " issue(s) from step " + plan.fromStep + " ("
                + plan.fromStatus.getName() + ") to step " + plan.toStep + " (" + plan.toStatus.getName()
                + ") of '" + plan.name + "'; each was read back. " + NATIVE_NOTE;
        if (remaining != null && remaining > 0) {
            warnings.add(remaining + " issue(s) are on step " + plan.fromStep + " now: they entered it after the "
                    + "plan and were not moved. Preview migrate_workflow_status again before removing the step.");
        }
        log.info("Moved {} issue(s) from step {} to step {} of workflow '{}'", migrated, plan.fromStep, plan.toStep,
                plan.name);
        return MigrateWorkflowStatusResponse.migrated(plan.name, plan.fromView, plan.toView,
                plan.selection.issueIds.size(), migrated, remaining, warnings, message);
    }

    private static MigrateWorkflowStatusResponse failed(Planned plan, MigrateStatusErrorCode code, String message) {
        return MigrateWorkflowStatusResponse.failed(false, plan.name, plan.fromView, plan.toView, code, message);
    }

    private static MigrateWorkflowStatusResponse partial(Planned plan, int migrated, String reason, List<Long> ids,
                                                         int next) {
        return MigrateWorkflowStatusResponse.partiallyChanged(plan.name, plan.fromView, plan.toView,
                ids.size(), migrated, reason + " " + migrated + " issue(s) were moved and read back; they are not "
                        + "rolled back. The run stopped: " + untouched(ids, next) + " Run preview again.");
    }

    private static MigrateWorkflowStatusResponse unknown(Planned plan, int migrated, String reason, List<Long> ids,
                                                         int current) {
        return MigrateWorkflowStatusResponse.unknown(plan.name, plan.fromView, plan.toView, ids.size(), migrated,
                reason + " " + migrated + " issue(s) before it were moved and read back; nothing was repaired, "
                        + "retried or rolled back. After it: " + untouched(ids, current + 1) + " Do not repeat the "
                        + "same plan: read get_workflow and preview migrate_workflow_status again; ask a Jira "
                        + "administrator to check the issue.");
    }

    /** The ids of the planned issues from {@code from} on, bounded for the message. */
    private static String untouched(List<Long> ids, int from) {
        List<Long> rest = ids.subList(Math.min(from, ids.size()), ids.size());
        if (rest.isEmpty()) return "no issue was left untouched.";
        List<Long> shown = rest.subList(0, Math.min(rest.size(), WorkflowAssignLimits.MAX_ISSUE_KEYS_SHOWN));
        return rest.size() + " issue(s) were not touched, ids " + shown
                + (rest.size() > shown.size() ? " and " + (rest.size() - shown.size()) + " more" : "") + ".";
    }
}
