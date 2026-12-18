package ru.rasulov.workflow.api.dto.migrate;

/** Why a {@code migrate_workflow_status} call did not move issues. */
public enum MigrateStatusErrorCode {
    /** The request is malformed, the workflow is inactive, or both steps are the same. */
    VALIDATION_ERROR,
    /** No workflow has this name. */
    UNKNOWN_WORKFLOW,
    /** A step id is not a step of the main (active) version of the workflow. */
    UNKNOWN_STEP,
    /** More issues than one plan may move. */
    TOO_MANY_ISSUES,
    /** The plan is absent, expired, foreign, consumed, or the workflow or its issues changed after the preview. */
    PREVIEW_STALE,
    /** Jira failed before any issue was moved. */
    JIRA_ERROR
}
