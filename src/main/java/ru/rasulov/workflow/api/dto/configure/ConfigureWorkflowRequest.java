package ru.rasulov.workflow.api.dto.configure;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.tools.RequestBodies;
import ru.rasulov.workflow.api.WorkflowLimits;
import ru.rasulov.workflow.api.dto.edit.WorkflowChange;
import java.util.Arrays;
import java.util.List;

/** Closed typed input with explicit absent-versus-null block validation. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConfigureWorkflowRequest(@JsonProperty Boolean dryRun, @JsonProperty WorkflowDefinition create, @JsonProperty Existing existing,
        @JsonProperty List<NewScreen> newScreens, @JsonProperty List<TransitionRule> transitionRules, @JsonProperty String planId) {
    public ConfigureWorkflowRequest {
        if (newScreens != null) newScreens = ru.rasulov.common.api.dto.Immutables.listOf(newScreens);
        if (transitionRules != null) transitionRules = ru.rasulov.common.api.dto.Immutables.listOf(transitionRules);
    }
    @JsonCreator(mode=JsonCreator.Mode.DELEGATING)
    public static ConfigureWorkflowRequest parse(JsonNode value) {
        if (!value.isObject()) throw new InvalidRequestException("configure_workflow takes an object.");
        value.fieldNames().forEachRemaining(key -> {
            if (!List.of("dryRun","create","existing","newScreens","transitionRules","planId").contains(key))
                throw new InvalidRequestException("Unknown configure_workflow property '" + key + "'.");
        });
        checkBlocks(value,"");
        JsonNode mode=value.get("dryRun"), token=value.get("planId");
        if (mode==null || !mode.isBoolean()) throw new InvalidRequestException("dryRun must be explicitly true or false.");
        if (token!=null && !token.isTextual()) throw new InvalidRequestException("planId must be text.");
        return new ConfigureWorkflowRequest(mode.booleanValue(), child(value,"create",WorkflowDefinition.class),
                child(value,"existing",Existing.class), array(value,"newScreens",NewScreen[].class),
                array(value,"transitionRules",TransitionRule[].class),token==null?null:token.textValue());
    }
    private static void checkBlocks(JsonNode value,String path) {
        if(value.isObject()) value.fields().forEachRemaining(entry -> {
            String at=path.isEmpty()?entry.getKey():path+"."+entry.getKey();
            if(entry.getValue().isNull() && List.of("create","existing","changes","newScreens","transitionRules","screen","removeValidators","removeRequiredFields","removeConditions","removePostFunctions","addValidators","addConditions","addPostFunctions","parameters","rules").contains(entry.getKey()))
                throw new InvalidRequestException("Block '"+entry.getKey()+"' cannot be null; omit it instead (request path: "+at+").");
            if (entry.getKey().equals("conditionTree")) {
                if (entry.getValue().isNull()) throw new InvalidRequestException("Block 'conditionTree' cannot be null; omit it instead (request path: " + at + ").");
                if (!entry.getValue().isObject())
                    throw new InvalidRequestException("Block 'conditionTree' must be an object with nodes, not " + entry.getValue().getNodeType().name().toLowerCase() + " (request path: " + at + ").");
            }
            if (at.endsWith(".conditionTree.nodes")) {
                if (entry.getValue().isNull()) throw new InvalidRequestException("Block 'nodes' cannot be null; omit it instead (request path: " + at + ").");
                if (!entry.getValue().isArray())
                    throw new InvalidRequestException("Block 'nodes' must be an array, not " + entry.getValue().getNodeType().name().toLowerCase() + " (request path: " + at + ").");
            }
            if (entry.getKey().equals("addConditions") && !entry.getValue().isObject())
                throw new InvalidRequestException("Block 'addConditions' must be an object with operator and rules, not "+entry.getValue().getNodeType().name().toLowerCase()+" (request path: "+at+").");
            if(List.of("removeValidators","removeRequiredFields","removeConditions","removePostFunctions","addValidators","addPostFunctions","rules").contains(entry.getKey()) && !entry.getValue().isArray() && !entry.getValue().isNull())
                throw new InvalidRequestException("Block '"+entry.getKey()+"' must be an array, not "+entry.getValue().getNodeType().name().toLowerCase()+" (request path: "+at+").");
            if (at.equals("existing.changes") && (!entry.getValue().isArray() || entry.getValue().isEmpty()
                    || entry.getValue().size() > WorkflowLimits.MAX_CHANGES))
                throw new InvalidRequestException("existing.changes must be an array of 1 to "+WorkflowLimits.MAX_CHANGES+" changes (request path: "+at+").");
            if (entry.getKey().equals("transitionKey") && !entry.getValue().isTextual())
                throw new InvalidRequestException("transitionKey must be text (request path: "+at+").");
            checkBlocks(entry.getValue(),at);
        });
        else if(value.isArray()) for(int i=0;i<value.size();i++) {
            JsonNode item=value.get(i);
            if(item.isNull()) throw new InvalidRequestException("Arrays cannot contain null entries (request path: "+path+"["+i+"]).");
            if (path.endsWith(".addConditions.rules")) checkConditionRule(item, path + "[" + i + "]");
            if (path.endsWith(".conditionTree.nodes")) {
                checkTreeNode(item, path + "[" + i + "]");
                if (item.path("template").isTextual()) checkConditionRule(item, path + "[" + i + "]");
            }
            if (path.endsWith(".removeValidators")) {
                String at = path + "[" + i + "]";
                if (!item.isObject()) throw new InvalidRequestException("removeValidators entries must be objects {position, expectedFingerprint} (request path: " + at + ").");
                JsonNode position = item.get("position"), fingerprint = item.get("expectedFingerprint");
                if (position != null && !(position.isIntegralNumber() && position.canConvertToInt()))
                    throw new InvalidRequestException("removeValidators position must be an integer (request path: " + at + ".position).");
                if (fingerprint != null && !fingerprint.isTextual())
                    throw new InvalidRequestException("removeValidators expectedFingerprint must be text (request path: " + at + ".expectedFingerprint).");
            }
            if (path.endsWith(".removeConditions")) {
                String at = path + "[" + i + "]";
                if (!item.isObject()) throw new InvalidRequestException("removeConditions entries must be objects {path, expectedFingerprint} (request path: " + at + ").");
                JsonNode nodePath = item.get("path"), fingerprint = item.get("expectedFingerprint");
                if (nodePath != null) {
                    if (!nodePath.isArray()) throw new InvalidRequestException("removeConditions path must be an array of integers (request path: " + at + ".path).");
                    for (JsonNode index : nodePath) if (!(index.isIntegralNumber() && index.canConvertToInt()))
                        throw new InvalidRequestException("removeConditions path must contain only integers (request path: " + at + ".path).");
                }
                if (fingerprint != null && !fingerprint.isTextual())
                    throw new InvalidRequestException("removeConditions expectedFingerprint must be text (request path: " + at + ".expectedFingerprint).");
            }
            if (path.endsWith(".removePostFunctions")) {
                String at = path + "[" + i + "]";
                if (!item.isObject()) throw new InvalidRequestException("removePostFunctions entries must be objects {position, expectedFingerprint} (request path: " + at + ").");
                JsonNode position = item.get("position"), fingerprint = item.get("expectedFingerprint");
                if (position != null && !(position.isIntegralNumber() && position.canConvertToInt()))
                    throw new InvalidRequestException("removePostFunctions position must be an integer (request path: " + at + ".position).");
                if (fingerprint != null && !fingerprint.isTextual())
                    throw new InvalidRequestException("removePostFunctions expectedFingerprint must be text (request path: " + at + ".expectedFingerprint).");
            }
            if (path.endsWith(".removeRequiredFields") && !item.isTextual())
                throw new InvalidRequestException("removeRequiredFields must contain only text field IDs (request path: " + path + "[" + i + "]).");
            if (path.endsWith(".addPostFunctions")) {
                String at = path + "[" + i + "]";
                if (!item.isObject() || !item.path("template").isTextual())
                    throw new InvalidRequestException("addPostFunctions entries must be objects {template, parameters} with text template (request path: " + at + ").");
                JsonNode parameters = item.get("parameters");
                if (parameters != null) {
                    if (!parameters.isObject()) throw new InvalidRequestException(at + ".parameters must be an object.");
                    parameters.fields().forEachRemaining(entry -> {
                        String key = entry.getKey();
                        JsonNode node = entry.getValue();
                        boolean valid = switch (key) {
                            case "fieldId", "value", "expectedFingerprint" -> node.isTextual();
                            case "fromActionId", "position" -> node.isIntegralNumber() && node.canConvertToInt();
                            case "argOverrides" -> node.isArray() && java.util.stream.StreamSupport.stream(
                                    java.util.Spliterators.spliteratorUnknownSize(node.elements(), 0), false).allMatch(
                                    o -> o.isObject() && o.size() == 2 && o.path("key").isTextual() && o.path("value").isTextual());
                            default -> false;
                        };
                        if (!valid) throw new InvalidRequestException(at + ".parameters accepts only text fieldId, value and expectedFingerprint, integer fromActionId and position, and argOverrides, an array of objects with exactly the text keys key and value.");
                    });
                }
            }
            if (path.equals("existing.changes") && item.isObject()) {
                JsonNode status = item.get("newStatus");
                if (item.has("statusId") && (!item.get("statusId").isTextual() || item.get("statusId").textValue().isBlank()))
                    throw new InvalidRequestException("statusId must be nonblank text.");
                if (item.has("propertyKey") && !item.get("propertyKey").isTextual())
                    throw new InvalidRequestException("propertyKey must be text (request path: " + path + "[" + i + "].propertyKey).");
                if (item.has("propertyValue") && !item.get("propertyValue").isTextual())
                    throw new InvalidRequestException("propertyValue must be text (request path: " + path + "[" + i + "].propertyValue).");
                if (status != null) {
                    if (!"ADD_STATUS".equals(item.path("op").asText()) || item.has("statusId") || !status.isObject())
                        throw new InvalidRequestException("ADD_STATUS requires exactly one of statusId or newStatus; newStatus is forbidden for other operations.");
                    status.fieldNames().forEachRemaining(key -> {
                        if (!List.of("name","category","description").contains(key))
                            throw new InvalidRequestException("Unknown newStatus property '" + key + "'.");
                    });
                    for (String key : List.of("name","category")) if (!status.has(key) || !status.get(key).isTextual())
                        throw new InvalidRequestException("newStatus." + key + " must be text.");
                    if (status.has("description") && !status.get("description").isTextual())
                        throw new InvalidRequestException("newStatus.description must be text.");
                }
            }
            checkBlocks(item,path+"["+i+"]");
        }
    }
    /** The parameters of one condition rule as far as their types decide which template they can belong to; the rest is checked by the planner. */
    private static void checkConditionRule(JsonNode item, String itemPath) {
        String template = item.path("template").textValue();
        if ("only_reporter".equals(template) || "only_assignee".equals(template) || "hide_transition".equals(template)) {
            JsonNode parameters = item.path("parameters");
            if (!parameters.isObject() || !parameters.isEmpty()) {
                throw new InvalidRequestException(template + " requires empty parameters {} (request path: "
                        + itemPath + ".parameters).");
            }
        } else if ("previous_status".equals(template)) {
            JsonNode parameters = item.path("parameters");
            String at = itemPath + ".parameters";
            if (!parameters.isObject()) throw new InvalidRequestException(at + " must be an object.");
            parameters.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode node = entry.getValue();
                if ("statusId".equals(key) || "mode".equals(key)) {
                    if (!node.isTextual()) throw new InvalidRequestException(at + "." + key + " must be text.");
                } else if ("invert".equals(key)) {
                    if (!node.isBoolean()) throw new InvalidRequestException(at + ".invert must be a boolean.");
                } else {
                    throw new InvalidRequestException(at + " accepts only statusId, mode and optional boolean invert, not '" + key + "'.");
                }
            });
        } else if ("group".equals(template) || "project_role".equals(template)) {
            JsonNode parameters = item.path("parameters");
            String at = itemPath + ".parameters";
            if (!parameters.isObject()) throw new InvalidRequestException(at + " must be an object.");
            parameters.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode node = entry.getValue();
                if (node.isNull()) throw new InvalidRequestException(at + "." + key + " cannot be null; omit it instead.");
                if ("group".equals(key)) {
                    if (!node.isTextual()) throw new InvalidRequestException(at + ".group must be text.");
                } else if ("roles".equals(key)) {
                    if (!node.isArray()) throw new InvalidRequestException(at + ".roles must be an array of role names or role IDs.");
                    for (int i = 0; i < node.size(); i++) {
                        JsonNode role = node.get(i);
                        if (!(role.isTextual() || role.isIntegralNumber() && role.canConvertToLong()))
                            throw new InvalidRequestException(at + ".roles[" + i + "] must be a role name (text) or a role ID (integer).");
                    }
                } else if ("invert".equals(key)) {
                    if (!node.isBoolean()) throw new InvalidRequestException(at + ".invert must be a boolean (true or false), not " + node.getNodeType().name().toLowerCase() + ".");
                }
            });
        } else if ("users".equals(template) || "user_in_fields".equals(template)) {
            String listKey = "users".equals(template) ? "userKeys" : "fieldIds";
            JsonNode parameters = item.path("parameters");
            String at = itemPath + ".parameters";
            if (!parameters.isObject()) throw new InvalidRequestException(at + " must be an object.");
            parameters.fields().forEachRemaining(entry -> {
                if (listKey.equals(entry.getKey())) {
                    if (!entry.getValue().isArray()) throw new InvalidRequestException(at + "." + listKey + " must be an array of strings.");
                    for (JsonNode id : entry.getValue()) if (!id.isTextual())
                        throw new InvalidRequestException(at + "." + listKey + " must contain only strings.");
                } else if (!"invert".equals(entry.getKey()) || !entry.getValue().isBoolean()) {
                    throw new InvalidRequestException(at + " accepts only " + listKey + " and optional boolean invert.");
                }
            });
        }
    }

    /**
     * The types of one row of a {@code conditionTree}, checked before any conversion so that a string where a number belongs or a null is
     * named by its request path; unknown keys are named by the conversion that follows, and the meaning of the rows is the planner's.
     */
    private static void checkTreeNode(JsonNode item, String at) {
        if (!item.isObject()) throw new InvalidRequestException("conditionTree.nodes entries must be objects {parent, kind, ...} (request path: " + at + ").");
        item.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode node = entry.getValue();
            String here = at + "." + key;
            if (node.isNull()) throw new InvalidRequestException("conditionTree row field '" + key + "' cannot be null; omit it instead (request path: " + here + ").");
            switch (key) {
                case "parent" -> {
                    if (!(node.isIntegralNumber() && node.canConvertToInt()))
                        throw new InvalidRequestException("conditionTree row parent must be an integer, the row number of the parent (request path: " + here + ").");
                }
                case "kind", "operator", "template" -> {
                    if (!node.isTextual()) throw new InvalidRequestException("conditionTree row " + key + " must be text (request path: " + here + ").");
                }
                case "parameters" -> {
                    if (!node.isObject()) throw new InvalidRequestException("conditionTree row parameters must be an object (request path: " + here + ").");
                }
                case "source" -> {
                    if (!node.isObject()) throw new InvalidRequestException("conditionTree row source must be an object {path, expectedFingerprint} (request path: " + here + ").");
                    JsonNode path = node.get("path"), fingerprint = node.get("expectedFingerprint");
                    if (node.has("path") && !path.isArray())
                        throw new InvalidRequestException("conditionTree row source.path must be an array of integers (request path: " + here + ".path).");
                    if (path != null) for (int index = 0; index < path.size(); index++) {
                        JsonNode element = path.get(index);
                        if (!(element.isIntegralNumber() && element.canConvertToInt()))
                            throw new InvalidRequestException("conditionTree row source.path must contain only integers (request path: " + here + ".path[" + index + "]).");
                    }
                    if (fingerprint != null && !fingerprint.isTextual())
                        throw new InvalidRequestException("conditionTree row source.expectedFingerprint must be text (request path: " + here + ".expectedFingerprint).");
                    node.fields().forEachRemaining(field -> {
                        if (field.getValue().isNull())
                            throw new InvalidRequestException("conditionTree row source field '" + field.getKey() + "' cannot be null; omit it instead (request path: " + here + "." + field.getKey() + ").");
                    });
                }
                default -> { }
            }
        });
    }
    private static <T> T child(JsonNode value,String key,Class<T> type) { return value.has(key)?RequestBodies.parse(value.get(key).toString(),type,key):null; }
    private static <T> List<T> array(JsonNode value,String key,Class<T[]> type) { return value.has(key)?Arrays.asList(RequestBodies.parse(value.get(key).toString(),type,key)):null; }
    public Boolean isDryRun() { return dryRun; }
    public String getPlanId() { return planId; }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Existing(@JsonProperty String workflow, @JsonProperty String version, @JsonProperty String expectedRevision,
            @JsonProperty List<WorkflowChange> changes) {
        public Existing { if (changes != null) changes = ru.rasulov.common.api.dto.Immutables.listOf(changes); }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NewScreen(@JsonProperty String key, @JsonProperty String name, @JsonProperty String description, @JsonProperty List<String> fieldIds) {
        public NewScreen { if (fieldIds != null) fieldIds = ru.rasulov.common.api.dto.Immutables.listOf(fieldIds); }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TransitionRule(@JsonProperty String transitionKey, @JsonProperty Integer actionId, @JsonProperty ScreenChoice screen,
            @JsonProperty List<RemoveValidator> removeValidators, @JsonProperty List<String> removeRequiredFields,
            @JsonProperty List<RemoveCondition> removeConditions, @JsonProperty List<RemovePostFunction> removePostFunctions,
            @JsonProperty List<Validator> addValidators, @JsonProperty Conditions addConditions, @JsonProperty List<PostFunction> addPostFunctions,
            @JsonProperty ConditionTree conditionTree) {
        /** A rule without a condition tree: the flat {@code addConditions} and the removals only. */
        public TransitionRule(String transitionKey, Integer actionId, ScreenChoice screen, List<RemoveValidator> removeValidators,
                List<String> removeRequiredFields, List<RemoveCondition> removeConditions, List<RemovePostFunction> removePostFunctions,
                List<Validator> addValidators, Conditions addConditions, List<PostFunction> addPostFunctions) {
            this(transitionKey, actionId, screen, removeValidators, removeRequiredFields, removeConditions, removePostFunctions,
                    addValidators, addConditions, addPostFunctions, null);
        }
        public TransitionRule {
            if (removeValidators != null) removeValidators = ru.rasulov.common.api.dto.Immutables.listOf(removeValidators);
            if (removeRequiredFields != null) removeRequiredFields = ru.rasulov.common.api.dto.Immutables.listOf(removeRequiredFields);
            if (removeConditions != null) removeConditions = ru.rasulov.common.api.dto.Immutables.listOf(removeConditions);
            if (removePostFunctions != null) removePostFunctions = ru.rasulov.common.api.dto.Immutables.listOf(removePostFunctions);
            if (addValidators != null) addValidators = ru.rasulov.common.api.dto.Immutables.listOf(addValidators);
            if (addPostFunctions != null) addPostFunctions = ru.rasulov.common.api.dto.Immutables.listOf(addPostFunctions);
        }
    }
    /**
     * The target condition tree of one transition as flat rows in depth-first order, parent before its children. Row numbers
     * count from 1; {@code parent} is the number of the parent row, 0 only for the first row, which is the root.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionTree(@JsonProperty List<TreeNode> nodes) {
        public ConditionTree { if (nodes != null) nodes = ru.rasulov.common.api.dto.Immutables.listOf(nodes); }
    }
    /**
     * One row: {@code GROUP} (operator, and source when it expands an existing group), {@code KEEP} (source only: an existing leaf or
     * whole subtree, unchanged) or {@code LEAF} (template and parameters as in addConditions.rules).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TreeNode(@JsonProperty Integer parent, @JsonProperty String kind, @JsonProperty String operator,
            @JsonProperty TreeSource source, @JsonProperty String template, @JsonProperty Parameters parameters) { }
    /** An existing node of the transition's condition tree exactly as get_workflow_conditions read it: its path and its fingerprint. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TreeSource(@JsonProperty List<Integer> path, @JsonProperty String expectedFingerprint) {
        public TreeSource { if (path != null) path = ru.rasulov.common.api.dto.Immutables.listOf(path); }
    }
    /** Addresses one validator of a transition as read by {@code get_workflow_validators}: its position and its fingerprint. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RemoveValidator(@JsonProperty Integer position, @JsonProperty String expectedFingerprint) { }
    /** Addresses one post-function of a transition as read by {@code get_workflow_postfunctions}: its position and its fingerprint. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RemovePostFunction(@JsonProperty Integer position, @JsonProperty String expectedFingerprint) { }
    /** Addresses one node of the condition tree of a transition as read by {@code get_workflow_conditions}: its path and its fingerprint. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RemoveCondition(@JsonProperty List<Integer> path, @JsonProperty String expectedFingerprint) {
        public RemoveCondition { if (path != null) path = ru.rasulov.common.api.dto.Immutables.listOf(path); }
    }
    /**
     * {@code update_issue_field} takes fieldId and value; the two assign templates take no parameters; {@code copy_existing} takes
     * fromActionId, position and expectedFingerprint (as get_workflow_postfunctions returns them for the source) and optional argOverrides.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostFunction(@JsonProperty String template, @JsonProperty PostFunctionParameters parameters) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostFunctionParameters(@JsonProperty String fieldId, @JsonProperty String value, @JsonProperty Integer fromActionId,
            @JsonProperty Integer position, @JsonProperty String expectedFingerprint, @JsonProperty List<ArgOverride> argOverrides) {
        public PostFunctionParameters {
            if (argOverrides != null) argOverrides = ru.rasulov.common.api.dto.Immutables.listOf(argOverrides);
        }
    }
    /** A new text value for the argument {@code key} that the copied post-function already has. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ArgOverride(@JsonProperty String key, @JsonProperty String value) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Validator(@JsonProperty String template, @JsonProperty Parameters parameters) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Condition(@JsonProperty String template, @JsonProperty Parameters parameters) { }
    public record Conditions(@JsonProperty String operator, @JsonProperty List<Condition> rules) {
        public Conditions { if (rules != null) rules = ru.rasulov.common.api.dto.Immutables.listOf(rules); }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Parameters(@JsonProperty List<String> fieldIds, @JsonProperty String group, @JsonProperty List<String> roles,
                             @JsonProperty Boolean invert, @JsonProperty List<String> userKeys,
                             @JsonProperty String statusId, @JsonProperty String mode) {
        public Parameters {
            if (fieldIds != null) fieldIds = ru.rasulov.common.api.dto.Immutables.listOf(fieldIds);
            if (roles != null) roles = ru.rasulov.common.api.dto.Immutables.listOf(roles);
            if (userKeys != null) userKeys = ru.rasulov.common.api.dto.Immutables.listOf(userKeys);
        }
    }
    public record ScreenChoice(@JsonProperty String action, @JsonProperty String screenId, @JsonProperty String screenName, @JsonProperty String screenKey) {
        @JsonCreator(mode=JsonCreator.Mode.DELEGATING)
        public static ScreenChoice parse(JsonNode value) {
            if (value.isTextual() && "KEEP".equals(value.textValue())) return new ScreenChoice("KEEP",null,null,null);
            if (!value.isObject()) throw new InvalidRequestException("screen must be KEEP or a SET/CLEAR object.");
            value.fieldNames().forEachRemaining(key -> {
                if (!List.of("action","screenId","screenName","screenKey").contains(key))
                    throw new InvalidRequestException("Unknown screen property '" + key + "'.");
            });
            String action = text(value,"action"), id = text(value,"screenId"), name = text(value,"screenName"), key = text(value,"screenKey");
            int references = (id == null ? 0 : 1) + (name == null ? 0 : 1) + (key == null ? 0 : 1);
            if (!("SET".equals(action) && references == 1 || "CLEAR".equals(action) && references == 0))
                throw new InvalidRequestException("SET needs exactly one of screenId, screenName, screenKey; CLEAR accepts none.");
            return new ScreenChoice(action,id,name,key);
        }
        private static String text(JsonNode object, String key) {
            JsonNode value = object.get(key);
            if (value == null) return null;
            if (!value.isTextual() || value.textValue().isBlank()) throw new InvalidRequestException(key + " must be nonblank text.");
            return value.textValue();
        }
        @JsonValue public Object json() {
            if ("KEEP".equals(action)) return "KEEP";
            java.util.Map<String,String> value = new java.util.LinkedHashMap<>();value.put("action", action);
            if (screenId != null) value.put("screenId", screenId);
            if (screenName != null) value.put("screenName", screenName);
            if (screenKey != null) value.put("screenKey", screenKey);
            return value;
        }
    }
}
