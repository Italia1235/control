package ru.rasulov.workflow.api.dto.migrate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Input of {@code migrate_workflow_status}: preview with the workflow and the two step ids, apply with the preview's
 * planId only.
 */
public final class MigrateWorkflowStatusRequest {

    private final Boolean dryRun;
    private final String workflow;
    private final Integer fromStepId;
    private final Integer toStepId;
    private final String planId;

    @JsonCreator
    public MigrateWorkflowStatusRequest(@JsonProperty("dryRun") Boolean dryRun,
                                        @JsonProperty("workflow") String workflow,
                                        @JsonProperty("fromStepId") Integer fromStepId,
                                        @JsonProperty("toStepId") Integer toStepId,
                                        @JsonProperty("planId") String planId) {
        this.dryRun = dryRun;
        this.workflow = workflow;
        this.fromStepId = fromStepId;
        this.toStepId = toStepId;
        this.planId = planId;
    }

    @JsonProperty("dryRun")
    public Boolean isDryRun() { return dryRun; }

    /** Exact name of the active workflow, as {@code get_workflow} shows it. */
    @JsonProperty("workflow")
    public String getWorkflow() { return workflow; }

    /** Step of the main (active) version whose issues are moved. */
    @JsonProperty("fromStepId")
    public Integer getFromStepId() { return fromStepId; }

    /** Step of the main (active) version the issues move to. */
    @JsonProperty("toStepId")
    public Integer getToStepId() { return toStepId; }

    @JsonProperty("planId")
    public String getPlanId() { return planId; }
}
