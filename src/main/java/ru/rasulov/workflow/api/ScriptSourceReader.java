package ru.rasulov.workflow.api;

import ru.rasulov.workflow.api.dto.edit.ScriptSourceView;

/**
 * Reads the source of a ScriptRunner script, read-only and for administrators only: a file from the script roots of
 * ScriptRunner, or the script that a workflow rule runs (its inline text, or the file it points to).
 */
public interface ScriptSourceReader {

    /** The file {@code scriptPath} inside the script roots; the text is redacted and cut to the response limit. */
    ScriptSourceView readFile(String scriptPath);

    /**
     * The script of the validator, condition or post-function that {@code get_workflow_*} reported with this
     * {@code fingerprint} on the transition {@code actionId} of {@code version} ({@code ACTIVE} or {@code DRAFT}).
     *
     * @param ruleType {@code VALIDATOR}, {@code CONDITION} or {@code POST_FUNCTION}
     */
    ScriptSourceView readRule(String workflow, String version, int actionId, String ruleType, String fingerprint);
}
