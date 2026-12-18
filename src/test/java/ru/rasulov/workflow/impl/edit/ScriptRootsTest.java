package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.util.JiraHome;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import ru.rasulov.workflow.impl.edit.ScriptRoots.Listing;
import ru.rasulov.workflow.impl.edit.ScriptRoots.Root;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** AC-1: which directories are the script roots, in which order, without duplicates and only if they exist. */
public class ScriptRootsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final JiraHome home = mock(JiraHome.class);

    private File dir(String path) throws IOException {
        File dir = new File(tmp.getRoot(), path);
        assertTrue(dir.mkdirs());
        return dir;
    }

    private static List<Path> reals(Listing listing) {
        List<Path> paths = new ArrayList<Path>();
        for (Root root : listing.roots()) paths.add(root.real());
        return paths;
    }

    private void homes(File shared, File local) {
        when(home.getHome()).thenReturn(shared);
        when(home.getLocalHome()).thenReturn(local);
    }

    @Test
    public void rootsAreSharedHomeThenLocalHomeThenTheCommaSeparatedPropertyInThatOrder() throws Exception {
        File shared = dir("shared"), local = dir("local"), extraA = dir("extra a"), extraB = dir("extraB");
        File sharedScripts = dir("shared/scripts"), localScripts = dir("local/scripts");
        homes(shared, local);

        Listing listing = ScriptRoots.list(home, "  " + extraA + " , ," + extraB + ",  ");

        assertEquals(List.of(sharedScripts.toPath().toRealPath(), localScripts.toPath().toRealPath(),
                extraA.toPath().toRealPath(), extraB.toPath().toRealPath()), reals(listing));
        assertEquals("the root as configured is kept next to the real one", sharedScripts.toPath(),
                listing.roots().get(0).configured());
        assertEquals("every path that was looked at, in order, with the empty property items left out",
                List.of(sharedScripts.toPath(), localScripts.toPath(), extraA.toPath(), extraB.toPath()),
                listing.checked());
    }

    @Test
    public void pathsThatAreNotExistingDirectoriesAreSkippedButStillReportedAsChecked() throws Exception {
        File shared = dir("shared"), local = dir("local");
        File localScripts = dir("local/scripts");
        File notADirectory = tmp.newFile("scripts-file");
        homes(shared, local);
        File missing = new File(tmp.getRoot(), "missing");

        Listing listing = ScriptRoots.list(home, missing + "," + notADirectory);

        assertEquals(List.of(localScripts.toPath().toRealPath()), reals(listing));
        assertEquals(4, listing.checked().size());
        assertTrue(listing.checked().contains(new File(shared, "scripts").toPath()));
        assertTrue(listing.checked().contains(missing.toPath()));
        assertTrue(listing.checked().contains(notADirectory.toPath()));
    }

    @Test
    public void aRootThatIsReachedByTwoSpellingsIsListedOnceAtItsFirstPosition() throws Exception {
        File shared = dir("home");
        File scripts = dir("home/scripts");
        homes(shared, shared);

        Listing listing = ScriptRoots.list(home, scripts + "," + scripts + File.separator + ".." + File.separator
                + "scripts");

        assertEquals(List.of(scripts.toPath().toRealPath()), reals(listing));
        assertEquals(scripts.toPath(), listing.roots().get(0).configured());
    }

    @Test
    public void noExistingRootGivesAnEmptyListingThatStillNamesWhatWasChecked() throws Exception {
        homes(dir("shared"), dir("local"));

        for (String property : new String[]{null, "", "   ", " , "}) {
            Listing listing = ScriptRoots.list(home, property);
            assertTrue(listing.roots().isEmpty());
            assertEquals(2, listing.checked().size());
        }
    }

    @Test
    public void aMissingHomeIsSkippedAndAnInvalidPropertyItemDoesNotStopTheRest() throws Exception {
        File shared = dir("shared");
        File scripts = dir("shared/scripts");
        when(home.getHome()).thenReturn(shared);
        when(home.getLocalHome()).thenReturn(null);

        Listing listing = ScriptRoots.list(home, "a\u0000b," + scripts);

        assertEquals(List.of(scripts.toPath().toRealPath()), reals(listing));
    }

    @Test
    public void aRootThatIsASymbolicLinkIsListedWithTheResolvedRealPath() throws Exception {
        try (FileSystem fs = Jimfs.newFileSystem(Configuration.unix())) {
            Path target = Files.createDirectories(fs.getPath("/data/real-scripts"));
            Path link = Files.createSymbolicLink(fs.getPath("/data/scripts"), target);
            Path missing = fs.getPath("/data/none");

            Listing listing = ScriptRoots.of(link, missing, target).list();

            assertEquals(1, listing.roots().size());
            assertEquals(link, listing.roots().get(0).configured());
            assertEquals(target, listing.roots().get(0).real());
            assertEquals(List.of(link, missing, target), listing.checked());
        }
    }
}
