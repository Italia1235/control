package ru.rasulov.workflow.api;

import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView;

/**
 * Reads the post-functions of the unconditional result of every transition of one version of an existing workflow,
 * with the revision that {@code configure_workflow} takes as {@code existing.expectedRevision}.
 */
public interface WorkflowPostFunctionReader {

    WorkflowPostFunctionsView read(String workflow, String version);
}
