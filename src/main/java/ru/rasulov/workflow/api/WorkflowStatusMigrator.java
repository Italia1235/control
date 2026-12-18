package ru.rasulov.workflow.api;

import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusRequest;
import ru.rasulov.workflow.api.dto.migrate.MigrateWorkflowStatusResponse;

/**
 * Moves the issues of one step of an active workflow to another step of the same workflow, natively and without
 * transitions. A dry run shows the issues and issues a plan; apply takes only that plan. The move cannot be undone.
 */
public interface WorkflowStatusMigrator {

    MigrateWorkflowStatusResponse migrate(MigrateWorkflowStatusRequest request);
}
