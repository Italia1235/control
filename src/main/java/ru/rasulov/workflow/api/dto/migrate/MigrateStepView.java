package ru.rasulov.workflow.api.dto.migrate;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A step of the workflow with the status it is linked to. */
public final class MigrateStepView {

    private final int stepId;
    private final String statusId;
    private final String statusName;
    private final String category;

    public MigrateStepView(int stepId, String statusId, String statusName, String category) {
        this.stepId = stepId;
        this.statusId = statusId;
        this.statusName = statusName;
        this.category = category;
    }

    @JsonProperty("stepId")
    public int getStepId() { return stepId; }

    @JsonProperty("statusId")
    public String getStatusId() { return statusId; }

    @JsonProperty("statusName")
    public String getStatusName() { return statusName; }

    /** Status category key: {@code new}, {@code indeterminate} or {@code done}. */
    @JsonProperty("category")
    public String getCategory() { return category; }
}
