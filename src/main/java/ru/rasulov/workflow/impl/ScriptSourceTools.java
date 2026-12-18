package ru.rasulov.workflow.impl;

import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;
import ru.rasulov.workflow.api.ScriptSourceReader;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.LinkedHashMap;
import java.util.Map;

/** Transport registration of {@code get_script_source}: one script file, or the script of one workflow rule. */
@Named
public class ScriptSourceTools implements ToolProvider {

    private static final String MODES = "Pass either scriptPath, or workflow+version+actionId+ruleType+fingerprint "
            + "(the address of a rule as get_workflow_validators, get_workflow_conditions or get_workflow_postfunctions "
            + "returned it), not both and not a part of the address.";

    private final ScriptSourceReader reader;

    @Inject
    public ScriptSourceTools(ScriptSourceReader reader) {
        this.reader = reader;
    }

    @Override
    public Map<String, ToolCall> tools() {
        Map<String, ToolCall> tools = new LinkedHashMap<>();
        tools.put("get_script_source", this::getScriptSource);
        return tools;
    }

    private Object getScriptSource(JsonNode args) {
        ToolArguments.allowOnly(args, "scriptPath", "workflow", "version", "actionId", "ruleType", "fingerprint");
        String scriptPath = ToolArguments.optionalText(args, "scriptPath");
        String workflow = ToolArguments.optionalText(args, "workflow");
        String version = ToolArguments.optionalText(args, "version");
        Integer actionId = ToolArguments.optionalInt(args, "actionId");
        String ruleType = ToolArguments.optionalText(args, "ruleType");
        String fingerprint = ToolArguments.optionalText(args, "fingerprint");
        boolean anyOfAddress = workflow != null || version != null || actionId != null || ruleType != null
                || fingerprint != null;
        boolean wholeAddress = workflow != null && version != null && actionId != null && ruleType != null
                && fingerprint != null;
        if (scriptPath != null && !anyOfAddress) return reader.readFile(scriptPath);
        if (scriptPath == null && wholeAddress) return reader.readRule(workflow, version, actionId, ruleType, fingerprint);
        throw new InvalidRequestException(MODES);
    }
}
