package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.util.JiraHome;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The script roots of ScriptRunner, found without linking any ScriptRunner class: {@code <shared home>/scripts},
 * {@code <local home>/scripts} and the items of the system property {@code plugin.script.roots}, in that order. Only
 * existing directories are roots; each is kept with its real path (symbolic links resolved) and listed once.
 */
@Named
public class ScriptRoots {

    /** The system property of ScriptRunner with its additional script roots, separated by commas. */
    public static final String ROOTS_PROPERTY = "plugin.script.roots";

    /** An existing script root: as configured, and with its symbolic links resolved. */
    public record Root(Path configured, Path real) { }

    /** The usable roots in priority order, and every path that was looked at. */
    public record Listing(List<Root> roots, List<Path> checked) { }

    private final Supplier<Listing> source;

    @Inject
    public ScriptRoots(@ComponentImport JiraHome home) {
        this.source = () -> list(home, System.getProperty(ROOTS_PROPERTY));
    }

    private ScriptRoots(Supplier<Listing> source) {
        this.source = source;
    }

    /** Roots from already known paths (tests, in-memory file systems). */
    public static ScriptRoots of(Path... configured) {
        List<Path> paths = Arrays.asList(configured.clone());
        return new ScriptRoots(() -> resolve(paths));
    }

    /** The roots as they are now; the directories are looked at on every call. */
    public Listing list() {
        return source.get();
    }

    /** The roots of the Jira home and of the value of {@code plugin.script.roots}. */
    public static Listing list(JiraHome home, String property) {
        List<Path> configured = new ArrayList<Path>();
        addScripts(configured, home.getHome());
        addScripts(configured, home.getLocalHome());
        if (property != null) {
            for (String item : property.split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    configured.add(Path.of(trimmed));
                } catch (InvalidPathException notAPath) {
                    // an unusable item of the property is no root; the other items still are
                }
            }
        }
        return resolve(configured);
    }

    private static void addScripts(List<Path> into, File home) {
        if (home != null) into.add(home.toPath().resolve("scripts"));
    }

    private static Listing resolve(List<Path> configured) {
        List<Root> roots = new ArrayList<Root>();
        Set<Path> seen = new HashSet<Path>();
        for (Path path : configured) {
            if (!Files.isDirectory(path)) continue;
            try {
                Path real = path.toRealPath();
                if (seen.add(real)) roots.add(new Root(path, real));
            } catch (IOException unreadable) {
                // a directory that cannot be resolved is not a usable root
            }
        }
        return new Listing(List.copyOf(roots), List.copyOf(new LinkedHashSet<Path>(configured)));
    }
}
