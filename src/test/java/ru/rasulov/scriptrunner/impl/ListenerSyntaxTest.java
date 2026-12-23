package ru.rasulov.scriptrunner.impl;

import groovy.lang.GroovyShell;
import org.codehaus.groovy.control.SourceUnit;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** AC-3: the real Groovy parser rejects broken grammar and runs nothing from the code it reads. */
public class ListenerSyntaxTest {
    private static final String PROBE = "control.gh56.ast";

    @After
    public void clear() {
        System.clearProperty(PROBE);
    }

    private static ListenerSyntax.Problem check(String code) throws Exception {
        return new ListenerSyntax(SourceUnit.class).check(code);
    }

    @Test
    public void brokenGrammarIsRejectedWithItsPosition() throws Exception {
        ListenerSyntax.Problem problem = check("def a = 1\ndef x = = broken(\n");
        assertNotNull(problem);
        assertEquals(Integer.valueOf(2), problem.line());
        assertNotNull(problem.column());
        assertNotNull(check("if (true) {\n  log.warn('x')\n"));
        assertNotNull(check("def s = 'unterminated"));
    }

    @Test
    public void validScriptWithUnknownNamesPasses() throws Exception {
        assertNull(check("import com.acme.Missing\ndef issue = event.issue\nlog.warn(\"${issue.key}\")\n"
                + "new Missing().run(issue) { it -> it }\n"));
    }

    @Test
    public void grabOfAMissingDependencyIsNotResolved() throws Exception {
        assertNull(check("@Grab('com.acme.missing:nothing:9.9.9')\nimport com.acme.missing.Nothing\nnew Nothing()\n"));
    }

    @Test
    public void astTestCodeIsNotExecuted() throws Exception {
        String code = "@groovy.transform.ASTTest(value = { System.setProperty('" + PROBE + "', 'ran') })\nclass A {}\n";

        assertNull(check(code));
        assertNull(System.getProperty(PROBE));

        // The same code does have this side effect once it is compiled.
        new GroovyShell().parse(code);
        assertEquals("ran", System.getProperty(PROBE));
    }
}
