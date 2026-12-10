package ru.rasulov.common.impl.lookup;

import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.api.LookupService;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.ToolArguments;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The lookup tools of {@code common-tools.json}: {@code list_projects}, {@code list_issue_types} and the read-only grounding lookups. */
@Named
public class LookupTools implements ToolProvider {

    private final LookupService lookupService;

    @Inject
    public LookupTools(LookupService lookupService) {
        this.lookupService = lookupService;
    }

    @Override
    public Map<String, ToolCall> tools() {
        Map<String, ToolCall> tools = new LinkedHashMap<String, ToolCall>();
        tools.put("list_projects", arguments -> {
            ToolArguments.allowOnly(arguments, "query", "limit");
            return lookupService.listProjects(ToolArguments.optionalText(arguments, "query"),
                    ToolArguments.optionalInt(arguments, "limit"));
        });
        tools.put("list_issue_types", arguments -> {
            ToolArguments.allowOnly(arguments, "query", "limit");
            return lookupService.listIssueTypes(ToolArguments.optionalText(arguments, "query"),
                    ToolArguments.optionalInt(arguments, "limit"));
        });
        tools.put("list_priorities", arguments -> {
            ToolArguments.allowOnly(arguments, "query", "limit", "project");
            return lookupService.listPriorities(ToolArguments.optionalText(arguments, "query"),
                    ToolArguments.optionalInt(arguments, "limit"),
                    ToolArguments.optionalText(arguments, "project"));
        });
        tools.put("list_issue_link_types", arguments -> {
            ToolArguments.allowOnly(arguments, "query", "limit");
            return lookupService.listIssueLinkTypes(ToolArguments.optionalText(arguments, "query"),
                    ToolArguments.optionalInt(arguments, "limit"));
        });
        tools.put("list_issue_events", arguments -> {
            ToolArguments.allowOnly(arguments, "query", "limit");
            return lookupService.listIssueEvents(ToolArguments.optionalText(arguments, "query"),
                    ToolArguments.optionalInt(arguments, "limit"));
        });
        tools.put("lookup_principals", arguments -> {
            ToolArguments.allowOnly(arguments, "usernames", "groups", "projectRoles");
            return lookupService.lookupPrincipals(textList(arguments, "usernames"), textList(arguments, "groups"),
                    textList(arguments, "projectRoles"));
        });
        return tools;
    }

    private static List<String> textList(JsonNode arguments, String name) {
        JsonNode value = arguments.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isArray()) {
            throw new InvalidRequestException("The argument '" + name + "' must be a list of text.");
        }
        List<String> items = new ArrayList<String>();
        for (JsonNode item : value) {
            if (!item.isTextual()) {
                throw new InvalidRequestException("The argument '" + name + "' must be a list of text.");
            }
            items.add(item.textValue());
        }
        return items;
    }
}
