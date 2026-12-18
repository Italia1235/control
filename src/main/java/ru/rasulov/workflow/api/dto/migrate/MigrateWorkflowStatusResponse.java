package ru.rasulov.workflow.api.dto.migrate;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/** Outcome of {@code migrate_workflow_status}. Built with the factories: each status has its own set of fields. */
public final class MigrateWorkflowStatusResponse {

    private final boolean dryRun;
    private final MigrateStatus status;
    private final String workflow;
    private final MigrateStepView from;
    private final MigrateStepView to;
    private final Integer issueCount;
    private final List<MigrateProjectCount> projects;
    private final Integer projectsTotal;
    private final boolean projectsTruncated;
    private final List<String> issueKeys;
    private final Integer migrated;
    private final Integer remaining;
    private final List<String> warnings;
    private final String message;
    private final MigrateStatusErrorCode errorCode;
    private final String planId;
    private final Long expiresAt;

    private MigrateWorkflowStatusResponse(boolean dryRun, MigrateStatus status, String workflow, MigrateStepView from,
                                          MigrateStepView to, Integer issueCount, List<MigrateProjectCount> projects,
                                          Integer projectsTotal, boolean projectsTruncated, List<String> issueKeys,
                                          Integer migrated, Integer remaining, List<String> warnings, String message,
                                          MigrateStatusErrorCode errorCode, String planId, Long expiresAt) {
        this.dryRun = dryRun;
        this.status = status;
        this.workflow = workflow;
        this.from = from;
        this.to = to;
        this.issueCount = issueCount;
        this.projects = Immutables.listOf(projects);
        this.projectsTotal = projectsTotal;
        this.projectsTruncated = projectsTruncated;
        this.issueKeys = Immutables.listOf(issueKeys);
        this.migrated = migrated;
        this.remaining = remaining;
        this.warnings = Immutables.listOf(warnings);
        this.message = message;
        this.errorCode = errorCode;
        this.planId = planId;
        this.expiresAt = expiresAt;
    }

    /**
     * @param projects at most the shown limit, the biggest first; {@code projectsTotal} is the full number
     * @param issueKeys at most the shown limit, lowest issue id first
     */
    public static MigrateWorkflowStatusResponse wouldMigrate(String workflow, MigrateStepView from, MigrateStepView to,
            int issueCount, List<MigrateProjectCount> projects, int projectsTotal, List<String> issueKeys,
            List<String> warnings, String message) {
        return new MigrateWorkflowStatusResponse(true, MigrateStatus.WOULD_MIGRATE, workflow, from, to, issueCount,
                projects, projectsTotal, projects.size() < projectsTotal, issueKeys, null, null, warnings, message,
                null, null, null);
    }

    /** No issue is on the source step. */
    public static MigrateWorkflowStatusResponse unchanged(String workflow, MigrateStepView from, MigrateStepView to,
            List<String> warnings, String message) {
        return new MigrateWorkflowStatusResponse(true, MigrateStatus.UNCHANGED, workflow, from, to, 0, null, 0, false,
                null, null, null, warnings, message, null, null, null);
    }

    /** @param remaining issues found on the source step after the move; {@code null} when it could not be counted */
    public static MigrateWorkflowStatusResponse migrated(String workflow, MigrateStepView from, MigrateStepView to,
            int issueCount, int migrated, Integer remaining, List<String> warnings, String message) {
        return new MigrateWorkflowStatusResponse(false, MigrateStatus.MIGRATED, workflow, from, to, issueCount, null,
                null, false, null, migrated, remaining, warnings, message, null, null, null);
    }

    /** Some issues were moved and read back; the rest were not touched. */
    public static MigrateWorkflowStatusResponse partiallyChanged(String workflow, MigrateStepView from,
            MigrateStepView to, int issueCount, int migrated, String message) {
        return new MigrateWorkflowStatusResponse(false, MigrateStatus.PARTIALLY_CHANGED, workflow, from, to,
                issueCount, null, null, false, null, migrated, null, null, message, null, null, null);
    }

    /** A native move started and was not confirmed; {@code migrated} are the issues read back before it. */
    public static MigrateWorkflowStatusResponse unknown(String workflow, MigrateStepView from, MigrateStepView to,
            int issueCount, int migrated, String message) {
        return new MigrateWorkflowStatusResponse(false, MigrateStatus.UNKNOWN, workflow, from, to, issueCount, null,
                null, false, null, migrated, null, null, message, null, null, null);
    }

    /** @param workflow as the caller wrote it when no workflow was found; {@code null} when none was named */
    public static MigrateWorkflowStatusResponse failed(boolean dryRun, String workflow, MigrateStepView from,
            MigrateStepView to, MigrateStatusErrorCode errorCode, String message) {
        return new MigrateWorkflowStatusResponse(dryRun, MigrateStatus.FAILED, workflow, from, to, null, null, null,
                false, null, null, null, null, message, errorCode, null, null);
    }

    public static MigrateWorkflowStatusResponse stale() {
        return failed(false, null, null, null, MigrateStatusErrorCode.PREVIEW_STALE,
                "Preview is missing, expired, foreign, consumed, or the workflow or its issues changed. Nothing was "
                        + "moved. Run preview again.");
    }

    public MigrateWorkflowStatusResponse withPlan(String id, long expiry) {
        return new MigrateWorkflowStatusResponse(true, status, workflow, from, to, issueCount, projects, projectsTotal,
                projectsTruncated, issueKeys, migrated, remaining, warnings, message, errorCode, id, expiry);
    }

    @JsonProperty("dryRun")
    public boolean isDryRun() { return dryRun; }

    @JsonProperty("undoWarning")
    public String getUndoWarning() { return "This operation cannot be rolled back through Undo."; }

    @JsonProperty("status")
    public MigrateStatus getStatus() { return status; }

    @JsonProperty("workflow")
    public String getWorkflow() { return workflow; }

    /** The step the issues leave; {@code null} when the request did not resolve to a step. */
    @JsonProperty("from")
    public MigrateStepView getFrom() { return from; }

    /** The step the issues move to; {@code null} when the request did not resolve to a step. */
    @JsonProperty("to")
    public MigrateStepView getTo() { return to; }

    /** Issues planned for the move; {@code null} for {@code FAILED}. */
    @JsonProperty("issueCount")
    public Integer getIssueCount() { return issueCount; }

    @JsonProperty("projects")
    public List<MigrateProjectCount> getProjects() { return projects; }

    @JsonProperty("projectsTotal")
    public Integer getProjectsTotal() { return projectsTotal; }

    @JsonProperty("projectsTruncated")
    public boolean isProjectsTruncated() { return projectsTruncated; }

    @JsonProperty("issueKeys")
    public List<String> getIssueKeys() { return issueKeys; }

    /** Issues moved and read back; {@code null} in a preview and for {@code FAILED}. */
    @JsonProperty("migrated")
    public Integer getMigrated() { return migrated; }

    /** Issues found on the source step after the move; {@code null} unless {@code MIGRATED}. */
    @JsonProperty("remaining")
    public Integer getRemaining() { return remaining; }

    @JsonProperty("warnings")
    public List<String> getWarnings() { return warnings; }

    @JsonProperty("message")
    public String getMessage() { return message; }

    @JsonProperty("errorCode")
    public MigrateStatusErrorCode getErrorCode() { return errorCode; }

    @JsonProperty("planId")
    public String getPlanId() { return planId; }

    @JsonProperty("expiresAt")
    public Long getExpiresAt() { return expiresAt; }
}
