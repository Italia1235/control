package ru.rasulov.workflow.api.dto.migrate;

/** Outcome of {@code migrate_workflow_status}. */
public enum MigrateStatus {
    /** Preview: issues are on the source step and would be moved; a plan is issued. */
    WOULD_MIGRATE,
    /** No issue is on the source step: nothing to move, no plan. */
    UNCHANGED,
    /** Every planned issue was moved and read back. */
    MIGRATED,
    /** Some issues were moved and the rest were left untouched; the message says which. */
    PARTIALLY_CHANGED,
    /** Nothing was moved: the request is refused or the plan is stale. */
    FAILED,
    /** A native move started and could not be confirmed. */
    UNKNOWN
}
