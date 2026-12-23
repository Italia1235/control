package ru.rasulov.scriptrunner.impl;

import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.PluginInformation;
import com.atlassian.plugin.module.ContainerAccessor;
import com.atlassian.plugin.module.ContainerManagedPlugin;
import ru.rasulov.common.api.exception.ServiceException;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Reads one detached inventory through the enabled ScriptRunner plugin, without linking against its classes. */
final class BehaviourSource {
    private static final String PLUGIN_KEY = "com.onresolve.jira.groovy.groovyrunner";
    private static final String BEHAVIOURS = "com.onresolve.jira.behaviours.";
    private static final String TYPES = BEHAVIOURS + "types.";
    private static final String MODEL = "com.onresolve.scriptrunner.model.";
    static final String WILDCARD = "*";
    private static final Pattern VERIFIED_VERSION = Pattern.compile("9\\.46\\.[0-9]+(?:[.+-].+)?");

    enum MappingKind { PROJECT, SERVICE_DESK }

    record Mapping(MappingKind kind, String scopeId, String typeId) {
        boolean wildcard() { return WILDCARD.equals(scopeId) || WILDCARD.equals(typeId); }
    }

    enum ScriptKind { NONE, INLINE, FILE, UNKNOWN }

    record Script(ScriptKind kind, String value, boolean hasParameters, String parametersDigest,
                  String contentDigest, boolean verifiable) {
        private static final Script NONE = new Script(ScriptKind.NONE, null, false, null, null, true);

        Script(ScriptKind kind, String value) {
            this(kind, value, false, null, null, true);
        }

        Script(ScriptKind kind, String value, boolean hasParameters, String parametersDigest) {
            this(kind, value, hasParameters, parametersDigest, null, true);
        }

        boolean unsupported() { return kind != ScriptKind.NONE; }
    }

    record Condition(String kind, Long roleId, String valueDigest, boolean verifiable) {
        Condition(String kind, Long roleId) {
            this(kind, roleId, null, true);
        }
    }

    record Field(String id, boolean hidden, boolean required, boolean readOnly,
                 List<Condition> when, List<Condition> except, Script script) { }

    record Configuration(String id, String name, String description, String guideWorkflow,
                         boolean disabled, List<Mapping> mappings,
                         List<Field> fields, Script initialiser) {
        Configuration(String id, String name, boolean disabled, List<Mapping> mappings,
                      List<Field> fields, Script initialiser) {
            this(id, name, null, null, disabled, mappings, fields, initialiser);
        }

        boolean shared() { return mappings.size() > 1 || (!mappings.isEmpty() && mappings.get(0).wildcard()); }
    }

    record Inventory(String version, boolean verifiedFormat, List<Configuration> configurations) { }

    record ProjectPair(String projectId, String issueTypeId) {
        ProjectPair {
            validatePositiveDecimal(projectId, "projectId");
            validatePositiveDecimal(issueTypeId, "issueTypeId");
        }

        long projectLong() { return Long.parseLong(projectId); }
        long issueTypeLong() { return Long.parseLong(issueTypeId); }
        Mapping toMapping() { return new Mapping(MappingKind.PROJECT, projectId, issueTypeId); }
    }

    record FieldScript(String fieldId, String script) {
        FieldScript {
            if (blank(fieldId)) throw new IllegalArgumentException("Field ID must not be blank.");
            if (blank(script)) throw new IllegalArgumentException("Field script must not be blank.");
        }
    }

    record WriteRequest(String name, String description, List<ProjectPair> mappings,
                        String initialiserScript, List<FieldScript> fieldScripts) {
        WriteRequest {
            if (blank(name)) throw new IllegalArgumentException("Behaviour name must not be blank.");
            if (mappings == null || mappings.isEmpty()) throw new IllegalArgumentException("Mappings must not be empty.");
            if (blank(initialiserScript)) throw new IllegalArgumentException("Initialiser script must not be blank.");
            description = description == null ? "" : description;
            mappings = mappings.stream()
                    .distinct()
                    .sorted(Comparator.comparing(ProjectPair::projectId).thenComparing(ProjectPair::issueTypeId))
                    .toList();
            List<FieldScript> sortedFields = fieldScripts == null ? List.of() : fieldScripts.stream()
                    .sorted(Comparator.comparing(FieldScript::fieldId))
                    .toList();
            Set<String> seenFields = new LinkedHashSet<>();
            for (FieldScript fs : sortedFields) {
                if (!seenFields.add(fs.fieldId())) {
                    throw new IllegalArgumentException("Duplicate controlling field script: " + fs.fieldId());
                }
            }
            fieldScripts = List.copyOf(sortedFields);
        }
    }

    enum WriteStatus { CONFIRMED, ROLLED_BACK, PARTIAL, UNKNOWN }

    record WriteOutcome(WriteStatus status, String behaviourId, Configuration persisted, String message) { }

    record HandlerMeta(boolean present, String uuid, String validator, String validatorMethod,
                       boolean exactClass, boolean scriptExactClass, String extraDigest, boolean extraVerifiable) {
        static final HandlerMeta ABSENT = new HandlerMeta(false, null, null, null, true, true, "", true);
    }

    record FieldDetail(Field field, String name, HandlerMeta meta, Object rawField) { }

    record FullConfig(Configuration config, HandlerMeta initMeta, List<FieldDetail> fields,
                      boolean configExactClass, String extraDigest, boolean extraVerifiable,
                      Object rawConfig, Object rawInit) { }

    record FullInventory(String version, boolean verifiedFormat, List<FullConfig> configs,
                         boolean configCopyable, boolean validatorCopyable,
                         boolean fieldCopyable, boolean scriptCopyable) {
        Inventory toInventory() {
            return new Inventory(version, verifiedFormat, configs.stream().map(FullConfig::config).toList());
        }

        FullConfig findById(String id) {
            for (FullConfig fc : configs) {
                if (fc.config().id().equals(id)) return fc;
            }
            return null;
        }
    }

    private final PluginAccessor plugins;

    BehaviourSource(PluginAccessor plugins) {
        this.plugins = plugins;
    }

    Inventory read() {
        try {
            Plugin plugin = enabledPlugin(plugins);
            String version = pluginVersion(plugin);
            Shape shape = new Shape(plugin);
            Object manager = component(plugin, shape.getComponent, shape.manager);
            Object mappingService = component(plugin, shape.getComponent, shape.mappingService);
            Map<?, ?> configs = (Map<?, ?>) required(shape.getConfigs.invoke(manager));
            Object mappings = required(shape.getMappings.invoke(mappingService));
            return new Inventory(version, isVerifiedVersion(version), shape.inventory(configs, mappings));
        } catch (SourceFailure safe) {
            throw safe;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError incompatible) {
            throw new SourceFailure("ScriptRunner has an incompatible Behaviour structure.");
        } catch (ReflectiveOperationException | RuntimeException failed) {
            // Exceptions and their causes can contain stored configuration. Never pass them to MCP or its logger.
            throw new SourceFailure("ScriptRunner Behaviour data could not be read.");
        }
    }

    /** Validates both read and write shapes (even on an empty catalog) and reads one bulk inventory. */
    Inventory readForWrite() {
        return openWrite().read();
    }

    /** Binds read and write shapes plus SR components once so recovery does not depend on reloading a disabled plugin. */
    WriteSession openWrite() {
        try {
            Plugin plugin = enabledPlugin(plugins);
            String version = pluginVersion(plugin);
            WriteShape writeShape = new WriteShape(plugin);
            Object manager = component(plugin, writeShape.read.getComponent, writeShape.read.manager);
            Object mappingService = component(plugin, writeShape.read.getComponent, writeShape.read.mappingService);
            return new WriteSession(plugins, version, isVerifiedVersion(version), writeShape, manager, mappingService);
        } catch (SourceFailure safe) {
            throw safe;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError incompatible) {
            throw new SourceFailure("ScriptRunner has an incompatible Behaviour write structure.");
        } catch (ReflectiveOperationException | RuntimeException failed) {
            throw new SourceFailure("ScriptRunner Behaviour write components could not be initialized.");
        }
    }

    /** Binds read, inline-script write, property copiers and SR Groovy parser once for configure_behaviour_script. */
    ScriptWriteSession openScriptWrite() {
        try {
            Plugin plugin = enabledPlugin(plugins);
            String version = pluginVersion(plugin);
            ScriptWriteShape writeShape = new ScriptWriteShape(plugin);
            Object manager = component(plugin, writeShape.read.getComponent, writeShape.read.manager);
            Object mappingService = component(plugin, writeShape.read.getComponent, writeShape.read.mappingService);
            return new ScriptWriteSession(plugins, version, isVerifiedVersion(version), writeShape, manager, mappingService);
        } catch (SourceFailure safe) {
            throw safe;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError incompatible) {
            throw new SourceFailure("ScriptRunner has an incompatible Behaviour script write structure.");
        } catch (ReflectiveOperationException | RuntimeException failed) {
            throw new SourceFailure("ScriptRunner Behaviour script write components could not be initialized.");
        }
    }

    static Plugin enabledPlugin(PluginAccessor plugins) {
        Plugin plugin = plugins.getEnabledPlugin(PLUGIN_KEY);
        if (plugin == null) {
            throw new SourceFailure(plugins.getPlugin(PLUGIN_KEY) == null
                    ? "ScriptRunner is not installed." : "ScriptRunner is disabled.");
        }
        return plugin;
    }

    static String pluginVersion(Plugin plugin) {
        PluginInformation info = plugin.getPluginInformation();
        String version = info == null ? null : info.getVersion();
        return blank(version) ? null : version;
    }

    static boolean isVerifiedVersion(String version) {
        return version != null && VERIFIED_VERSION.matcher(version).matches();
    }

    private static Object component(Plugin plugin, Method getter, Class<?> type) {
        try {
            Object component = getter.invoke(null, type);
            if (type.isInstance(component)) return component;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Do not expose SR exception text.
        }
        // SR 9.46.0 keeps BehaviourMappingsService only as a bean of its own Spring context: getPluginComponent misses it.
        Object bean = containerBean(plugin, type);
        if (bean != null) return bean;
        throw new SourceFailure("A required ScriptRunner Behaviour component is unavailable.");
    }

    /** The only bean of {@code type} in the plugin's own Spring context, or {@code null}. */
    static Object containerBean(Plugin plugin, Class<?> type) {
        try {
            ContainerAccessor container = plugin instanceof ContainerManagedPlugin managed
                    ? managed.getContainerAccessor() : null;
            Collection<?> beans = container == null ? null : container.getBeansOfType(type);
            if (beans != null && beans.size() == 1) {
                Object bean = beans.iterator().next();
                if (type.isInstance(bean)) return bean;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Do not expose SR exception text.
        }
        return null;
    }

    /** Binds all read accessors before either bulk read, including the element types of empty collections. */
    private static final class Shape {
        private final Class<?> manager, mappingService, configType, fieldType, validatorType,
                conditionType, roleType, scriptType, abstractScript;
        private final Method getComponent, getConfigs, getMappings;
        private final Method configId, configName, configDescription, configGuideWorkflow, disabled, init, fields;
        private final Method fieldId, hidden, required, readOnly, when, except, conditionKind, conditionValue, roleValue;
        private final Method validatorScript, validator, validatorMethod, secure, script, path, scriptParameters;
        private final MappingShape projects, servicedesks;

        private Shape(Plugin plugin) throws ClassNotFoundException, NoSuchMethodException {
            Class<?> runner = load(plugin, "com.onresolve.scriptrunner.runner.ScriptRunnerImpl");
            getComponent = runner.getMethod("getPluginComponent", Class.class);
            if (!Modifier.isStatic(getComponent.getModifiers()) || getComponent.getReturnType() == void.class) {
                throw new NoSuchMethodException();
            }
            manager = load(plugin, BEHAVIOURS + "BehaviourManager");
            mappingService = load(plugin, BEHAVIOURS + "BehaviourMappingsService");
            configType = load(plugin, TYPES + "BehaviourEditState");
            Class<?> mappingsType = load(plugin, TYPES + "BehaviourMappings");
            getConfigs = getter(manager, "getAllConfigs", Map.class, String.class, configType);
            getMappings = getter(mappingService, "getMappings", mappingsType);

            fieldType = load(plugin, TYPES + "FieldState");
            validatorType = load(plugin, TYPES + "ServerValidationField");
            requireSubtype(validatorType, fieldType);
            conditionType = load(plugin, TYPES + "Condition");
            roleType = load(plugin, TYPES + "RoleCondition");
            requireSubtype(conditionType, roleType);
            scriptType = load(plugin, MODEL + "ScriptConfiguration");
            abstractScript = load(plugin, MODEL + "AbstractScriptConfiguration");
            requireSubtype(abstractScript, scriptType);

            configId = getter(configType, "getId", String.class);
            configName = getter(configType, "getName", String.class);
            configDescription = getter(configType, "getDescription", String.class);
            configGuideWorkflow = getter(configType, "getGuideWorkflow", String.class);
            disabled = getter(configType, "getDisabled", boolean.class);
            init = getter(configType, "getInit", validatorType);
            fields = getter(configType, "getFields", List.class, fieldType);
            fieldId = getter(fieldType, "getId", String.class);
            hidden = getter(fieldType, "getHidden", boolean.class);
            required = getter(fieldType, "getRequired", boolean.class);
            readOnly = getter(fieldType, "getReadonly", boolean.class);
            when = getter(fieldType, "getWhen", List.class, conditionType);
            except = getter(fieldType, "getExcept", List.class, conditionType);
            conditionKind = getter(conditionType, "getKind", String.class);
            conditionValue = getter(conditionType, "getValue", Object.class);
            roleValue = getter(roleType, "getValue", Long.class);
            validatorScript = getter(validatorType, "getValidatorScript", scriptType);
            validator = getter(validatorType, "getValidator", String.class);
            validatorMethod = getter(validatorType, "getValidatorMethod", String.class);
            secure = getter(abstractScript, "getSecure", boolean.class);
            script = getter(abstractScript, "getScript", String.class);
            path = getter(abstractScript, "getScriptPath", String.class);
            scriptParameters = getter(abstractScript, "getParameters", Map.class);

            projects = new MappingShape(plugin, mappingsType, MappingKind.PROJECT,
                    "getProjects", "Project", "getIssueTypes", "IssueType");
            servicedesks = new MappingShape(plugin, mappingsType, MappingKind.SERVICE_DESK,
                    "getServicedesks", "ServiceDesk", "getRequestTypes", "RequestType");
        }

        private List<Configuration> inventory(Map<?, ?> configs, Object mappings) throws ReflectiveOperationException {
            Map<String, LinkedHashSet<Mapping>> byConfig = new HashMap<>();
            projects.index(mappings, configs, byConfig);
            servicedesks.index(mappings, configs, byConfig);
            List<Configuration> inventory = new ArrayList<>(configs.size());
            for (Map.Entry<?, ?> entry : configs.entrySet()) {
                Object config = instance(configType, entry.getValue());
                String id = identifier(configId.invoke(config));
                if (!id.equals(entry.getKey())) throw malformed();
                Set<Mapping> scopes = byConfig.get(id);
                List<Field> rules = new ArrayList<>();
                for (Object value : (List<?>) required(fields.invoke(config))) {
                    Object field = instance(fieldType, value);
                    rules.add(new Field(identifier(fieldId.invoke(field)), (boolean) hidden.invoke(field),
                            (boolean) required.invoke(field), (boolean) readOnly.invoke(field),
                            conditions(when.invoke(field)), conditions(except.invoke(field)), scriptOf(field)));
                }
                inventory.add(new Configuration(id, (String) required(configName.invoke(config)),
                        (String) configDescription.invoke(config), (String) configGuideWorkflow.invoke(config),
                        (boolean) disabled.invoke(config), scopes == null ? List.of() : List.copyOf(scopes),
                        List.copyOf(rules), scriptOf(init.invoke(config))));
            }
            return List.copyOf(inventory);
        }

        private List<Condition> conditions(Object list) throws ReflectiveOperationException {
            List<?> values = (List<?>) required(list);
            if (values.isEmpty()) return List.of();
            List<Condition> conditions = new ArrayList<>(values.size());
            for (Object value : values) {
                Object condition = instance(conditionType, value);
                String kind = identifier(conditionKind.invoke(condition));
                if (roleType.isInstance(condition)) {
                    conditions.add(new Condition(kind, (Long) required(roleValue.invoke(condition)), null, true));
                } else {
                    Object rawValue = conditionValue.invoke(condition);
                    DigestResult digest = digestConditionValue(condition.getClass().getName(), rawValue);
                    conditions.add(new Condition(kind, null, digest.digest(), digest.verifiable()));
                }
            }
            return List.copyOf(conditions);
        }

        private Script scriptOf(Object rule) throws ReflectiveOperationException {
            if (rule == null) return Script.NONE;
            Object config = validatorScript.invoke(rule);
            String legacy = (String) validator.invoke(rule);
            String method = (String) validatorMethod.invoke(rule);
            boolean hasParams = false;
            String paramsDigest = null;
            boolean paramsVerifiable = true;
            boolean isSecure = false;
            String inline = null;
            String file = null;
            boolean exactScriptType = config == null || config.getClass() == scriptType;
            if (config != null && abstractScript.isInstance(config)) {
                Map<?, ?> params = (Map<?, ?>) scriptParameters.invoke(config);
                hasParams = params != null && !params.isEmpty();
                if (hasParams) {
                    DigestResult pd = digestCanonical(params);
                    paramsDigest = pd.digest();
                    paramsVerifiable = pd.verifiable();
                }
                isSecure = (boolean) secure.invoke(config);
                inline = (String) script.invoke(config);
                file = (String) path.invoke(config);
            }
            // "server" is the normal validator marker in 9.46.0, including rows with no script.
            if (!(blank(legacy) || "server".equals(legacy)) || !blank(method)) {
                boolean verifiable = exactScriptType && paramsVerifiable;
                String digest = verifiable
                        ? digestUnknownScript(config == null ? null : config.getClass().getName(),
                                legacy, method, config != null, isSecure, inline, file, paramsDigest)
                        : null;
                return new Script(ScriptKind.UNKNOWN, null, hasParams, paramsDigest, digest, verifiable);
            }
            if (config == null) return Script.NONE;
            if (!exactScriptType) {
                return new Script(ScriptKind.UNKNOWN, null, hasParams, paramsDigest, null, false);
            }
            if (isSecure) {
                String digest = paramsVerifiable
                        ? digestUnknownScript(config.getClass().getName(),
                                legacy, method, true, true, inline, file, paramsDigest)
                        : null;
                return new Script(ScriptKind.UNKNOWN, null, hasParams, paramsDigest, digest, paramsVerifiable);
            }
            if (!blank(inline) && blank(file)) {
                return new Script(ScriptKind.INLINE, inline, hasParams, paramsDigest, null, paramsVerifiable);
            }
            if (blank(inline) && !blank(file)) {
                return new Script(ScriptKind.FILE, file, hasParams, paramsDigest, null, paramsVerifiable);
            }
            String digest = paramsVerifiable
                    ? digestUnknownScript(config.getClass().getName(),
                            legacy, method, true, false, inline, file, paramsDigest)
                    : null;
            return new Script(ScriptKind.UNKNOWN, null, hasParams, paramsDigest, digest, paramsVerifiable);
        }
    }

    private static final class MappingShape {
        private final MappingKind kind;
        private final Class<?> parentType, childType;
        private final Method parents, children, parentId, childId, parentConfig, childConfig;

        private MappingShape(Plugin plugin, Class<?> mappingsType, MappingKind kind, String parentGetter,
                             String parentName, String childGetter, String childName)
                throws ClassNotFoundException, NoSuchMethodException {
            this.kind = kind;
            parentType = load(plugin, TYPES + parentName);
            childType = load(plugin, TYPES + childName);
            parents = getter(mappingsType, parentGetter, Set.class, parentType);
            children = getter(parentType, childGetter, Set.class, childType);
            parentId = getter(parentType, "getId", Long.class);
            childId = getter(childType, "getId", Long.class);
            parentConfig = getter(parentType, "getConfiguration", String.class);
            childConfig = getter(childType, "getConfiguration", String.class);
        }

        private void index(Object mappings, Map<?, ?> configs, Map<String, LinkedHashSet<Mapping>> byConfig)
                throws ReflectiveOperationException {
            for (Object value : (Set<?>) required(parents.invoke(mappings))) {
                Object parent = instance(parentType, value);
                String scope = mappingId(parentId.invoke(parent));
                add(configs, byConfig, (String) parentConfig.invoke(parent), scope, WILDCARD);
                for (Object member : (Set<?>) required(children.invoke(parent))) {
                    Object child = instance(childType, member);
                    String type = mappingId(childId.invoke(child));
                    add(configs, byConfig, (String) childConfig.invoke(child), scope, type);
                }
            }
        }

        private void add(Map<?, ?> configs, Map<String, LinkedHashSet<Mapping>> byConfig,
                         String ref, String scope, String type) {
            if (blank(ref)) return;
            if (!configs.containsKey(ref)) {
                throw new SourceFailure("A ScriptRunner Behaviour mapping refers to a missing configuration.");
            }
            byConfig.computeIfAbsent(ref, key -> new LinkedHashSet<>()).add(new Mapping(kind, scope, type));
        }
    }

    private static final Pattern POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]*");

    /** Bound read+write adapter session; keeps component handles so recovery never reloads a disabled SR plugin. */
    final class WriteSession {
        private final PluginAccessor plugins;
        private final String version;
        private final boolean verifiedFormat;
        private final WriteShape shape;
        private final Object manager;
        private final Object mappingService;
        private final Map<String, RawConfig> captured = new LinkedHashMap<>();

        private WriteSession(PluginAccessor plugins, String version, boolean verifiedFormat,
                             WriteShape shape, Object manager, Object mappingService) {
            this.plugins = plugins;
            this.version = version;
            this.verifiedFormat = verifiedFormat;
            this.shape = shape;
            this.manager = manager;
            this.mappingService = mappingService;
        }

        String version() { return version; }
        boolean verifiedFormat() { return verifiedFormat; }

        Inventory read() {
            ensureEnabled();
            try {
                return readFromBound(true);
            } catch (SourceFailure safe) {
                throw safe;
            } catch (ReflectiveOperationException | RuntimeException failed) {
                throw new SourceFailure("ScriptRunner Behaviour data could not be read.");
            }
        }

        WriteOutcome create(WriteRequest request) {
            Objects.requireNonNull(request, "request");
            ensureEnabled();
            String createdId = null;
            try {
                Object rawId = shape.createConfig.invoke(manager, request.name(), request.description());
                createdId = identifier(rawId);
                shape.setConfig.invoke(manager, buildWriteEditState(createdId, request));
                for (ProjectPair pair : request.mappings()) {
                    addProjectMapping(createdId, pair);
                }
                if (!isPluginEnabled()) {
                    throw new MidWriteFailure("ScriptRunner became disabled during Behaviour creation.");
                }
            } catch (MidWriteFailure failed) {
                return recoverCreate(createdId, request, failed.getMessage());
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return recoverCreate(createdId, request,
                        "ScriptRunner Behaviour creation failed and was rolled back.");
            }
            return verifyCreate(createdId, request);
        }

        WriteOutcome update(String id, WriteRequest target) {
            if (blank(id)) throw new IllegalArgumentException("Behaviour ID must not be blank.");
            Objects.requireNonNull(target, "target");
            RawConfig before = captured.get(id);
            if (before == null) {
                throw new IllegalStateException("Target Behaviour was not captured in this write session.");
            }
            Set<ProjectPair> beforePairs = concreteProjectPairs(before.mappings);
            Set<ProjectPair> targetPairs = new LinkedHashSet<>(target.mappings());
            List<ProjectPair> toAdd = targetPairs.stream().filter(p -> !beforePairs.contains(p)).toList();
            List<ProjectPair> toRemove = beforePairs.stream().filter(p -> !targetPairs.contains(p)).toList();

            // Journal of steps whose ScriptRunner call has begun; only those are owned by compensation.
            List<ProjectPair> startedAdds = new ArrayList<>();
            List<ProjectPair> startedRemoves = new ArrayList<>();
            ensureEnabled();
            try {
                shape.setConfig.invoke(manager, buildWriteEditState(id, target));
                for (ProjectPair pair : toAdd) {
                    addProjectMapping(id, pair, () -> startedAdds.add(pair));
                }
                for (ProjectPair pair : toRemove) {
                    deleteProjectMapping(id, pair, () -> startedRemoves.add(pair));
                }
                if (!isPluginEnabled()) {
                    throw new MidWriteFailure("ScriptRunner became disabled during Behaviour update.");
                }
            } catch (MidWriteFailure failed) {
                return compensate("update", id, before, beforePairs, startedAdds, startedRemoves, target,
                        failed.getMessage());
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return compensate("update", id, before, beforePairs, startedAdds, startedRemoves, target,
                        "ScriptRunner Behaviour update failed and was rolled back.");
            }
            return verifyUpdate(id, target, before, beforePairs);
        }

        WriteOutcome delete(String id) {
            if (blank(id)) throw new IllegalArgumentException("Behaviour ID must not be blank.");
            RawConfig before = captured.get(id);
            if (before == null) {
                throw new IllegalStateException("Target Behaviour was not captured in this write session.");
            }
            Set<ProjectPair> beforePairs = concreteProjectPairs(before.mappings);
            ensureEnabled();
            try {
                shape.deleteMappingsByBehaviourId.invoke(mappingService, id);
                shape.deleteConfig.invoke(manager, id);
                if (!isPluginEnabled()) {
                    throw new MidWriteFailure("ScriptRunner became disabled during Behaviour deletion.");
                }
            } catch (MidWriteFailure failed) {
                return recoverDelete(id, before, beforePairs, failed.getMessage());
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return recoverDelete(id, before, beforePairs,
                        "ScriptRunner Behaviour deletion failed and was rolled back.");
            }
            try {
                Inventory after = readFromBound(false);
                if (findById(after, id) == null) {
                    return new WriteOutcome(WriteStatus.CONFIRMED, id, null, null);
                }
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return recoverDelete(id, before, beforePairs,
                        "ScriptRunner Behaviour deletion outcome could not be verified and deletion was rolled back.");
            }
            return recoverDelete(id, before, beforePairs,
                    "ScriptRunner Behaviour deletion could not be confirmed.");
        }

        private WriteOutcome verifyCreate(String createdId, WriteRequest request) {
            Inventory after;
            try {
                after = readFromBound(false);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return recoverCreate(createdId, request,
                        "ScriptRunner Behaviour creation outcome could not be verified and creation was rolled back.");
            }
            Configuration persisted = findById(after, createdId);
            if (persisted != null && matchesWriteRequest(persisted, createdId, request)) {
                return new WriteOutcome(WriteStatus.CONFIRMED, createdId, persisted, null);
            }
            return recoverCreate(createdId, request,
                    "ScriptRunner persisted unexpected Behaviour state and creation was rolled back.");
        }

        /**
         * Compensates a failed creation. Only an object whose identifier createConfig returned to this session is
         * considered owned; it is removed only while its state is exactly what the operation wrote. Anything
         * uncertain (unreadable state, same-name object without a returned identifier, foreign changes or foreign
         * bindings) is left untouched and reported as UNKNOWN.
         */
        private WriteOutcome recoverCreate(String createdId, WriteRequest request, String reason) {
            Inventory current;
            try {
                current = readFromBound(false);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.UNKNOWN, createdId, null,
                        "ScriptRunner Behaviour creation failed and the stored state could not be read; "
                                + "recovery changed nothing"
                                + (createdId == null ? ", so a Behaviour named '" + request.name()
                                        + "' created by this operation cannot be ruled out."
                                        : "; Behaviour " + createdId + " may remain."));
            }
            if (createdId == null) {
                List<String> candidates = new ArrayList<>();
                for (Configuration cfg : current.configurations()) {
                    if (!captured.containsKey(cfg.id()) && request.name().equals(cfg.name())) {
                        candidates.add(cfg.id());
                    }
                }
                if (candidates.isEmpty()) {
                    return new WriteOutcome(WriteStatus.ROLLED_BACK, null, null, reason);
                }
                return new WriteOutcome(WriteStatus.UNKNOWN, null, null,
                        "ScriptRunner Behaviour creation failed with an uncertain outcome; ownership of "
                                + "Behaviour " + String.join(", ", candidates)
                                + " could not be established, so recovery changed nothing.");
            }
            Configuration actual = findById(current, createdId);
            if (actual == null) {
                return new WriteOutcome(WriteStatus.ROLLED_BACK, null, null, reason);
            }
            Set<Mapping> ownMappings = new LinkedHashSet<>();
            for (ProjectPair pair : request.mappings()) ownMappings.add(pair.toMapping());
            boolean ownConfig = sameConfiguration(actual, createdId, request)
                    || isFreshlyCreated(actual, request);
            boolean foreignMappings = false;
            for (Mapping mapping : actual.mappings()) {
                if (!ownMappings.contains(mapping)) foreignMappings = true;
            }
            if (!ownConfig || foreignMappings) {
                return new WriteOutcome(WriteStatus.UNKNOWN, createdId, null,
                        "ScriptRunner Behaviour creation failed, but Behaviour " + createdId
                                + " was changed by someone else after creation, so recovery left it unchanged. "
                                + "Current bindings: " + mappingsText(actual.mappings()) + ".");
            }
            try {
                for (Mapping mapping : actual.mappings()) {
                    deleteProjectMapping(createdId, new ProjectPair(mapping.scopeId(), mapping.typeId()));
                }
                shape.deleteConfig.invoke(manager, createdId);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.PARTIAL, createdId, null,
                        "ScriptRunner Behaviour creation failed and automatic recovery did not complete.");
            }
            try {
                Inventory after = readFromBound(false);
                if (findById(after, createdId) == null) {
                    return new WriteOutcome(WriteStatus.ROLLED_BACK, null, null, reason);
                }
                return new WriteOutcome(WriteStatus.PARTIAL, createdId, null,
                        "ScriptRunner Behaviour creation failed and partial configuration remains.");
            } catch (SourceFailure dangling) {
                return new WriteOutcome(WriteStatus.PARTIAL, createdId, null,
                        "ScriptRunner Behaviour creation failed and partial mappings remain.");
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.UNKNOWN, createdId, null,
                        "ScriptRunner Behaviour creation failed and recovery state could not be verified.");
            }
        }

        /** State createConfig itself produces before the setConfig call of the same operation. */
        private boolean isFreshlyCreated(Configuration actual, WriteRequest request) {
            return request.name().equals(actual.name()) && !actual.disabled()
                    && nullToEmpty(actual.description()).equals(request.description())
                    && nullToEmpty(actual.guideWorkflow()).isEmpty()
                    && actual.initialiser().kind() == ScriptKind.NONE
                    && actual.fields().isEmpty();
        }

        private WriteOutcome verifyUpdate(String id, WriteRequest target, RawConfig before,
                                          Set<ProjectPair> beforePairs) {
            Inventory after;
            try {
                after = readFromBound(false);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return recoverUpdate(id, before, beforePairs, target,
                        "ScriptRunner Behaviour update outcome could not be verified and update was rolled back.");
            }
            Configuration persisted = findById(after, id);
            if (persisted != null && matchesWriteRequest(persisted, id, target)) {
                return new WriteOutcome(WriteStatus.CONFIRMED, id, persisted, null);
            }
            return recoverUpdate(id, before, beforePairs, target,
                    "ScriptRunner persisted unexpected Behaviour state and update was rolled back.");
        }

        /** Recovery after a fully executed update whose persisted result did not verify: every planned step ran. */
        private WriteOutcome recoverUpdate(String id, RawConfig before, Set<ProjectPair> beforePairs,
                                           WriteRequest target, String reason) {
            Set<ProjectPair> targetPairs = new LinkedHashSet<>(target.mappings());
            List<ProjectPair> added = targetPairs.stream().filter(p -> !beforePairs.contains(p)).toList();
            List<ProjectPair> removed = beforePairs.stream().filter(p -> !targetPairs.contains(p)).toList();
            return compensate("update", id, before, beforePairs, added, removed, target, reason);
        }

        private WriteOutcome recoverDelete(String id, RawConfig before, Set<ProjectPair> beforePairs, String reason) {
            return compensate("deletion", id, before, beforePairs, List.of(), List.copyOf(beforePairs), null, reason);
        }

        /**
         * Reverts only what this operation provably changed. The current state is read first; any read failure or
         * divergence of the configuration from both the captured and the written state leaves everything untouched
         * (UNKNOWN). Bindings the operation did not request are never added or removed.
         */
        private WriteOutcome compensate(String verb, String id, RawConfig before, Set<ProjectPair> beforePairs,
                                        List<ProjectPair> added, List<ProjectPair> removed,
                                        WriteRequest target, String reason) {
            String head = "ScriptRunner Behaviour " + verb + " failed";
            Inventory current;
            try {
                current = readFromBound(false);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.UNKNOWN, id, null,
                        head + " and the stored state could not be read; recovery changed nothing. "
                                + "Behaviour " + id + " may be in an intermediate state.");
            }
            Configuration actual = findById(current, id);
            boolean restoreConfig;
            if (actual == null) {
                if (target != null) {
                    return new WriteOutcome(WriteStatus.UNKNOWN, id, null,
                            head + ", but Behaviour " + id + " no longer exists; recovery changed nothing.");
                }
                restoreConfig = true;
            } else if (sameConfiguration(actual, before)) {
                restoreConfig = false;
            } else if (target != null && sameConfiguration(actual, id, target)) {
                restoreConfig = true;
            } else {
                return new WriteOutcome(WriteStatus.UNKNOWN, id, null,
                        head + ", but Behaviour " + id + " differs from both its prior and its written state "
                                + "(changed by someone else), so recovery changed nothing. Current bindings: "
                                + mappingsText(actual.mappings()) + ".");
            }
            Set<ProjectPair> actualPairs = new LinkedHashSet<>();
            if (actual != null) {
                for (Mapping mapping : actual.mappings()) {
                    if (mapping.kind() == MappingKind.PROJECT && !mapping.wildcard()) {
                        actualPairs.add(new ProjectPair(mapping.scopeId(), mapping.typeId()));
                    }
                }
            }
            try {
                if (restoreConfig) {
                    shape.setConfig.invoke(manager, buildRawEditState(before));
                }
                for (ProjectPair pair : added) {
                    if (actualPairs.contains(pair)) deleteProjectMapping(id, pair);
                }
                for (ProjectPair pair : removed) {
                    if (!actualPairs.contains(pair)) addProjectMapping(id, pair);
                }
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.PARTIAL, id, null,
                        head + " and automatic recovery did not complete.");
            }
            try {
                Inventory after = readFromBound(false);
                Configuration restored = findById(after, id);
                if (restored != null && sameConfiguration(restored, before)) {
                    Set<ProjectPair> restoredPairs = new LinkedHashSet<>();
                    boolean foreign = false;
                    for (Mapping mapping : restored.mappings()) {
                        if (mapping.kind() != MappingKind.PROJECT || mapping.wildcard()) {
                            foreign = true;
                            continue;
                        }
                        ProjectPair pair = new ProjectPair(mapping.scopeId(), mapping.typeId());
                        restoredPairs.add(pair);
                        if (!beforePairs.contains(pair)) foreign = true;
                    }
                    if (restoredPairs.containsAll(beforePairs)
                            && added.stream().noneMatch(restoredPairs::contains)) {
                        return new WriteOutcome(WriteStatus.ROLLED_BACK, id, restored,
                                foreign ? reason + " Bindings added by someone else were preserved." : reason);
                    }
                }
                return new WriteOutcome(WriteStatus.PARTIAL, id, null,
                        head + " and prior state could not be fully restored.");
            } catch (SourceFailure malformed) {
                return new WriteOutcome(WriteStatus.PARTIAL, id, null,
                        head + " and prior state could not be fully restored.");
            } catch (ReflectiveOperationException | RuntimeException failed) {
                return new WriteOutcome(WriteStatus.UNKNOWN, id, null,
                        head + " and recovery state could not be verified.");
            }
        }

        private Inventory readFromBound(boolean captureRaw) throws ReflectiveOperationException {
            Map<?, ?> configs = (Map<?, ?>) required(shape.read.getConfigs.invoke(manager));
            Object mappings = required(shape.read.getMappings.invoke(mappingService));
            List<Configuration> list = shape.read.inventory(configs, mappings);
            if (captureRaw) {
                captured.clear();
                Map<String, List<Mapping>> mappingsById = new HashMap<>();
                for (Configuration cfg : list) {
                    mappingsById.put(cfg.id(), cfg.mappings());
                }
                for (Map.Entry<?, ?> entry : configs.entrySet()) {
                    Object raw = instance(shape.read.configType, entry.getValue());
                    String id = identifier(shape.read.configId.invoke(raw));
                    captured.put(id, captureRawConfig(raw, id, mappingsById.getOrDefault(id, List.of())));
                }
            }
            return new Inventory(version, verifiedFormat, list);
        }

        private RawConfig captureRawConfig(Object raw, String id, List<Mapping> mappings)
                throws ReflectiveOperationException {
            String name = (String) required(shape.read.configName.invoke(raw));
            String description = (String) shape.read.configDescription.invoke(raw);
            String guideWorkflow = (String) shape.read.configGuideWorkflow.invoke(raw);
            boolean disabled = (boolean) shape.read.disabled.invoke(raw);
            RawHandler init = captureRawHandler(shape.read.init.invoke(raw));
            List<RawField> rawFields = new ArrayList<>();
            for (Object value : (List<?>) required(shape.read.fields.invoke(raw))) {
                Object field = instance(shape.read.fieldType, value);
                rawFields.add(new RawField(
                        identifier(shape.read.fieldId.invoke(field)),
                        (boolean) shape.read.hidden.invoke(field),
                        (boolean) shape.read.required.invoke(field),
                        (boolean) shape.read.readOnly.invoke(field),
                        List.copyOf((List<?>) required(shape.read.when.invoke(field))),
                        List.copyOf((List<?>) required(shape.read.except.invoke(field))),
                        captureRawHandler(field)));
            }
            return new RawConfig(id, name, description, guideWorkflow, disabled, init,
                    List.copyOf(rawFields), List.copyOf(mappings));
        }

        private RawHandler captureRawHandler(Object handler) throws ReflectiveOperationException {
            if (handler == null) return RawHandler.ABSENT;
            Object sc = shape.read.validatorScript.invoke(handler);
            String validator = (String) shape.read.validator.invoke(handler);
            String validatorMethod = (String) shape.read.validatorMethod.invoke(handler);
            if (sc == null) {
                return new RawHandler(true, false, null, null, null, false, null, false, null, true, validator, validatorMethod);
            }
            boolean exactScriptType = sc.getClass() == shape.read.scriptType;
            boolean secure = (boolean) shape.read.secure.invoke(sc);
            String script = (String) shape.read.script.invoke(sc);
            String path = (String) shape.read.path.invoke(sc);
            Map<?, ?> rawParams = (Map<?, ?>) shape.read.scriptParameters.invoke(sc);
            Map<String, Object> copiedParams = copyRawParameters(rawParams);
            boolean hasParams = copiedParams != null && !copiedParams.isEmpty();
            DigestResult pd = hasParams ? digestCanonical(copiedParams) : new DigestResult(null, true);
            return new RawHandler(true, true, sc.getClass().getName(), script, path, secure, copiedParams,
                    hasParams, pd.digest(), exactScriptType && pd.verifiable(), validator, validatorMethod);
        }

        private Object buildWriteEditState(String id, WriteRequest request) throws ReflectiveOperationException {
            Object state = shape.newEditState.newInstance();
            shape.setId.invoke(state, id);
            shape.setName.invoke(state, request.name());
            shape.setDescription.invoke(state, request.description());
            shape.setGuideWorkflow.invoke(state, (Object) null);
            shape.setDisabled.invoke(state, false);
            shape.setInit.invoke(state, buildValidationField(request.initialiserScript()));
            List<Object> fields = new ArrayList<>(request.fieldScripts().size());
            for (FieldScript fs : request.fieldScripts()) {
                Object field = shape.newFieldState.newInstance();
                shape.fieldSetId.invoke(field, fs.fieldId());
                shape.fieldSetHidden.invoke(field, false);
                shape.fieldSetRequired.invoke(field, false);
                shape.fieldSetReadonly.invoke(field, false);
                shape.fieldSetWhen.invoke(field, new ArrayList<>());
                shape.fieldSetExcept.invoke(field, new ArrayList<>());
                shape.setValidator.invoke(field, "server");
                shape.setValidatorMethod.invoke(field, (Object) null);
                shape.setValidatorScript.invoke(field, buildInlineScript(fs.script()));
                fields.add(field);
            }
            shape.setFields.invoke(state, fields);
            return state;
        }

        private Object buildRawEditState(RawConfig raw) throws ReflectiveOperationException {
            Object state = shape.newEditState.newInstance();
            shape.setId.invoke(state, raw.id);
            shape.setName.invoke(state, raw.name);
            shape.setDescription.invoke(state, raw.description);
            shape.setGuideWorkflow.invoke(state, raw.guideWorkflow);
            shape.setDisabled.invoke(state, raw.disabled);
            shape.setInit.invoke(state, buildRawValidationField(raw.init));
            List<Object> fields = new ArrayList<>(raw.fields.size());
            for (RawField rf : raw.fields) {
                Object field = shape.newFieldState.newInstance();
                shape.fieldSetId.invoke(field, rf.id);
                shape.fieldSetHidden.invoke(field, rf.hidden);
                shape.fieldSetRequired.invoke(field, rf.required);
                shape.fieldSetReadonly.invoke(field, rf.readOnly);
                shape.fieldSetWhen.invoke(field, new ArrayList<>(rf.when));
                shape.fieldSetExcept.invoke(field, new ArrayList<>(rf.except));
                applyRawHandler(field, rf.handler);
                fields.add(field);
            }
            shape.setFields.invoke(state, fields);
            return state;
        }

        private Object buildValidationField(String inlineScript) throws ReflectiveOperationException {
            Object field = shape.newValidationField.newInstance();
            shape.setValidator.invoke(field, "server");
            shape.setValidatorMethod.invoke(field, (Object) null);
            shape.setValidatorScript.invoke(field, buildInlineScript(inlineScript));
            return field;
        }

        private Object buildRawValidationField(RawHandler handler) throws ReflectiveOperationException {
            if (!handler.present) return null;
            Object field = shape.newValidationField.newInstance();
            applyRawHandler(field, handler);
            return field;
        }

        private void applyRawHandler(Object target, RawHandler handler) throws ReflectiveOperationException {
            shape.setValidator.invoke(target, handler.validator);
            shape.setValidatorMethod.invoke(target, handler.validatorMethod);
            if (handler.hasScript) {
                Object sc = shape.newScriptConfig.newInstance();
                shape.scriptSetScript.invoke(sc, handler.script);
                shape.scriptSetPath.invoke(sc, handler.scriptPath);
                shape.scriptSetSecure.invoke(sc, handler.secure);
                shape.scriptSetParameters.invoke(sc, copyRawParameters(handler.parameters));
                shape.setValidatorScript.invoke(target, sc);
            } else {
                shape.setValidatorScript.invoke(target, (Object) null);
            }
        }

        private Object buildInlineScript(String script) throws ReflectiveOperationException {
            Object sc = shape.newScriptConfig.newInstance();
            shape.scriptSetScript.invoke(sc, script);
            shape.scriptSetPath.invoke(sc, (Object) null);
            shape.scriptSetSecure.invoke(sc, false);
            shape.scriptSetParameters.invoke(sc, Map.of());
            return sc;
        }

        private void addProjectMapping(String behaviourId, ProjectPair pair) throws ReflectiveOperationException {
            addProjectMapping(behaviourId, pair, () -> { });
        }

        /** {@code onStarted} runs only once the ScriptRunner write was actually entered (see {@link #invokeStep}). */
        private void addProjectMapping(String behaviourId, ProjectPair pair, Runnable onStarted)
                throws ReflectiveOperationException {
            Object req = shape.newAddMappingRequest.newInstance();
            shape.reqSetType.invoke(req, shape.mappingTypeProject);
            shape.reqSetBehaviourId.invoke(req, behaviourId);
            shape.reqSetProjectIds.invoke(req, List.of(pair.projectLong()));
            shape.reqSetIssueTypeIds.invoke(req, List.of(pair.issueTypeLong()));
            invokeStep(onStarted, shape.addMapping, mappingService, req);
        }

        private void deleteProjectMapping(String behaviourId, ProjectPair pair) throws ReflectiveOperationException {
            deleteProjectMapping(behaviourId, pair, () -> { });
        }

        private void deleteProjectMapping(String behaviourId, ProjectPair pair, Runnable onStarted)
                throws ReflectiveOperationException {
            Long projectId = pair.projectLong();
            Long issueTypeId = pair.issueTypeLong();
            invokeStep(onStarted, shape.deleteProjectMapping, mappingService, projectId, issueTypeId, behaviourId);
        }

        private void ensureEnabled() {
            if (!isPluginEnabled()) {
                throw new SourceFailure(plugins.getPlugin(PLUGIN_KEY) == null
                        ? "ScriptRunner is not installed." : "ScriptRunner is disabled.");
            }
        }

        private boolean isPluginEnabled() {
            return plugins.getEnabledPlugin(PLUGIN_KEY) != null;
        }
    }

    /**
     * Invokes a ScriptRunner write; {@code onStarted} runs after a successful call or an
     * {@link InvocationTargetException} (the method was entered). {@link IllegalAccessException} and
     * {@link IllegalArgumentException} mean the method was never entered: the step is not started.
     */
    static void invokeStep(Runnable onStarted, Method method, Object target, Object... args)
            throws ReflectiveOperationException {
        try {
            method.invoke(target, args);
        } catch (InvocationTargetException entered) {
            onStarted.run();
            throw entered;
        }
        onStarted.run();
    }

    private static Set<ProjectPair> concreteProjectPairs(List<Mapping> mappings) {
        Set<ProjectPair> pairs = new LinkedHashSet<>();
        for (Mapping mapping : mappings) {
            if (mapping.kind() != MappingKind.PROJECT || mapping.wildcard()) {
                throw new SourceFailure("Unsupported Behaviour mapping cannot be modified safely.");
            }
            pairs.add(new ProjectPair(mapping.scopeId(), mapping.typeId()));
        }
        return pairs;
    }

    private static Configuration findById(Inventory inventory, String id) {
        for (Configuration cfg : inventory.configurations()) {
            if (id.equals(cfg.id())) return cfg;
        }
        return null;
    }

    private static boolean matchesWriteRequest(Configuration actual, String id, WriteRequest req) {
        if (!sameConfiguration(actual, id, req)) return false;
        Set<Mapping> expectedMappings = new LinkedHashSet<>();
        for (ProjectPair pair : req.mappings()) expectedMappings.add(pair.toMapping());
        return expectedMappings.equals(new LinkedHashSet<>(actual.mappings()));
    }

    /** Everything the write request defines except bindings. */
    private static boolean sameConfiguration(Configuration actual, String id, WriteRequest req) {
        if (!id.equals(actual.id()) || !req.name().equals(actual.name()) || actual.disabled()) return false;
        if (!nullToEmpty(req.description()).equals(nullToEmpty(actual.description()))) return false;
        if (!nullToEmpty(actual.guideWorkflow()).isEmpty()) return false;
        if (!new Script(ScriptKind.INLINE, req.initialiserScript(), false, null).equals(actual.initialiser())) {
            return false;
        }
        if (actual.fields().size() != req.fieldScripts().size()) return false;
        for (int i = 0; i < req.fieldScripts().size(); i++) {
            Field f = actual.fields().get(i);
            FieldScript expected = req.fieldScripts().get(i);
            if (!expected.fieldId().equals(f.id()) || f.hidden() || f.required() || f.readOnly()
                    || !f.when().isEmpty() || !f.except().isEmpty()
                    || !new Script(ScriptKind.INLINE, expected.script(), false, null).equals(f.script())) {
                return false;
            }
        }
        return true;
    }

    private static String mappingsText(List<Mapping> mappings) {
        if (mappings.isEmpty()) return "none";
        List<String> parts = new ArrayList<>();
        for (Mapping mapping : mappings) parts.add(mapping.scopeId() + ":" + mapping.typeId());
        return String.join(", ", parts);
    }

    private static boolean matchesRaw(Configuration actual, RawConfig expected) {
        return sameConfiguration(actual, expected)
                && new LinkedHashSet<>(expected.mappings).equals(new LinkedHashSet<>(actual.mappings()));
    }

    /** Everything captured for the Behaviour except bindings. */
    private static boolean sameConfiguration(Configuration actual, RawConfig expected) {
        if (!expected.id.equals(actual.id()) || !expected.name.equals(actual.name())
                || !Objects.equals(expected.description, actual.description())
                || !Objects.equals(expected.guideWorkflow, actual.guideWorkflow())
                || expected.disabled != actual.disabled()) {
            return false;
        }
        if (!rawScript(expected.init).equals(actual.initialiser())) return false;
        if (actual.fields().size() != expected.fields.size()) return false;
        for (int i = 0; i < expected.fields.size(); i++) {
            Field af = actual.fields().get(i);
            RawField ef = expected.fields.get(i);
            if (!ef.id.equals(af.id()) || ef.hidden != af.hidden() || ef.required != af.required()
                    || ef.readOnly != af.readOnly() || ef.when.size() != af.when().size()
                    || ef.except.size() != af.except().size() || !rawScript(ef.handler).equals(af.script())) {
                return false;
            }
        }
        return true;
    }

    private static Script rawScript(RawHandler handler) {
        if (!handler.present) return Script.NONE;
        if (!(blank(handler.validator) || "server".equals(handler.validator)) || !blank(handler.validatorMethod)) {
            String digest = handler.verifiable
                    ? digestUnknownScript(handler.scriptClass, handler.validator, handler.validatorMethod,
                            handler.hasScript, handler.secure, handler.script, handler.scriptPath, handler.parametersDigest)
                    : null;
            return new Script(ScriptKind.UNKNOWN, null, handler.hasParameters, handler.parametersDigest,
                    digest, handler.verifiable);
        }
        if (!handler.hasScript) return Script.NONE;
        if (handler.secure) {
            String digest = handler.verifiable
                    ? digestUnknownScript(handler.scriptClass, handler.validator, handler.validatorMethod,
                            true, true, handler.script, handler.scriptPath, handler.parametersDigest)
                    : null;
            return new Script(ScriptKind.UNKNOWN, null, handler.hasParameters, handler.parametersDigest,
                    digest, handler.verifiable);
        }
        if (!blank(handler.script) && blank(handler.scriptPath)) {
            return new Script(ScriptKind.INLINE, handler.script, handler.hasParameters, handler.parametersDigest,
                    null, handler.verifiable);
        }
        if (blank(handler.script) && !blank(handler.scriptPath)) {
            return new Script(ScriptKind.FILE, handler.scriptPath, handler.hasParameters, handler.parametersDigest,
                    null, handler.verifiable);
        }
        String digest = handler.verifiable
                ? digestUnknownScript(handler.scriptClass, handler.validator, handler.validatorMethod,
                        true, false, handler.script, handler.scriptPath, handler.parametersDigest)
                : null;
        return new Script(ScriptKind.UNKNOWN, null, handler.hasParameters, handler.parametersDigest,
                digest, handler.verifiable);
    }

    private static Map<String, Object> copyRawParameters(Map<?, ?> params) {
        if (params == null) return null;
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : params.entrySet()) {
            String key = entry.getKey() == null ? null : String.valueOf(entry.getKey());
            copy.put(key, entry.getValue());
        }
        return copy;
    }

    private record DigestResult(String digest, boolean verifiable) {
        private static final DigestResult UNVERIFIABLE = new DigestResult(null, false);
    }

    private static DigestResult digestCanonical(Object value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (!feedCanonical(md, value, new IdentityHashMap<>(), 0)) {
                return DigestResult.UNVERIFIABLE;
            }
            return new DigestResult(hexOf(md.digest()), true);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static DigestResult digestConditionValue(String className, Object rawValue) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) 'C');
            feedUtf8(md, className);
            if (!feedCanonical(md, rawValue, new IdentityHashMap<>(), 0)) {
                return DigestResult.UNVERIFIABLE;
            }
            return new DigestResult(hexOf(md.digest()), true);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String digestUnknownScript(
            String configClass, String legacy, String method,
            boolean hasScript, boolean secure, String inline, String file, String paramsDigest) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) 'U');
            feedNullableUtf8(md, configClass);
            feedNullableUtf8(md, legacy);
            feedNullableUtf8(md, method);
            md.update((byte) (hasScript ? 1 : 0));
            md.update((byte) (secure ? 1 : 0));
            feedNullableUtf8(md, inline);
            feedNullableUtf8(md, file);
            feedNullableUtf8(md, paramsDigest);
            return hexOf(md.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static boolean feedCanonical(MessageDigest md, Object value, IdentityHashMap<Object, Boolean> seen, int depth) {
        if (value == null) {
            md.update((byte) 'N');
            return true;
        }
        if (depth > 16 || seen.containsKey(value)) {
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            seen.put(value, Boolean.TRUE);
            try {
                md.update((byte) 'M');
                List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
                entries.sort(Comparator.comparing(e -> e.getKey() == null ? "" : String.valueOf(e.getKey())));
                feedInt(md, entries.size());
                for (Map.Entry<?, ?> entry : entries) {
                    if (!feedCanonical(md, entry.getKey(), seen, depth + 1)
                            || !feedCanonical(md, entry.getValue(), seen, depth + 1)) {
                        return false;
                    }
                }
                return true;
            } finally {
                seen.remove(value);
            }
        }
        if (value instanceof Set<?> set) {
            seen.put(value, Boolean.TRUE);
            try {
                md.update((byte) 'S');
                List<String> elementHashes = new ArrayList<>(set.size());
                for (Object elem : set) {
                    MessageDigest sub = MessageDigest.getInstance("SHA-256");
                    if (!feedCanonical(sub, elem, seen, depth + 1)) {
                        return false;
                    }
                    elementHashes.add(hexOf(sub.digest()));
                }
                elementHashes.sort(String::compareTo);
                feedInt(md, elementHashes.size());
                for (String h : elementHashes) feedUtf8(md, h);
                return true;
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 unavailable", impossible);
            } finally {
                seen.remove(value);
            }
        }
        if (value instanceof Collection<?> col) {
            seen.put(value, Boolean.TRUE);
            try {
                md.update((byte) 'L');
                feedInt(md, col.size());
                for (Object elem : col) {
                    if (!feedCanonical(md, elem, seen, depth + 1)) {
                        return false;
                    }
                }
                return true;
            } finally {
                seen.remove(value);
            }
        }
        if (value.getClass().isArray()) {
            seen.put(value, Boolean.TRUE);
            try {
                md.update((byte) 'A');
                int len = Array.getLength(value);
                feedInt(md, len);
                for (int i = 0; i < len; i++) {
                    if (!feedCanonical(md, Array.get(value, i), seen, depth + 1)) {
                        return false;
                    }
                }
                return true;
            } finally {
                seen.remove(value);
            }
        }
        String canonical = canonicalText(value);
        if (canonical == null) {
            return false;
        }
        md.update((byte) 'V');
        feedUtf8(md, value.getClass().getName());
        feedUtf8(md, canonical);
        return true;
    }

    /**
     * Explicit canonical text of the JDK value types whose state is fully defined by their text form; any other
     * type is opaque (its toString() is not evidence of its state) and yields null.
     */
    private static String canonicalText(Object value) {
        if (value instanceof String || value instanceof StringBuilder || value instanceof StringBuffer
                || value instanceof Boolean || value instanceof Character
                || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long) {
            return value.toString();
        }
        // BigInteger/BigDecimal are not final: a subclass may override toString(), so only the exact classes count.
        if (value.getClass() == BigInteger.class || value.getClass() == BigDecimal.class) {
            return value.toString();
        }
        if (value instanceof Float || value instanceof Double) {
            return value.toString();
        }
        if (value instanceof Enum<?> constant) {
            return constant.name();
        }
        if (value instanceof UUID) {
            return value.toString();
        }
        return null;
    }

    private static void feedNullableUtf8(MessageDigest md, String text) {
        if (text == null) {
            md.update((byte) 0);
        } else {
            md.update((byte) 1);
            feedUtf8(md, text);
        }
    }

    private static void feedInt(MessageDigest md, int n) {
        md.update((byte) (n >>> 24));
        md.update((byte) (n >>> 16));
        md.update((byte) (n >>> 8));
        md.update((byte) n);
    }

    private static void feedUtf8(MessageDigest md, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        feedInt(md, bytes.length);
        md.update(bytes);
    }

    private static String hexOf(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    private record RawHandler(boolean present, boolean hasScript, String scriptClass, String script, String scriptPath,
                              boolean secure, Map<String, Object> parameters, boolean hasParameters,
                              String parametersDigest, boolean verifiable, String validator, String validatorMethod) {
        private static final RawHandler ABSENT = new RawHandler(
                false, false, null, null, null, false, null, false, null, true, null, null);
    }

    private record RawField(String id, boolean hidden, boolean required, boolean readOnly,
                            List<Object> when, List<Object> except, RawHandler handler) { }

    private record RawConfig(String id, String name, String description, String guideWorkflow, boolean disabled,
                             RawHandler init, List<RawField> fields, List<Mapping> mappings) { }

    /** Binds all read and write accessors upfront, even on an empty Behaviour catalog. */
    private static final class WriteShape {
        private final Shape read;
        private final Object mappingTypeProject;
        private final Constructor<?> newEditState, newValidationField, newFieldState, newScriptConfig, newAddMappingRequest;
        private final Method createConfig, setConfig, deleteConfig;
        private final Method addMapping, deleteProjectMapping, deleteMappingsByBehaviourId;
        private final Method reqSetType, reqSetBehaviourId, reqSetProjectIds, reqSetIssueTypeIds;
        private final Method setId, setName, setDescription, setGuideWorkflow, setDisabled, setInit, setFields;
        private final Method setValidatorScript, setValidator, setValidatorMethod;
        private final Method fieldSetId, fieldSetHidden, fieldSetRequired, fieldSetReadonly, fieldSetWhen, fieldSetExcept;
        private final Method scriptSetScript, scriptSetPath, scriptSetParameters, scriptSetSecure;

        private WriteShape(Plugin plugin) throws ClassNotFoundException, NoSuchMethodException {
            this.read = new Shape(plugin);
            Class<?> addRequestType = load(plugin, BEHAVIOURS + "AddMappingRequest");
            Class<?> mappingType = load(plugin, BEHAVIOURS + "BehaviourMappingType");
            if (!mappingType.isEnum()) throw new NoSuchMethodException();
            Object projectEnum = null;
            for (Object constant : mappingType.getEnumConstants()) {
                if ("PROJECT".equals(((Enum<?>) constant).name())) {
                    projectEnum = constant;
                    break;
                }
            }
            if (projectEnum == null) throw new NoSuchMethodException();
            this.mappingTypeProject = projectEnum;

            this.newEditState = noArgCtor(read.configType);
            this.newValidationField = noArgCtor(read.validatorType);
            this.newFieldState = noArgCtor(read.fieldType);
            this.newScriptConfig = noArgCtor(read.scriptType);
            this.newAddMappingRequest = noArgCtor(addRequestType);

            this.createConfig = instanceMethod(read.manager, "createConfig", String.class, String.class, String.class);
            this.setConfig = instanceMethod(read.manager, "setConfig", void.class, read.configType);
            this.deleteConfig = instanceMethod(read.manager, "deleteConfig", void.class, String.class);

            this.addMapping = instanceMethod(read.mappingService, "addMapping", void.class, addRequestType);
            this.deleteProjectMapping = instanceMethod(read.mappingService, "deleteProjectMapping",
                    void.class, Long.class, Long.class, String.class);
            this.deleteMappingsByBehaviourId = instanceMethod(read.mappingService, "deleteMappingsByBehaviourId",
                    void.class, String.class);

            this.reqSetType = instanceMethod(addRequestType, "setType", void.class, mappingType);
            this.reqSetBehaviourId = instanceMethod(addRequestType, "setBehaviourId", void.class, String.class);
            this.reqSetProjectIds = instanceMethod(addRequestType, "setProjectIds", void.class, List.class);
            this.reqSetIssueTypeIds = instanceMethod(addRequestType, "setIssueTypeIds", void.class, List.class);

            this.setId = instanceMethod(read.configType, "setId", void.class, String.class);
            this.setName = instanceMethod(read.configType, "setName", void.class, String.class);
            this.setDescription = instanceMethod(read.configType, "setDescription", void.class, String.class);
            this.setGuideWorkflow = instanceMethod(read.configType, "setGuideWorkflow", void.class, String.class);
            this.setDisabled = instanceMethod(read.configType, "setDisabled", void.class, boolean.class);
            this.setInit = instanceMethod(read.configType, "setInit", void.class, read.validatorType);
            this.setFields = instanceMethod(read.configType, "setFields", void.class, List.class);

            this.setValidatorScript = instanceMethod(read.validatorType, "setValidatorScript", void.class, read.scriptType);
            this.setValidator = instanceMethod(read.validatorType, "setValidator", void.class, String.class);
            this.setValidatorMethod = instanceMethod(read.validatorType, "setValidatorMethod", void.class, String.class);

            this.fieldSetId = instanceMethod(read.fieldType, "setId", void.class, String.class);
            this.fieldSetHidden = instanceMethod(read.fieldType, "setHidden", void.class, boolean.class);
            this.fieldSetRequired = instanceMethod(read.fieldType, "setRequired", void.class, boolean.class);
            this.fieldSetReadonly = instanceMethod(read.fieldType, "setReadonly", void.class, boolean.class);
            this.fieldSetWhen = instanceMethod(read.fieldType, "setWhen", void.class, List.class);
            this.fieldSetExcept = instanceMethod(read.fieldType, "setExcept", void.class, List.class);

            this.scriptSetScript = instanceMethod(read.abstractScript, "setScript", void.class, String.class);
            this.scriptSetPath = instanceMethod(read.abstractScript, "setScriptPath", void.class, String.class);
            this.scriptSetParameters = instanceMethod(read.abstractScript, "setParameters", void.class, Map.class);
            this.scriptSetSecure = instanceMethod(read.abstractScript, "setSecure", void.class, boolean.class);
        }
    }

    static Constructor<?> noArgCtor(Class<?> type) throws NoSuchMethodException {
        Constructor<?> ctor = type.getConstructor();
        if (!Modifier.isPublic(ctor.getModifiers()) || Modifier.isAbstract(type.getModifiers())) {
            throw new NoSuchMethodException();
        }
        return ctor;
    }

    static Method instanceMethod(Class<?> owner, String name, Class<?> result, Class<?>... params)
            throws NoSuchMethodException {
        Method method = owner.getMethod(name, params);
        if (Modifier.isStatic(method.getModifiers())) throw new NoSuchMethodException();
        // A public method inherited from a non-public type cannot be invoked from here: incompatible structure.
        if (!Modifier.isPublic(method.getDeclaringClass().getModifiers())) throw new NoSuchMethodException();
        if (result == void.class) {
            if (method.getReturnType() != void.class) throw new NoSuchMethodException();
        } else {
            requireSubtype(result, method.getReturnType());
        }
        return method;
    }

    private static void validatePositiveDecimal(String value, String fieldName) {
        if (value == null || !POSITIVE_DECIMAL.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": must be a positive decimal ID.");
        }
        try {
            if (Long.parseLong(value) <= 0) {
                throw new IllegalArgumentException("Invalid " + fieldName + ": must be a positive decimal ID.");
            }
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": ID is out of range.");
        }
    }

    static Class<?> load(Plugin plugin, String name) throws ClassNotFoundException {
        return plugin.loadClass(name, BehaviourSource.class);
    }

    static Method getter(Class<?> owner, String name, Class<?> result, Class<?>... elements)
            throws NoSuchMethodException {
        Method method = owner.getMethod(name);
        if (Modifier.isStatic(method.getModifiers())) throw new NoSuchMethodException();
        requireSubtype(result, method.getReturnType());
        if (elements.length > 0) {
            if (!(method.getGenericReturnType() instanceof ParameterizedType type)) throw new NoSuchMethodException();
            Type[] actual = type.getActualTypeArguments();
            if (actual.length != elements.length) throw new NoSuchMethodException();
            for (int i = 0; i < actual.length; i++) {
                Type element = actual[i] instanceof WildcardType wildcard ? wildcard.getUpperBounds()[0] : actual[i];
                if (!(element instanceof Class<?> elementType)) throw new NoSuchMethodException();
                requireSubtype(elements[i], elementType);
            }
        }
        return method;
    }

    static void requireSubtype(Class<?> expected, Class<?> actual) throws NoSuchMethodException {
        if (!expected.isAssignableFrom(actual)) throw new NoSuchMethodException();
    }

    private static Object instance(Class<?> type, Object value) {
        if (!type.isInstance(value)) throw malformed();
        return value;
    }

    private static Object required(Object value) {
        if (value == null) throw malformed();
        return value;
    }

    private static String identifier(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw malformed();
        return text;
    }

    private static String mappingId(Object value) {
        if (!(value instanceof Long id)) throw malformed();
        if (id == -1) return WILDCARD;
        if (id <= 0) throw malformed();
        return id.toString();
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static SourceFailure malformed() {
        return new SourceFailure("ScriptRunner returned malformed Behaviour data.");
    }

    private static final class MidWriteFailure extends RuntimeException {
        private MidWriteFailure(String message) { super(message); }
    }

    /**
     * Inline-script write session for {@code configure_behaviour_script}. Never calls {@code createConfig}, never
     * mutates cached ScriptRunner objects, copies all getter/setter properties dynamically, and never retries or
     * compensates after a failure.
     */
    final class ScriptWriteSession {
        private final PluginAccessor plugins;
        private final String version;
        private final boolean verifiedFormat;
        private final ScriptWriteShape shape;
        private final Object manager;
        private final Object mappingService;

        private ScriptWriteSession(PluginAccessor plugins, String version, boolean verifiedFormat,
                                   ScriptWriteShape shape, Object manager, Object mappingService) {
            this.plugins = plugins;
            this.version = version;
            this.verifiedFormat = verifiedFormat;
            this.shape = shape;
            this.manager = manager;
            this.mappingService = mappingService;
        }

        String version() { return version; }

        boolean verifiedFormat() { return verifiedFormat; }

        ListenerSyntax.Problem checkSyntax(String code) {
            return shape.syntax.check(code);
        }

        FullInventory readAll() {
            ensureEnabled();
            try {
                Map<?, ?> configs = (Map<?, ?>) required(shape.read.getConfigs.invoke(manager));
                Object mappings = required(shape.read.getMappings.invoke(mappingService));
                List<FullConfig> full = shape.inspectAll(configs, mappings);
                return new FullInventory(version, verifiedFormat, full,
                        shape.configCopier.copyable, shape.validatorCopier.copyable,
                        shape.fieldCopier.copyable, shape.scriptCopier.copyable);
            } catch (SourceFailure safe) {
                throw safe;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                throw new SourceFailure("ScriptRunner Behaviour data could not be read.");
            }
        }

        FullConfig readById(String id) {
            return readAll().findById(id);
        }

        PendingConfig prepareCreate(String name, boolean disabled, String initialiser, List<FieldScript> fieldScripts) {
            try {
                Object state = shape.newEditState.newInstance();
                String id = (String) shape.read.configId.invoke(state);
                if (blank(id)) throw malformed();
                shape.setName.invoke(state, name);
                shape.setDisabled.invoke(state, disabled);
                if (initialiser != null) {
                    shape.setInit.invoke(state, buildNewValidationField(initialiser));
                } else {
                    shape.setInit.invoke(state, (Object) null);
                }
                List<Object> fields = new ArrayList<>(fieldScripts.size());
                for (FieldScript fs : fieldScripts) {
                    fields.add(buildNewFieldState(fs));
                }
                shape.setFields.invoke(state, fields);
                FullConfig prepared = shape.inspectSingle(state, List.of());
                return new PendingConfig(id, prepared, state);
            } catch (SourceFailure safe) {
                throw safe;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                throw new SourceFailure("ScriptRunner Behaviour state could not be prepared.");
            }
        }

        PendingConfig prepareUpdate(FullConfig current, boolean disabled, boolean initChanged, String newInitCode,
                                    Map<String, String> updatedFieldScripts, List<FieldScript> addedFieldScripts) {
            try {
                if (!shape.configCopier.copyable || !current.configExactClass()) {
                    throw new SourceFailure("ScriptRunner BehaviourEditState cannot be copied safely.");
                }
                Object state = shape.newEditState.newInstance();
                shape.configCopier.copy(current.rawConfig(), state);
                shape.setDisabled.invoke(state, disabled);
                if (!initChanged) {
                    shape.setInit.invoke(state, current.rawInit());
                } else if (current.rawInit() == null) {
                    shape.setInit.invoke(state, buildNewValidationField(newInitCode));
                } else {
                    if (!shape.validatorCopier.copyable || !current.initMeta().exactClass()) {
                        throw new SourceFailure("ScriptRunner initialiser handler cannot be copied safely.");
                    }
                    Object nextInit = shape.newValidationField.newInstance();
                    shape.validatorCopier.copy(current.rawInit(), nextInit);
                    replaceScriptOnHandler(current.rawInit(), nextInit, newInitCode);
                    shape.setInit.invoke(state, nextInit);
                }
                List<Object> nextFields = new ArrayList<>(current.fields().size() + addedFieldScripts.size());
                for (FieldDetail fd : current.fields()) {
                    String replacement = updatedFieldScripts.get(fd.field().id());
                    if (replacement == null) {
                        nextFields.add(fd.rawField());
                    } else {
                        if (!shape.fieldCopier.copyable || !fd.meta().exactClass()) {
                            throw new SourceFailure("ScriptRunner field handler cannot be copied safely.");
                        }
                        Object nextField = shape.newFieldState.newInstance();
                        shape.fieldCopier.copy(fd.rawField(), nextField);
                        replaceScriptOnHandler(fd.rawField(), nextField, replacement);
                        nextFields.add(nextField);
                    }
                }
                for (FieldScript added : addedFieldScripts) {
                    nextFields.add(buildNewFieldState(added));
                }
                shape.setFields.invoke(state, nextFields);
                FullConfig prepared = shape.inspectSingle(state, current.config().mappings());
                return new PendingConfig(current.config().id(), prepared, state);
            } catch (SourceFailure safe) {
                throw safe;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                throw new SourceFailure("ScriptRunner Behaviour state could not be prepared.");
            }
        }

        private void replaceScriptOnHandler(Object sourceHandler, Object targetHandler, String newCode)
                throws ReflectiveOperationException {
            Object oldSc = shape.read.validatorScript.invoke(sourceHandler);
            Object nextSc;
            if (oldSc == null) {
                nextSc = buildNewInlineScript(newCode);
                String oldValidator = (String) shape.read.validator.invoke(sourceHandler);
                if (blank(oldValidator)) {
                    shape.setValidator.invoke(targetHandler, "server");
                }
            } else {
                if (!shape.scriptCopier.copyable || oldSc.getClass() != shape.read.scriptType) {
                    throw new SourceFailure("ScriptRunner ScriptConfiguration cannot be copied safely.");
                }
                nextSc = shape.newScriptConfig.newInstance();
                shape.scriptCopier.copy(oldSc, nextSc);
                shape.scriptSetScript.invoke(nextSc, newCode);
            }
            shape.setValidatorScript.invoke(targetHandler, nextSc);
        }

        private Object buildNewValidationField(String inlineScript) throws ReflectiveOperationException {
            Object field = shape.newValidationField.newInstance();
            shape.setValidator.invoke(field, "server");
            shape.setValidatorMethod.invoke(field, (Object) null);
            shape.setValidatorScript.invoke(field, buildNewInlineScript(inlineScript));
            return field;
        }

        private Object buildNewFieldState(FieldScript fs) throws ReflectiveOperationException {
            Object field = shape.newFieldState.newInstance();
            shape.fieldSetId.invoke(field, fs.fieldId());
            shape.fieldSetHidden.invoke(field, false);
            shape.fieldSetRequired.invoke(field, false);
            shape.fieldSetReadonly.invoke(field, false);
            shape.fieldSetWhen.invoke(field, new ArrayList<>());
            shape.fieldSetExcept.invoke(field, new ArrayList<>());
            shape.setValidator.invoke(field, "server");
            shape.setValidatorMethod.invoke(field, (Object) null);
            shape.setValidatorScript.invoke(field, buildNewInlineScript(fs.script()));
            return field;
        }

        private Object buildNewInlineScript(String code) throws ReflectiveOperationException {
            Object sc = shape.newScriptConfig.newInstance();
            shape.scriptSetScript.invoke(sc, code);
            shape.scriptSetPath.invoke(sc, (Object) null);
            shape.scriptSetSecure.invoke(sc, false);
            shape.scriptSetParameters.invoke(sc, Map.of());
            return sc;
        }

        /** One {@code addMapping} call for one project with all missing issue type IDs. */
        boolean addProjectMappings(String behaviourId, long projectId, List<Long> issueTypeIds) {
            try {
                Object req = shape.newAddMappingRequest.newInstance();
                shape.reqSetType.invoke(req, shape.mappingTypeProject);
                shape.reqSetBehaviourId.invoke(req, behaviourId);
                shape.reqSetProjectIds.invoke(req, List.of(projectId));
                shape.reqSetIssueTypeIds.invoke(req, new ArrayList<>(issueTypeIds));
                shape.addMapping.invoke(mappingService, req);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                return false;
            }
        }

        private void ensureEnabled() {
            if (plugins.getEnabledPlugin(PLUGIN_KEY) == null) {
                throw new SourceFailure(plugins.getPlugin(PLUGIN_KEY) == null
                        ? "ScriptRunner is not installed." : "ScriptRunner is disabled.");
            }
        }

        final class PendingConfig {
            private final String behaviourId;
            private final FullConfig prepared;
            private final Object rawState;

            private PendingConfig(String behaviourId, FullConfig prepared, Object rawState) {
                this.behaviourId = behaviourId;
                this.prepared = prepared;
                this.rawState = rawState;
            }

            String behaviourId() { return behaviourId; }

            FullConfig prepared() { return prepared; }

            /** {@code false} if SR threw; that does not prove nothing was saved. */
            boolean save() {
                try {
                    shape.setConfig.invoke(manager, rawState);
                    return true;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                    return false;
                }
            }
        }
    }

    private static final class PropertyPair {
        final String name;
        final Method getter;
        final Method setter;

        private PropertyPair(String name, Method getter, Method setter) {
            this.name = name;
            this.getter = getter;
            this.setter = setter;
        }
    }

    /**
     * Copies every public getter/setter property dynamically. A public 1-arg setter without a compatible public 0-arg
     * getter makes {@code copyable = false} so Control refuses to copy rather than silently dropping unknown state.
     */
    private static final class PropertyCopier {
        final boolean copyable;
        private final List<PropertyPair> pairs;

        private PropertyCopier(Class<?> type) {
            List<PropertyPair> found = new ArrayList<>();
            boolean ok = true;
            for (Method method : type.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.isSynthetic()
                        || method.getDeclaringClass() == Object.class) {
                    continue;
                }
                String name = method.getName();
                if (!name.startsWith("set") || name.length() <= 3 || !Character.isUpperCase(name.charAt(3))
                        || method.getParameterCount() != 1) {
                    continue;
                }
                Class<?> paramType = method.getParameterTypes()[0];
                if ("setMetaClass".equals(name) && "groovy.lang.MetaClass".equals(paramType.getName())) {
                    continue;
                }
                String prop = name.substring(3);
                Method getter = findCompatibleGetter(type, prop, paramType);
                if (getter == null) {
                    ok = false;
                } else {
                    found.add(new PropertyPair(prop, getter, method));
                }
            }
            found.sort(Comparator.comparing(p -> p.name));
            this.copyable = ok;
            this.pairs = List.copyOf(found);
        }

        private static Method findCompatibleGetter(Class<?> type, String prop, Class<?> paramType) {
            Method get = findNoArgPublicMethod(type, "get" + prop);
            if (get != null && isCompatible(paramType, get.getReturnType())) return get;
            if (paramType == boolean.class || paramType == Boolean.class) {
                Method is = findNoArgPublicMethod(type, "is" + prop);
                if (is != null && isCompatible(paramType, is.getReturnType())) return is;
            }
            return null;
        }

        private static Method findNoArgPublicMethod(Class<?> type, String name) {
            try {
                Method m = type.getMethod(name);
                if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() == void.class) return null;
                return m;
            } catch (NoSuchMethodException missing) {
                return null;
            }
        }

        private static boolean isCompatible(Class<?> paramType, Class<?> returnType) {
            if (paramType.isAssignableFrom(returnType)) return true;
            return boxed(paramType) == boxed(returnType);
        }

        private static Class<?> boxed(Class<?> type) {
            if (type == boolean.class) return Boolean.class;
            if (type == int.class) return Integer.class;
            if (type == long.class) return Long.class;
            if (type == double.class) return Double.class;
            if (type == float.class) return Float.class;
            if (type == short.class) return Short.class;
            if (type == byte.class) return Byte.class;
            if (type == char.class) return Character.class;
            return type;
        }

        void copy(Object src, Object dst) throws ReflectiveOperationException {
            for (PropertyPair pair : pairs) {
                Object val = pair.getter.invoke(src);
                Class<?> paramType = pair.setter.getParameterTypes()[0];
                if (val instanceof List<?> list) {
                    List<Object> copied = new ArrayList<>(list);
                    if (paramType.isInstance(copied)) val = copied;
                } else if (val instanceof Map<?, ?> map) {
                    Map<Object, Object> copied = new LinkedHashMap<>(map);
                    if (paramType.isInstance(copied)) val = copied;
                } else if (val instanceof Set<?> set) {
                    Set<Object> copied = new LinkedHashSet<>(set);
                    if (paramType.isInstance(copied)) val = copied;
                }
                pair.setter.invoke(dst, val);
            }
        }

        DigestResult digestExtra(Object obj, Set<String> knownProps) throws ReflectiveOperationException {
            Map<String, Object> extra = new TreeMap<>();
            for (PropertyPair pair : pairs) {
                if (!knownProps.contains(pair.name)) {
                    extra.put(pair.name, pair.getter.invoke(obj));
                }
            }
            if (extra.isEmpty()) return new DigestResult("", true);
            return digestCanonical(extra);
        }
    }

    private static final class ScriptWriteShape {
        private static final Set<String> KNOWN_CONFIG_PROPS = Set.of(
                "Id", "Name", "Description", "GuideWorkflow", "Disabled", "Init", "Fields");
        private static final Set<String> KNOWN_VALIDATOR_PROPS = Set.of(
                "Uuid", "Validator", "ValidatorMethod", "ValidatorScript");
        private static final Set<String> KNOWN_FIELD_PROPS = Set.of(
                "Id", "Name", "Readonly", "Hidden", "Required", "When", "Except",
                "Uuid", "Validator", "ValidatorMethod", "ValidatorScript");
        private static final Set<String> KNOWN_SCRIPT_PROPS = Set.of(
                "Script", "ScriptPath", "Secure", "Parameters");

        private final Shape read;
        private final Object mappingTypeProject;
        private final Constructor<?> newEditState, newValidationField, newFieldState, newScriptConfig, newAddMappingRequest;
        private final Method setConfig, addMapping;
        private final Method reqSetType, reqSetBehaviourId, reqSetProjectIds, reqSetIssueTypeIds;
        private final Method setName, setDisabled, setInit, setFields;
        private final Method getUuid, fieldGetName;
        private final Method setValidatorScript, setValidator, setValidatorMethod;
        private final Method fieldSetId, fieldSetHidden, fieldSetRequired, fieldSetReadonly, fieldSetWhen, fieldSetExcept;
        private final Method scriptSetScript, scriptSetPath, scriptSetParameters, scriptSetSecure;
        private final PropertyCopier configCopier, validatorCopier, fieldCopier, scriptCopier;
        private final ListenerSyntax syntax;

        private ScriptWriteShape(Plugin plugin) throws ClassNotFoundException, NoSuchMethodException {
            this.read = new Shape(plugin);
            Class<?> addRequestType = load(plugin, BEHAVIOURS + "AddMappingRequest");
            Class<?> mappingType = load(plugin, BEHAVIOURS + "BehaviourMappingType");
            if (!mappingType.isEnum()) throw new NoSuchMethodException();
            Object projectEnum = null;
            for (Object constant : mappingType.getEnumConstants()) {
                if ("PROJECT".equals(((Enum<?>) constant).name())) {
                    projectEnum = constant;
                    break;
                }
            }
            if (projectEnum == null) throw new NoSuchMethodException();
            this.mappingTypeProject = projectEnum;

            this.newEditState = noArgCtor(read.configType);
            this.newValidationField = noArgCtor(read.validatorType);
            this.newFieldState = noArgCtor(read.fieldType);
            this.newScriptConfig = noArgCtor(read.scriptType);
            this.newAddMappingRequest = noArgCtor(addRequestType);

            this.setConfig = instanceMethod(read.manager, "setConfig", void.class, read.configType);
            this.addMapping = instanceMethod(read.mappingService, "addMapping", void.class, addRequestType);

            this.reqSetType = instanceMethod(addRequestType, "setType", void.class, mappingType);
            this.reqSetBehaviourId = instanceMethod(addRequestType, "setBehaviourId", void.class, String.class);
            this.reqSetProjectIds = instanceMethod(addRequestType, "setProjectIds", void.class, List.class);
            this.reqSetIssueTypeIds = instanceMethod(addRequestType, "setIssueTypeIds", void.class, List.class);

            this.setName = instanceMethod(read.configType, "setName", void.class, String.class);
            this.setDisabled = instanceMethod(read.configType, "setDisabled", void.class, boolean.class);
            this.setInit = instanceMethod(read.configType, "setInit", void.class, read.validatorType);
            this.setFields = instanceMethod(read.configType, "setFields", void.class, List.class);

            this.getUuid = getter(read.validatorType, "getUuid", String.class);
            this.fieldGetName = getter(read.fieldType, "getName", String.class);

            this.setValidatorScript = instanceMethod(read.validatorType, "setValidatorScript", void.class, read.scriptType);
            this.setValidator = instanceMethod(read.validatorType, "setValidator", void.class, String.class);
            this.setValidatorMethod = instanceMethod(read.validatorType, "setValidatorMethod", void.class, String.class);

            this.fieldSetId = instanceMethod(read.fieldType, "setId", void.class, String.class);
            this.fieldSetHidden = instanceMethod(read.fieldType, "setHidden", void.class, boolean.class);
            this.fieldSetRequired = instanceMethod(read.fieldType, "setRequired", void.class, boolean.class);
            this.fieldSetReadonly = instanceMethod(read.fieldType, "setReadonly", void.class, boolean.class);
            this.fieldSetWhen = instanceMethod(read.fieldType, "setWhen", void.class, List.class);
            this.fieldSetExcept = instanceMethod(read.fieldType, "setExcept", void.class, List.class);

            this.scriptSetScript = instanceMethod(read.abstractScript, "setScript", void.class, String.class);
            this.scriptSetPath = instanceMethod(read.abstractScript, "setScriptPath", void.class, String.class);
            this.scriptSetParameters = instanceMethod(read.abstractScript, "setParameters", void.class, Map.class);
            this.scriptSetSecure = instanceMethod(read.abstractScript, "setSecure", void.class, boolean.class);

            this.configCopier = new PropertyCopier(read.configType);
            this.validatorCopier = new PropertyCopier(read.validatorType);
            this.fieldCopier = new PropertyCopier(read.fieldType);
            this.scriptCopier = new PropertyCopier(read.scriptType);
            this.syntax = new ListenerSyntax(load(plugin, "org.codehaus.groovy.control.SourceUnit"));
        }

        private List<FullConfig> inspectAll(Map<?, ?> configs, Object mappings) throws ReflectiveOperationException {
            Map<String, LinkedHashSet<Mapping>> byConfig = new HashMap<>();
            read.projects.index(mappings, configs, byConfig);
            read.servicedesks.index(mappings, configs, byConfig);
            List<FullConfig> out = new ArrayList<>(configs.size());
            for (Map.Entry<?, ?> entry : configs.entrySet()) {
                Object config = instance(read.configType, entry.getValue());
                String id = identifier(read.configId.invoke(config));
                if (!id.equals(entry.getKey())) throw malformed();
                Set<Mapping> scopes = byConfig.get(id);
                out.add(inspectSingle(config, scopes == null ? List.of() : List.copyOf(scopes)));
            }
            return List.copyOf(out);
        }

        private FullConfig inspectSingle(Object config, List<Mapping> scopes) throws ReflectiveOperationException {
            String id = identifier(read.configId.invoke(config));
            String name = (String) required(read.configName.invoke(config));
            String description = (String) read.configDescription.invoke(config);
            String guideWorkflow = (String) read.configGuideWorkflow.invoke(config);
            boolean disabled = (boolean) read.disabled.invoke(config);
            boolean configExact = config.getClass() == read.configType;
            DigestResult cfgExtra = configExact
                    ? configCopier.digestExtra(config, KNOWN_CONFIG_PROPS)
                    : DigestResult.UNVERIFIABLE;

            Object rawInit = read.init.invoke(config);
            Script initScript = read.scriptOf(rawInit);
            HandlerMeta initMeta = inspectHandler(rawInit, read.validatorType, validatorCopier, KNOWN_VALIDATOR_PROPS);

            List<?> rawFields = (List<?>) required(read.fields.invoke(config));
            List<Field> fields = new ArrayList<>(rawFields.size());
            List<FieldDetail> details = new ArrayList<>(rawFields.size());
            for (Object value : rawFields) {
                Object rf = instance(read.fieldType, value);
                String fid = identifier(read.fieldId.invoke(rf));
                String fname = (String) fieldGetName.invoke(rf);
                boolean hidden = (boolean) read.hidden.invoke(rf);
                boolean required = (boolean) read.required.invoke(rf);
                boolean readOnly = (boolean) read.readOnly.invoke(rf);
                List<Condition> when = read.conditions(read.when.invoke(rf));
                List<Condition> except = read.conditions(read.except.invoke(rf));
                Script fScript = read.scriptOf(rf);
                Field field = new Field(fid, hidden, required, readOnly, when, except, fScript);
                HandlerMeta fMeta = inspectHandler(rf, read.fieldType, fieldCopier, KNOWN_FIELD_PROPS);
                fields.add(field);
                details.add(new FieldDetail(field, fname, fMeta, rf));
            }
            Configuration cfg = new Configuration(id, name, description, guideWorkflow, disabled,
                    List.copyOf(scopes), List.copyOf(fields), initScript);
            return new FullConfig(cfg, initMeta, List.copyOf(details), configExact,
                    cfgExtra.digest(), cfgExtra.verifiable(), config, rawInit);
        }

        private HandlerMeta inspectHandler(Object handler, Class<?> exactType, PropertyCopier copier,
                                           Set<String> knownProps) throws ReflectiveOperationException {
            if (handler == null) return HandlerMeta.ABSENT;
            String uuid = (String) getUuid.invoke(handler);
            String validator = (String) read.validator.invoke(handler);
            String validatorMethod = (String) read.validatorMethod.invoke(handler);
            boolean exact = handler.getClass() == exactType;
            Object sc = read.validatorScript.invoke(handler);
            boolean scriptExact = sc == null || sc.getClass() == read.scriptType;

            DigestResult extra = exact ? copier.digestExtra(handler, knownProps) : DigestResult.UNVERIFIABLE;
            DigestResult scExtra = sc == null
                    ? new DigestResult("", true)
                    : (scriptExact ? scriptCopier.digestExtra(sc, KNOWN_SCRIPT_PROPS) : DigestResult.UNVERIFIABLE);
            boolean verifiable = extra.verifiable() && scExtra.verifiable();
            String combinedDigest = verifiable ? extra.digest() + "|" + scExtra.digest() : null;
            return new HandlerMeta(true, uuid, validator, validatorMethod, exact, scriptExact, combinedDigest, verifiable);
        }
    }

    static final class SourceFailure extends ServiceException {
        SourceFailure(String message) { super(message); }
    }
}
