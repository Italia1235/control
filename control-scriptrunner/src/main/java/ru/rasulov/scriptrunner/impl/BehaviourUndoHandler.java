package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.undo.UndoHandler;
import ru.rasulov.common.impl.undo.UndoStep;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteOutcome;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteRequest;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteSession;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteStatus;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.DecodeResult;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ManagedSpec;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Verified compensation for Control-managed ScriptRunner Behaviours.
 * Stores only typed Control definitions in journal snapshots (never raw Groovy code or SR secrets)
 * and verifies exact post-state before deleting a created Behaviour or restoring a prior version.
 */
@Named
public final class BehaviourUndoHandler implements UndoHandler {
    static final String KIND = "behaviour.configured";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BehaviourSource source;

    @Inject
    public BehaviourUndoHandler(@ComponentImport PluginAccessor plugins) {
        this.source = new BehaviourSource(plugins);
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public List<String> lockNames(UndoStep step) {
        return List.of(BehaviourConfigurationTools.LOCK_NAME);
    }

    @Override
    public boolean sameState(String leftJson, String rightJson) {
        if (Objects.equals(leftJson, rightJson)) return true;
        if (leftJson == null || rightJson == null) return false;
        try {
            return parseState(leftJson).equals(parseState(rightJson));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    @Override
    public Map<String, Object> publicIdentity(UndoStep step) {
        if (step == null || blank(step.getAfterJson())) return Map.of();
        try {
            DurableState after = parseState(step.getAfterJson());
            if (!after.exists() || blank(after.id())) return Map.of();
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.put("behaviourId", after.id());
            if (!blank(after.name())) identity.put("behaviourName", after.name());
            return Map.copyOf(identity);
        } catch (RuntimeException invalid) {
            return Map.of();
        }
    }

    @Override
    public String conflict(UndoStep step) {
        if (step == null || blank(step.getAfterJson())) {
            return "Behaviour operation has no confirmed post-state; its outcome is uncertain.";
        }
        if (blank(step.getBeforeJson())) {
            return "Behaviour operation has no recorded pre-state.";
        }
        DurableState before;
        DurableState after;
        try {
            before = parseState(step.getBeforeJson());
            after = parseState(step.getAfterJson());
        } catch (RuntimeException invalid) {
            return "Recorded Behaviour undo state is invalid.";
        }
        if (!after.exists() || blank(after.id())) {
            return "Behaviour operation has no confirmed Behaviour ID.";
        }
        if (before.exists() && !after.id().equals(before.id())) {
            return "Recorded Behaviour pre-state and post-state IDs do not match.";
        }

        Inventory inventory;
        try {
            inventory = source.readForWrite();
        } catch (ServiceException safe) {
            return safe.getMessage();
        } catch (RuntimeException failed) {
            return "ScriptRunner Behaviour state could not be verified for undo.";
        }
        return conflictAgainst(inventory, before, after);
    }

    @Override
    public void undo(UndoStep step, ApplicationUser actor) {
        if (step == null || blank(step.getAfterJson())) {
            throw new IllegalStateException("Behaviour operation has no confirmed post-state; its outcome is uncertain.");
        }
        if (blank(step.getBeforeJson())) {
            throw new IllegalStateException("Behaviour operation has no recorded pre-state.");
        }
        DurableState before = parseState(step.getBeforeJson());
        DurableState after = parseState(step.getAfterJson());
        if (!after.exists() || blank(after.id())) {
            throw new IllegalStateException("Behaviour operation has no confirmed Behaviour ID.");
        }
        if (before.exists() && !after.id().equals(before.id())) {
            throw new IllegalStateException("Recorded Behaviour pre-state and post-state IDs do not match.");
        }

        WriteSession session;
        Inventory inventory;
        try {
            session = source.openWrite();
            inventory = session.read();
        } catch (ServiceException safe) {
            throw new IllegalStateException(safe.getMessage());
        }

        String reason = conflictAgainst(inventory, before, after);
        if (reason != null) {
            throw new IllegalStateException(reason);
        }

        Configuration live = findById(inventory, after.id());
        if (matchesBefore(live, before)) {
            return;
        }

        WriteOutcome outcome;
        if (!before.exists()) {
            outcome = session.delete(after.id());
        } else {
            WriteRequest restoreRequest = BehaviourTemplateCodec.render(before.name(), before.spec());
            outcome = session.update(after.id(), restoreRequest);
        }

        if (outcome.status() != WriteStatus.CONFIRMED) {
            String message = !blank(outcome.message())
                    ? outcome.message()
                    : "ScriptRunner Behaviour undo did not reach a confirmed state.";
            throw new IllegalStateException(message);
        }
    }

    static String absentJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("exists", false);
        return root.toString();
    }

    static String stateJson(String id, String name, ManagedSpec spec) {
        if (blank(id)) throw new IllegalArgumentException("Behaviour ID must not be blank.");
        if (blank(name)) throw new IllegalArgumentException("Behaviour name must not be blank.");
        Objects.requireNonNull(spec, "spec");
        ObjectNode root = JSON.createObjectNode();
        root.put("disabled", false);
        root.put("exists", true);
        root.put("id", id);
        root.put("name", name);
        root.set("spec", BehaviourTemplateCodec.toSpecJson(spec));
        return root.toString();
    }

    private static String conflictAgainst(Inventory inventory, DurableState before, DurableState after) {
        Configuration live = findById(inventory, after.id());
        if (live == null) {
            if (!before.exists()) return null;
            return "Behaviour '" + after.id() + "' no longer exists; it was removed externally.";
        }
        DecodeResult decoded = BehaviourTemplateCodec.verifyAndDecode(live);
        if (decoded instanceof DecodeResult.Unmanaged) {
            return "Behaviour '" + after.id()
                    + "' was modified externally and is no longer an unmodified Control-managed configuration.";
        }
        ManagedSpec liveSpec = ((DecodeResult.Managed) decoded).spec();
        DurableState liveState = DurableState.present(live.id(), live.name(), live.disabled(), liveSpec);
        if (liveState.equals(before) || liveState.equals(after)) {
            return null;
        }
        return "Behaviour '" + after.id() + "' was modified externally since this operation completed.";
    }

    private static boolean matchesBefore(Configuration live, DurableState before) {
        if (!before.exists()) return live == null;
        if (live == null) return false;
        DecodeResult decoded = BehaviourTemplateCodec.verifyAndDecode(live);
        if (!(decoded instanceof DecodeResult.Managed managed)) return false;
        return DurableState.present(live.id(), live.name(), live.disabled(), managed.spec()).equals(before);
    }

    private static Configuration findById(Inventory inventory, String id) {
        for (Configuration cfg : inventory.configurations()) {
            if (id.equals(cfg.id())) return cfg;
        }
        return null;
    }

    private static DurableState parseState(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception failed) {
            throw new IllegalArgumentException("Cannot decode Behaviour undo state.", failed);
        }
        if (root == null || !root.isObject() || !root.has("exists") || !root.get("exists").isBoolean()) {
            throw new IllegalArgumentException("Behaviour undo state must contain boolean 'exists'.");
        }
        boolean exists = root.get("exists").asBoolean();
        if (!exists) {
            requireExactFields(root, Set.of("exists"));
            return DurableState.ABSENT;
        }
        requireExactFields(root, Set.of("exists", "id", "name", "disabled", "spec"));
        String id = requireText(root, "id");
        String name = requireText(root, "name");
        JsonNode disabledNode = root.get("disabled");
        if (!disabledNode.isBoolean()) throw new IllegalArgumentException("disabled must be boolean.");
        ManagedSpec spec = BehaviourTemplateCodec.parseSpecJson(root.get("spec"));
        return DurableState.present(id, name, disabledNode.asBoolean(), spec);
    }

    private static void requireExactFields(JsonNode node, Set<String> expected) {
        Set<String> actual = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(expected)) {
            throw new IllegalArgumentException("Unexpected fields in Behaviour undo state: " + actual);
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode val = node.get(field);
        if (val == null || !val.isTextual() || blank(val.asText())) {
            throw new IllegalArgumentException("Field '" + field + "' must be a non-blank string.");
        }
        return val.asText();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private record DurableState(boolean exists, String id, String name, boolean disabled, ManagedSpec spec) {
        private static final DurableState ABSENT = new DurableState(false, null, null, false, null);

        private static DurableState present(String id, String name, boolean disabled, ManagedSpec spec) {
            return new DurableState(true, id, name, disabled, spec);
        }
    }
}
