package ru.rasulov.scriptrunner.impl;

import com.atlassian.plugin.Plugin;
import com.atlassian.plugin.PluginAccessor;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ScriptKind;
import ru.rasulov.scriptrunner.impl.BehaviourSource.SourceFailure;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/** ScriptRunner Jobs through the enabled ScriptRunner plugin, without linking against its classes. */
final class ScheduledJobSource {
    private static final String SR = "com.onresolve.scriptrunner.";
    private static final String MODEL = SR + "scheduled.model.";

    /**
     * One stored job, detached from SR objects. {@code name} is the SR note, {@code scheduleType} the SR enum constant.
     * Script fields are read only for Custom scheduled jobs.
     */
    record Job(String id, int version, String name, boolean custom, String kind, boolean disabled, String userKey,
               String scheduleType, String cronExpression, Long runOnceDate, String ownedBy, ScriptKind scriptKind,
               boolean secure, String script, String scriptPath, Map<?, ?> parameters) {
        Job withId(String newId) {
            return new Job(newId, version, name, custom, kind, disabled, userKey, scheduleType, cronExpression,
                    runOnceDate, ownedBy, scriptKind, secure, script, scriptPath, parameters);
        }
    }

    /** A job with the SR object it was read from: an update writes that very object, with its {@code version}. */
    record Stored(Job job, Object raw) { }

    private final PluginAccessor plugins;

    ScheduledJobSource(PluginAccessor plugins) {
        this.plugins = plugins;
    }

    Session open() {
        return guarded(() -> new Session(BehaviourSource.enabledPlugin(plugins)));
    }

    /** Entry point of a write: additionally binds setters, the cron validator and the SR Groovy parser. */
    WriteSession openWrite() {
        return guarded(() -> {
            Session session = new Session(BehaviourSource.enabledPlugin(plugins));
            return new WriteSession(session);
        });
    }

    /** The read members of SR; reading does not depend on the presence of the write API. */
    static class Session {
        private final Plugin plugin;
        private final String version;
        private final Class<?> managerType, commandType, abstractCustomType, customType, scriptType, abstractScriptType;
        private final Method load, get;
        private final Method id, revision, ownedBy, userId, cron, scheduleType, notes, runOnceDate, disabled, nextRunTime;
        private final Method scriptConfig, script, scriptPath, secure, parameters;
        final Object manager;
        private Method calculate;
        private Object calculator;
        private boolean calculatorResolved;

        private Session(Plugin plugin) throws ClassNotFoundException, NoSuchMethodException {
            this.plugin = plugin;
            version = BehaviourSource.pluginVersion(plugin);
            managerType = BehaviourSource.load(plugin, SR + "scheduled.ScheduledScriptJobManager");
            commandType = BehaviourSource.load(plugin, MODEL + "AbstractScheduledJobCommand");
            abstractCustomType = BehaviourSource.load(plugin, MODEL + "AbstractCustomScheduledJobCommand");
            customType = BehaviourSource.load(plugin, MODEL + "JiraCustomScheduledJobCommand");
            scriptType = BehaviourSource.load(plugin, SR + "model.ScriptConfiguration");
            abstractScriptType = BehaviourSource.load(plugin, SR + "model.AbstractScriptConfiguration");
            BehaviourSource.requireSubtype(commandType, abstractCustomType);
            BehaviourSource.requireSubtype(abstractCustomType, customType);
            BehaviourSource.requireSubtype(abstractScriptType, scriptType);

            load = BehaviourSource.getter(managerType, "load", List.class);
            get = BehaviourSource.instanceMethod(managerType, "get", commandType, String.class);
            id = BehaviourSource.getter(commandType, "getId", String.class);
            revision = BehaviourSource.getter(commandType, "getVersion", Integer.class);
            ownedBy = BehaviourSource.getter(commandType, "getOwnedBy", String.class);
            userId = BehaviourSource.getter(commandType, "getUserId", String.class);
            cron = BehaviourSource.getter(commandType, "getCronExpression", String.class);
            scheduleType = BehaviourSource.getter(commandType, "getScheduleType", Enum.class);
            notes = BehaviourSource.getter(commandType, "getNotes", String.class);
            runOnceDate = BehaviourSource.getter(commandType, "getRunOnceDate", Date.class);
            disabled = BehaviourSource.getter(commandType, "getDisabled", boolean.class);
            nextRunTime = BehaviourSource.getter(commandType, "getNextRunTime", Long.class);
            scriptConfig = BehaviourSource.getter(abstractCustomType, "getScriptConfig", scriptType);
            script = BehaviourSource.getter(abstractScriptType, "getScript", String.class);
            scriptPath = BehaviourSource.getter(abstractScriptType, "getScriptPath", String.class);
            secure = BehaviourSource.getter(abstractScriptType, "getSecure", boolean.class);
            parameters = BehaviourSource.getter(abstractScriptType, "getParameters", Map.class);
            manager = component(plugin, managerType);
        }

        String version() { return version; }

        boolean verifiedFormat() { return BehaviourSource.isVerifiedVersion(version); }

        /** All jobs in ID order. */
        List<Stored> load() {
            return guarded(() -> {
                Collection<?> all = (Collection<?>) required(load.invoke(manager));
                List<Stored> jobs = new ArrayList<>(all.size());
                for (Object item : all) jobs.add(new Stored(job(item), item));
                jobs.sort(Comparator.comparing(stored -> stored.job().id()));
                return jobs;
            });
        }

        /** {@code null} if SR has no job with this ID. */
        Stored fetch(String jobId) {
            return guarded(() -> {
                Object item = get.invoke(manager, jobId);
                return item == null ? null : new Stored(job(item), item);
            });
        }

        /**
         * The next launch SR reports for an enabled job, or {@code null}: the value is informational, so an absent,
         * incompatible or failing calculator is not an error.
         */
        Long nextRunTime(Stored stored) {
            if (stored.job().disabled()) return null;
            try {
                Long own = (Long) nextRunTime.invoke(stored.raw());
                if (own != null) return own;
                if (!calculatorResolved) {
                    calculatorResolved = true;
                    Class<?> type = BehaviourSource.load(plugin, SR + "jobs.NextRunCalculator");
                    calculate = BehaviourSource.instanceMethod(type, "getNextRunTime", Date.class, commandType);
                    calculator = BehaviourSource.containerBean(plugin, type);
                }
                if (calculator == null) return null;
                Date next = (Date) calculate.invoke(calculator, stored.raw());
                return next == null ? null : next.getTime();
            } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException
                     | InvocationTargetException | RuntimeException | LinkageError unavailable) {
                // SR exception text can carry job data.
                return null;
            }
        }

        private Job job(Object item) throws ReflectiveOperationException {
            if (!commandType.isInstance(item)) throw malformed();
            if (!(id.invoke(item) instanceof String key) || key.isBlank()) throw malformed();
            int number = (Integer) required(revision.invoke(item));
            boolean custom = item.getClass() == customType;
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
                Map<?, ?> stored = (Map<?, ?>) parameters.invoke(config);
                params = stored == null ? null : new LinkedHashMap<>(stored);
                boolean hasInline = inline != null && !inline.isBlank();
                boolean hasPath = path != null && !path.isBlank();
                if (isSecure || hasInline && hasPath || config.getClass() != scriptType) scriptKind = ScriptKind.UNKNOWN;
                else if (hasInline) scriptKind = ScriptKind.INLINE;
                else if (hasPath) scriptKind = ScriptKind.FILE;
            }
            Enum<?> type = (Enum<?>) scheduleType.invoke(item);
            Date once = (Date) runOnceDate.invoke(item);
            return new Job(key, number, (String) notes.invoke(item), custom,
                    custom ? "CUSTOM" : item.getClass().getSimpleName(), (boolean) disabled.invoke(item),
                    (String) userId.invoke(item), type == null ? null : type.name(), (String) cron.invoke(item),
                    once == null ? null : once.getTime(), (String) ownedBy.invoke(item), scriptKind, isSecure, inline,
                    path, params);
        }
    }

    /** Every SR member a write needs, bound before the first call. */
    static final class WriteSession {
        final Session read;
        private final Method addOrUpdate, setNotes, setUserId, setCron, setDisabled, setScriptConfig, setScript;
        private final Method validate, describe;
        private final Constructor<?> newJob, newScript;
        private final Object cronHelper;
        private final ListenerSyntax syntax;

        private WriteSession(Session read) throws ClassNotFoundException, NoSuchMethodException {
            this.read = read;
            addOrUpdate = BehaviourSource.instanceMethod(
                    read.managerType, "addOrUpdate", read.commandType, read.commandType);
            setNotes = setter(read.commandType, "setNotes", String.class);
            setUserId = setter(read.commandType, "setUserId", String.class);
            setCron = setter(read.commandType, "setCronExpression", String.class);
            setDisabled = setter(read.commandType, "setDisabled", boolean.class);
            setScriptConfig = setter(read.abstractCustomType, "setScriptConfig", read.scriptType);
            setScript = setter(read.abstractScriptType, "setScript", String.class);
            newJob = BehaviourSource.noArgCtor(read.customType);
            newScript = BehaviourSource.noArgCtor(read.scriptType);
            Class<?> helper = BehaviourSource.load(read.plugin, SR + "scheduled.CronExpressionHelper");
            validate = BehaviourSource.instanceMethod(helper, "validate", void.class, String.class);
            describe = BehaviourSource.instanceMethod(helper, "getDescription", String.class, String.class);
            cronHelper = component(read.plugin, helper);
            syntax = new ListenerSyntax(BehaviourSource.load(read.plugin, "org.codehaus.groovy.control.SourceUnit"));
        }

        private static Method setter(Class<?> owner, String name, Class<?> value) throws NoSuchMethodException {
            return BehaviourSource.instanceMethod(owner, name, void.class, value);
        }

        /** {@code false} only for the scheduler's own syntax error; any other failure is SR's, not the user's. */
        boolean validCron(String expression) {
            try {
                validate.invoke(cronHelper, expression);
                return true;
            } catch (InvocationTargetException rejected) {
                if (rejected.getCause() != null
                        && rejected.getCause().getClass().getSimpleName().equals("CronSyntaxException")) return false;
                throw new SourceFailure("The ScriptRunner cron validator failed.");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError broken) {
                throw new SourceFailure("The ScriptRunner cron validator failed.");
            }
        }

        /** SR's description of the expression, or {@code null} if it cannot give one. */
        String describeCron(String expression) {
            try {
                return (String) describe.invoke(cronHelper, expression);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        ListenerSyntax.Problem checkSyntax(String code) {
            return syntax.check(code);
        }

        /**
         * The object to store, not yet written: a new one when {@code current} is {@code null}, otherwise the fetched one
         * with only the {@code changes} (input field names) applied. Other SR fields are never touched.
         */
        Pending prepare(Stored current, Job target, List<String> changes) {
            return guarded(() -> {
                Object raw = current == null ? newJob.newInstance() : current.raw();
                if (changes.contains("name")) setNotes.invoke(raw, target.name());
                if (changes.contains("username")) setUserId.invoke(raw, target.userKey());
                if (changes.contains("cronExpression")) setCron.invoke(raw, target.cronExpression());
                if (changes.contains("enabled")) setDisabled.invoke(raw, target.disabled());
                if (changes.contains("script")) {
                    Object config = read.scriptConfig.invoke(raw);
                    if (config == null) config = newScript.newInstance();
                    setScript.invoke(config, target.script());
                    setScriptConfig.invoke(raw, config);
                }
                return new Pending(read.job(raw), raw);
            });
        }

        final class Pending {
            private final Job job;
            private final Object raw;

            private Pending(Job job, Object raw) {
                this.job = job;
                this.raw = raw;
            }

            /** The intended state; its ID is known before the write. */
            Job job() { return job; }

            /** {@code false} if SR threw; that does not prove nothing was stored. */
            boolean save() {
                try {
                    addOrUpdate.invoke(read.manager, raw);
                    return true;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
                    return false;
                }
            }
        }
    }

    /** SR exceptions and their causes can contain stored code. Never pass them to MCP or its logger. */
    private static <T> T guarded(Callable<T> action) {
        try {
            return action.call();
        } catch (SourceFailure safe) {
            throw safe;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError incompatible) {
            throw new SourceFailure("ScriptRunner has an incompatible Job structure.");
        } catch (Exception failed) {
            throw new SourceFailure("ScriptRunner Job data could not be read.");
        }
    }

    private static Object component(Plugin plugin, Class<?> type) {
        Object bean = BehaviourSource.containerBean(plugin, type);
        if (bean == null) throw new SourceFailure("A required ScriptRunner Job component is unavailable.");
        return bean;
    }

    private static Object required(Object value) {
        if (value == null) throw malformed();
        return value;
    }

    private static SourceFailure malformed() {
        return new SourceFailure("ScriptRunner returned malformed Job data.");
    }
}
