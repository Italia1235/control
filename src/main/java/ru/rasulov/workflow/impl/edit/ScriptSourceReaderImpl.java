package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ValidatorDescriptor;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.ScriptRedaction;
import ru.rasulov.common.impl.ScriptRedaction.Redacted;
import ru.rasulov.workflow.api.ScriptSourceReader;
import ru.rasulov.workflow.api.dto.edit.ScriptSourceView;
import ru.rasulov.workflow.impl.edit.RuleDescriptorSupport.ScriptSource;
import ru.rasulov.workflow.impl.edit.ScriptRoots.Root;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code get_script_source}: the text of a ScriptRunner script, for administrators, never changing anything. A script
 * file is read only from inside the script roots ({@link ScriptRoots}): the checks of the string come first, then the
 * real path (symbolic links resolved) must lie inside the root where the file was found, and only then is the file
 * opened. Nothing of ScriptRunner is linked, and no script is run or compiled.
 */
@ExportAsService(ScriptSourceReader.class)
@Named
public class ScriptSourceReaderImpl implements ScriptSourceReader {

    /** A file larger than this is refused without reading it. */
    static final long MAX_FILE_BYTES = 4L * 1024 * 1024;
    static final int MAX_PATH_CHARS = 1000;

    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SEPARATORS = Pattern.compile("[/\\\\]");

    private final AdministratorGuard guard;
    private final WorkflowInspector inspector;
    private final ScriptRoots roots;

    @Inject
    public ScriptSourceReaderImpl(AdministratorGuard guard, WorkflowInspector inspector, ScriptRoots roots) {
        this.guard = guard;
        this.inspector = inspector;
        this.roots = roots;
    }

    @Override
    public ScriptSourceView readFile(String scriptPath) {
        guard.requireAdministrator();
        return file(scriptPath);
    }

    @Override
    public ScriptSourceView readRule(String workflow, String version, int actionId, String ruleType, String fingerprint) {
        guard.requireAdministrator();
        String name = workflow == null ? "" : workflow.trim();
        if (name.isEmpty()) throw new InvalidRequestException("'workflow' is blank. Give the exact workflow name.");
        if (!"ACTIVE".equals(version) && !"DRAFT".equals(version)) {
            throw new InvalidRequestException("'version' must be ACTIVE or DRAFT.");
        }
        if (!"VALIDATOR".equals(ruleType) && !"CONDITION".equals(ruleType) && !"POST_FUNCTION".equals(ruleType)) {
            throw new InvalidRequestException("'ruleType' must be VALIDATOR, CONDITION or POST_FUNCTION.");
        }
        if (fingerprint == null || !FINGERPRINT.matcher(fingerprint).matches()) {
            throw new InvalidRequestException("'fingerprint' must be the 64 lowercase hex characters that "
                    + "get_workflow_validators, get_workflow_conditions or get_workflow_postfunctions returned.");
        }
        WorkflowInspector.Snapshot s = inspector.snapshot(name);
        if (s == null) {
            throw new InvalidRequestException("No workflow is named '" + name + "'. Names are exact; use "
                    + "get_project_workflows to find them.");
        }
        JiraWorkflow shown = "DRAFT".equals(version) ? s.draft() : s.main();
        if (shown == null) {
            throw new InvalidRequestException("The workflow '" + s.name() + "' has no draft"
                    + (s.active() ? "" : " (it is not active, so it has only its saved version)")
                    + ". Read version ACTIVE instead; no other version is returned in place of DRAFT.");
        }
        DescriptorFacts.Located located = DescriptorFacts.locate(shown.getDescriptor()).get(actionId);
        if (located == null) {
            throw new InvalidRequestException("TRANSITION_NOT_FOUND: the " + version + " version of '" + s.name()
                    + "' has no transition " + actionId + ". Read get_workflow_validators, get_workflow_conditions or "
                    + "get_workflow_postfunctions for this version and use an actionId from there.");
        }
        Map<?, ?> args = ruleArguments(located.action(), ruleType, fingerprint);
        if (args == null) {
            throw new InvalidRequestException("RULE_NOT_FOUND: transition " + actionId + " of the " + version
                    + " version has no " + ruleType + " with this fingerprint; the rule was changed or removed. Read "
                    + readerOf(ruleType) + " again and use the fingerprint it returns.");
        }
        ScriptSource script = RuleDescriptorSupport.scriptOf(args);
        ScriptSourceView view;
        if (script.script() != null) {
            Redacted path = script.scriptPath() == null ? null : ScriptRedaction.redactValue(script.scriptPath());
            view = view(ScriptSourceView.INLINE, path == null ? null : path.text(), null, script.script(),
                    path != null && path.redacted());
        } else if (script.scriptPath() != null) {
            view = file(script.scriptPath());
        } else {
            throw new InvalidRequestException("RULE_HAS_NO_SCRIPT: this " + ruleType + " has neither an inline script "
                    + "nor a script file (it is a class, a configured template or another rule without a script).");
        }
        return view.forRule(s.name(), version, actionId, ruleType, fingerprint);
    }

    // ---- rules ---------------------------------------------------------------------------------------------------

    /** The arguments of the rule of this type with this fingerprint, as the readers fingerprint them; null if none. */
    private static Map<?, ?> ruleArguments(ActionDescriptor action, String ruleType, String fingerprint) {
        switch (ruleType) {
            case "VALIDATOR":
                for (RequiredFieldsDescriptor.Entry entry : RequiredFieldsDescriptor.scan(action)) {
                    ValidatorDescriptor validator = entry.validator();
                    if (fingerprint.equals(RuleDescriptorSupport.validatorFingerprint(validator))) return validator.getArgs();
                }
                return null;
            case "CONDITION":
                for (ConditionDescriptor condition : ConditionDescriptors.leaves(action)) {
                    if (fingerprint.equals(RuleDescriptorSupport.conditionFingerprint(condition))) return condition.getArgs();
                }
                return null;
            default:
                for (PostFunctionDescriptors.Entry entry : PostFunctionDescriptors.read(action)) {
                    if (fingerprint.equals(RuleDescriptorSupport.functionFingerprint(entry.function()))) {
                        return entry.function().getArgs();
                    }
                }
                return null;
        }
    }

    private static String readerOf(String ruleType) {
        switch (ruleType) {
            case "VALIDATOR": return "get_workflow_validators";
            case "CONDITION": return "get_workflow_conditions";
            default: return "get_workflow_postfunctions";
        }
    }

    // ---- files ---------------------------------------------------------------------------------------------------

    private ScriptSourceView file(String scriptPath) {
        String path = scriptPath == null ? "" : scriptPath.trim();
        if (path.isEmpty()) throw new InvalidRequestException("'scriptPath' is blank. Give a path relative to a script root.");
        if (path.length() > MAX_PATH_CHARS) {
            throw new InvalidRequestException("'scriptPath' is longer than " + MAX_PATH_CHARS + " characters.");
        }
        if (path.indexOf('\u0000') >= 0) throw new InvalidRequestException("'scriptPath' contains a NUL character.");
        if (!hasScriptExtension(path)) {
            throw new InvalidRequestException("SCRIPT_EXTENSION_NOT_ALLOWED: only .groovy and .java files are read.");
        }
        for (String segment : SEPARATORS.split(path)) {
            if (segment.equals("..")) {
                throw new InvalidRequestException("SCRIPT_PATH_OUTSIDE_ROOTS: a path with '..' is not accepted; give the "
                        + "path from a script root, for example com/acme/Helper.groovy.");
            }
        }
        ScriptRoots.Listing listing = roots.list();
        if (listing.roots().isEmpty()) {
            throw new InvalidRequestException("SCRIPT_ROOTS_UNAVAILABLE: no script root exists. Checked: "
                    + listing.checked() + ".");
        }
        Located located = locate(path, listing);
        String text = read(located.real());
        Redacted shownPath = ScriptRedaction.redactValue(path);
        return view(ScriptSourceView.FILE, shownPath.text(), located.root().real().toString(), text, shownPath.redacted());
    }

    private static boolean hasScriptExtension(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        String name = lower.substring(Math.max(lower.lastIndexOf('/'), lower.lastIndexOf('\\')) + 1);
        return name.endsWith(".groovy") || name.endsWith(".java");
    }

    private record Located(Root root, Path real) { }

    /** The real path of the file inside its root; the file is not opened. */
    private static Located locate(String path, ScriptRoots.Listing listing) {
        FileSystem fileSystem = listing.roots().get(0).configured().getFileSystem();
        Path requested;
        try {
            requested = fileSystem.getPath(path);
        } catch (InvalidPathException e) {
            throw new InvalidRequestException("'scriptPath' is not a valid path: " + e.getReason() + ".");
        }
        if (requested.isAbsolute()) {
            Path normalized = requested.normalize();
            for (Root root : listing.roots()) {
                if (normalized.startsWith(root.configured().normalize()) || normalized.startsWith(root.real())) {
                    return inside(root, normalized, listing);
                }
            }
            throw outside(listing);
        }
        if (requested.getRoot() != null) throw outside(listing);
        for (Root root : listing.roots()) {
            Path candidate = root.real().resolve(requested);
            if (Files.exists(candidate)) return inside(root, candidate, listing);
        }
        throw notFound(listing);
    }

    private static Located inside(Root root, Path candidate, ScriptRoots.Listing listing) {
        if (!Files.exists(candidate)) throw notFound(listing);
        Path real;
        try {
            real = candidate.toRealPath();
        } catch (IOException e) {
            throw unreadable(e);
        }
        if (!real.startsWith(root.real())) throw outside(listing);
        // a link named x.groovy may lead to any file of the same root (db.properties): the target must be a script too
        if (!hasScriptExtension(real.getFileName().toString())) {
            throw new InvalidRequestException("SCRIPT_EXTENSION_NOT_ALLOWED: the path leads to a file that is not a "
                    + ".groovy or .java file; only those are read.");
        }
        if (!Files.isRegularFile(real)) throw notFound(listing);
        return new Located(root, real);
    }

    private static String read(Path real) {
        byte[] bytes;
        try {
            long size = Files.size(real);
            if (size > MAX_FILE_BYTES) throw tooLarge(size);
            try (InputStream in = Files.newInputStream(real)) {
                bytes = in.readNBytes((int) MAX_FILE_BYTES + 1);
            }
        } catch (IOException e) {
            throw unreadable(e);
        }
        if (bytes.length > MAX_FILE_BYTES) throw tooLarge(bytes.length);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static InvalidRequestException outside(ScriptRoots.Listing listing) {
        return new InvalidRequestException("SCRIPT_PATH_OUTSIDE_ROOTS: the path is not inside a script root. Script "
                + "roots: " + realRoots(listing) + ". Give a path relative to a root, or an absolute path inside one; "
                + "a link that leads out of the root is not followed.");
    }

    private static InvalidRequestException notFound(ScriptRoots.Listing listing) {
        return new InvalidRequestException("SCRIPT_NOT_FOUND: no such file in the script roots " + realRoots(listing)
                + ".");
    }

    private static InvalidRequestException tooLarge(long bytes) {
        return new InvalidRequestException("SCRIPT_TOO_LARGE: the file is " + bytes + " bytes; files over "
                + MAX_FILE_BYTES + " bytes are not read.");
    }

    private static InvalidRequestException unreadable(IOException e) {
        return new InvalidRequestException("SCRIPT_UNREADABLE: the file cannot be read (" + e.getClass().getSimpleName()
                + ").");
    }

    private static List<Path> realRoots(ScriptRoots.Listing listing) {
        return listing.roots().stream().map(Root::real).toList();
    }

    // ---- the answer ----------------------------------------------------------------------------------------------

    /** Redacts the whole text first, then cuts it; {@code length} is that of the redacted text before the cut. */
    private static ScriptSourceView view(String origin, String scriptPath, String root, String rawText,
                                         boolean pathRedacted) {
        Redacted redacted = ScriptRedaction.redactValue(rawText);
        String text = redacted.text();
        boolean truncated = text.length() > ScriptSourceView.MAX_TEXT_CHARS;
        int cut = ScriptSourceView.MAX_TEXT_CHARS;
        // never split a surrogate pair: a lone surrogate is not valid text in the JSON answer
        if (truncated && Character.isHighSurrogate(text.charAt(cut - 1))) cut -= 1;
        return new ScriptSourceView(origin, scriptPath, root,
                truncated ? text.substring(0, cut) : text, text.length(), truncated,
                redacted.redacted() || pathRedacted, null, null, null, null, null);
    }
}
