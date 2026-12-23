package ru.rasulov.scriptrunner.impl;

import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.SourceFailure;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/** ScriptRunner Listeners through the enabled ScriptRunner plugin, without linking against its classes. */
final class ListenerSource {
    private static final String SR = "com.onresolve.scriptrunner.";
    private static final String LISTENER = SR + "canned.jira.listener.";

    /** One stored listener, detached from SR objects. Script fields are read only for Custom Listeners. */
    record Listener(String id, int version, String name, boolean custom, String kind, boolean disabled,
                    List<Object> events, List<String> projects, ScriptKind scriptKind, boolean secure,
                    String script, String scriptPath, Map<?, ?> parameters) { }

    record Inventory(String version, boolean verifiedFormat, List<Listener> listeners) { }

    /** A listener with the SR object it was read from: an update writes that very object, with its {@code version}. */
    record Stored(Listener listener, Object raw) { }

    private final PluginAccessor plugins;

    ListenerSource(PluginAccessor plugins) {
        this.plugins = plugins;
    }

    Inventory read() {
        return guarded(() -> {
            Plugin plugin = BehaviourSource.enabledPlugin(plugins);
            String version = BehaviourSource.pluginVersion(plugin);
            Shape shape = new Shape(plugin);
            return new Inventory(version, BehaviourSource.isVerifiedVersion(version),
                    shape.load(component(plugin, shape.service)));
        });
    }

    /** Entry point of a write: additionally binds the event catalog and the SR Groovy parser before anything is done. */
    WriteSession openWrite() {
        return guarded(() -> {
            Plugin plugin = BehaviourSource.enabledPlugin(plugins);
            String version = BehaviourSource.pluginVersion(plugin);
            Shape shape = new Shape(plugin);
            ListenerSyntax syntax =
                    new ListenerSyntax(BehaviourSource.load(plugin, "org.codehaus.groovy.control.SourceUnit"));
            return new WriteSession(version, shape, component(plugin, shape.service),
                    component(plugin, shape.eventList), syntax);
        });
    }

    final class WriteSession {
        private final String version;
        private final Shape shape;
        private final Object service, eventList;
        private final ListenerSyntax syntax;

        private WriteSession(String version, Shape shape, Object service, Object eventList, ListenerSyntax syntax) {
            this.version = version;
            this.shape = shape;
            this.service = service;
            this.eventList = eventList;
            this.syntax = syntax;
        }

        String version() { return version; }

        boolean verifiedFormat() { return BehaviourSource.isVerifiedVersion(version); }

        /** All listeners in ID order. */
        List<Listener> load() {
            return guarded(() -> shape.load(service));
        }

        /** {@code null} if SR has no listener with this ID. */
        Listener get(String id) {
            Stored stored = fetch(id);
            return stored == null ? null : stored.listener();
        }

        /** {@code null} if SR has no listener with this ID. */
        Stored fetch(String id) {
            return guarded(() -> {
                Object stored = shape.get.invoke(service, id);
                return stored == null ? null : new Stored(shape.listener(stored), stored);
            });
        }

        /**
         * The object to store, not yet written: a new one when {@code current} is {@code null}, otherwise the fetched one
         * with only the {@code changes} applied. {@code parameters} and other SR fields are never touched.
         */
        Pending prepare(Stored current, Listener target, List<String> changes) {
            return guarded(() -> {
                Object raw = current == null ? shape.newListener.newInstance() : current.raw();
                if (changes.contains("name")) shape.setNote.invoke(raw, target.name());
                if (changes.contains("enabled")) shape.setDisabled.invoke(raw, target.disabled());
                if (changes.contains("events")) shape.setEvents.invoke(raw, new ArrayList<>(target.events()));
                if (changes.contains("projects")) shape.setProjects.invoke(raw, new ArrayList<>(target.projects()));
                if (changes.contains("script")) {
                    Object config = shape.scriptConfig.invoke(raw);
                    if (config == null) config = shape.newScript.newInstance();
                    shape.setScript.invoke(config, target.script());
                    shape.setScriptConfig.invoke(raw, config);
                }
                return new Pending(shape.listener(raw), raw);
            });
        }

        final class Pending {
            private final Listener listener;
            private final Object raw;

            private Pending(Listener listener, Object raw) {
                this.listener = listener;
                this.raw = raw;
            }

            /** The intended state; its ID is known before the write. */
            Listener listener() { return listener; }

            /** {@code false} if SR threw; that does not prove nothing was stored. */
            boolean save() {
                try {
                    shape.addOrUpdate.invoke(service, raw);
                    return true;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                    return false;
                }
            }
        }

        /** Names of the event classes SR knows; a name from input is never loaded by Control. */
        Set<String> eventClassNames() {
            return guarded(() -> {
                Set<String> names = new LinkedHashSet<>();
                for (Object type : (Set<?>) required(shape.eventClasses.invoke(eventList))) {
                    names.add(((Class<?>) type).getName());
                }
                return names;
            });
        }

        ListenerSyntax.Problem checkSyntax(String code) {
            return syntax.check(code);
        }
    }

    /** SR exceptions and their causes can contain stored code. Never pass them to MCP or its logger. */
    private static <T> T guarded(Callable<T> action) {
        try {
            return action.call();
        } catch (SourceFailure safe) {
            throw safe;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError incompatible) {
            throw new SourceFailure("ScriptRunner has an incompatible Listener structure.");
        } catch (Exception failed) {
            throw new SourceFailure("ScriptRunner Listener data could not be read.");
        }
    }

    private static Object component(Plugin plugin, Class<?> type) {
        Object bean = BehaviourSource.containerBean(plugin, type);
        if (bean == null) throw new SourceFailure("A required ScriptRunner Listener component is unavailable.");
        return bean;
    }

    private static Object required(Object value) {
        if (value == null) throw malformed();
        return value;
    }

    private static SourceFailure malformed() {
        return new SourceFailure("ScriptRunner returned malformed Listener data.");
    }

    /** Every SR member used by reading or writing listeners, bound before the first call. */
    private static final class Shape {
        private final Class<?> service, eventList, listenerType, customType, scriptType;
        private final Method load, get, addOrUpdate, eventClasses;
        private final Method id, version, note, setNote, disabled, setDisabled, projects, setProjects, events, setEvents;
        private final Method cannedScript, scriptConfig, setScriptConfig, script, setScript, scriptPath;
        private final Method secure, parameters;
        private final Constructor<?> newListener, newScript;

        private Shape(Plugin plugin) throws ClassNotFoundException, NoSuchMethodException {
            service = BehaviourSource.load(plugin, LISTENER + "ListenerConfigurationService");
            eventList = BehaviourSource.load(plugin, SR + "runner.events.EventListManager");
            listenerType = BehaviourSource.load(plugin, LISTENER + "ListenerConfiguration");
            customType = BehaviourSource.load(plugin, LISTENER + "CustomListenerConfiguration");
            Class<?> command = BehaviourSource.load(plugin, SR + "canned.StoredCommand");
            scriptType = BehaviourSource.load(plugin, SR + "model.ClassNameSupportingScriptConfiguration");
            Class<?> abstractScript = BehaviourSource.load(plugin, SR + "model.AbstractScriptConfiguration");
            BehaviourSource.requireSubtype(command, listenerType);
            BehaviourSource.requireSubtype(listenerType, customType);
            BehaviourSource.requireSubtype(abstractScript, scriptType);

            load = BehaviourSource.getter(service, "load", List.class);
            get = method(service, "get", Object.class, String.class);
            // SR declares addOrUpdate(VersionedIdentifiable); the stored command is one.
            addOrUpdate = savingMethod(service, command);
            eventClasses = BehaviourSource.getter(eventList, "getAllEventClasses", Set.class);

            id = BehaviourSource.getter(command, "getId", String.class);
            version = BehaviourSource.getter(command, "getVersion", Integer.class);
            note = BehaviourSource.getter(listenerType, "getNote", String.class);
            setNote = method(listenerType, "setNote", void.class, String.class);
            disabled = BehaviourSource.getter(listenerType, "getDisabled", boolean.class);
            setDisabled = method(listenerType, "setDisabled", void.class, boolean.class);
            projects = BehaviourSource.getter(listenerType, "getProjects", List.class, String.class);
            setProjects = method(listenerType, "setProjects", void.class, List.class);
            events = BehaviourSource.getter(listenerType, "getEvents", List.class, Object.class);
            setEvents = method(listenerType, "setEvents", void.class, List.class);
            cannedScript = BehaviourSource.getter(listenerType, "getCannedScript", String.class);
            scriptConfig = BehaviourSource.getter(customType, "getScriptConfig", scriptType);
            setScriptConfig = method(customType, "setScriptConfig", void.class, scriptType);
            script = BehaviourSource.getter(abstractScript, "getScript", String.class);
            setScript = method(abstractScript, "setScript", void.class, String.class);
            scriptPath = BehaviourSource.getter(abstractScript, "getScriptPath", String.class);
            method(abstractScript, "setScriptPath", void.class, String.class); // structure check only
            secure = BehaviourSource.getter(abstractScript, "getSecure", boolean.class);
            parameters = BehaviourSource.getter(abstractScript, "getParameters", Map.class);
            newListener = BehaviourSource.noArgCtor(customType);
            newScript = BehaviourSource.noArgCtor(scriptType);
        }

        private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... params)
                throws NoSuchMethodException {
            return BehaviourSource.instanceMethod(owner, name, result, params);
        }

        private static Method savingMethod(Class<?> service, Class<?> command) throws NoSuchMethodException {
            for (Method method : service.getMethods()) {
                if (method.getName().equals("addOrUpdate") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isAssignableFrom(command)) {
                    return method(service, "addOrUpdate", Object.class, method.getParameterTypes()[0]);
                }
            }
            throw new NoSuchMethodException();
        }

        private List<Listener> load(Object bean) throws ReflectiveOperationException {
            Collection<?> stored = (Collection<?>) required(load.invoke(bean));
            List<Listener> listeners = new ArrayList<>(stored.size());
            for (Object item : stored) listeners.add(listener(item));
            listeners.sort(Comparator.comparing(Listener::id));
            return listeners;
        }

        private Listener listener(Object item) throws ReflectiveOperationException {
            if (!listenerType.isInstance(item)) throw malformed();
            if (!(id.invoke(item) instanceof String key) || key.isBlank()) throw malformed();
            int revision = (Integer) required(version.invoke(item));
            boolean custom = item.getClass() == customType;
            String kind = "CUSTOM";
            if (!custom) {
                String canned = (String) cannedScript.invoke(item);
                if (canned == null || canned.isBlank()) canned = item.getClass().getName();
                kind = canned.substring(canned.lastIndexOf('.') + 1);
            }
            ScriptKind scriptKind = ScriptKind.NONE;
            boolean isSecure = false;
            String inline = null;
            String path = null;
            Map<?, ?> params = null;
            Object config = custom ? scriptConfig.invoke(item) : null;
            if (config != null) {
                isSecure = (boolean) secure.invoke(config);
                inline = (String) script.invoke(config);
                path = (String) scriptPath.invoke(config);
                params = (Map<?, ?>) parameters.invoke(config);
                boolean hasInline = inline != null && !inline.isBlank();
                boolean hasPath = path != null && !path.isBlank();
                if (isSecure || hasInline && hasPath || config.getClass() != scriptType) scriptKind = ScriptKind.UNKNOWN;
                else if (hasInline) scriptKind = ScriptKind.INLINE;
                else if (hasPath) scriptKind = ScriptKind.FILE;
            }
            return new Listener(key, revision, (String) note.invoke(item), custom, kind, (boolean) disabled.invoke(item),
                    copy((List<?>) events.invoke(item), Object.class), copy((List<?>) projects.invoke(item), String.class),
                    scriptKind, isSecure, inline, path, params);
        }

        private static <T> List<T> copy(List<?> values, Class<T> type) {
            if (values == null) return List.of();
            List<T> copy = new ArrayList<>(values.size());
            for (Object value : values) copy.add(type.cast(required(value)));
            return copy;
        }
    }
}
