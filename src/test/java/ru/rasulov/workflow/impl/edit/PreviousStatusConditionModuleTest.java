package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.status.Status;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import ru.rasulov.workflow.impl.condition.PreviousStatusCondition;
import ru.rasulov.workflow.impl.condition.PreviousStatusConditionFactory;
import ru.rasulov.workflow.impl.condition.PreviousStatusHistory;

import javax.xml.parsers.DocumentBuilderFactory;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static ru.rasulov.workflow.impl.edit.ConditionFixtures.workflow;

/** The plugin module that makes Jira run and show the {@code previous_status} condition (AC-2). */
public class PreviousStatusConditionModuleTest {

    private static final String MODULE = "previous-status-condition";

    /** The {@code workflow-condition} elements of every {@code atlassian-plugin.xml} on the classpath (the tests have one of their own). */
    private static List<Element> workflowConditions() throws Exception {
        List<Element> found = new ArrayList<Element>();
        for (URL url : Collections.list(PreviousStatusConditionModuleTest.class.getClassLoader().getResources("atlassian-plugin.xml"))) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document document = factory.newDocumentBuilder().parse(url.openStream());
            NodeList modules = document.getElementsByTagName("workflow-condition");
            for (int i = 0; i < modules.getLength(); i++) found.add((Element) modules.item(i));
        }
        return found;
    }

    private static String text(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        assertEquals(tag, 1, nodes.getLength());
        return nodes.item(0).getTextContent().trim();
    }

    @Test
    public void thePluginDeclaresExactlyOnePreviousStatusConditionWithItsClassFactoryAndViewTemplate() throws Exception {
        List<Element> modules = workflowConditions();
        assertEquals("one workflow-condition module in the plugin", 1, modules.size());
        Element module = modules.get(0);
        assertEquals(MODULE, module.getAttribute("key"));
        assertEquals(PreviousStatusConditionFactory.class.getName(), module.getAttribute("class"));
        assertEquals(PreviousStatusCondition.class.getName(), text(module, "condition-class"));
        assertEquals("the class that descriptors name", PreviousStatusHistory.CONDITION_CLASS, PreviousStatusCondition.class.getName());

        NodeList resources = module.getElementsByTagName("resource");
        assertEquals(1, resources.getLength());
        Element view = (Element) resources.item(0);
        assertEquals("velocity", view.getAttribute("type"));
        assertEquals("view", view.getAttribute("name"));
        assertNotNull("the view template is on the classpath: " + view.getAttribute("location"),
                PreviousStatusConditionModuleTest.class.getClassLoader().getResource(view.getAttribute("location")));
    }

    /** The condition exactly as {@code configure_workflow} writes it into a transition. */
    private static ConditionDescriptor written(String statusId, PreviousStatusHistory.Mode mode, boolean invert) {
        ActionDescriptor action = ConditionFixtures.action(workflow(), 13);
        ConditionDescriptors.apply(action, ConditionDescriptors.Candidate.previousStatus(statusId, mode, invert), null);
        ConditionsDescriptor root = action.getRestriction().getConditionsDescriptor();
        return (ConditionDescriptor) root.getConditions().get(root.getConditions().size() - 1);
    }

    @Test
    public void whatTheViewTemplateShowsIsTheStatusByIdWithItsCurrentNameTheModeAndTheInversion() {
        ConstantsManager constants = mock(ConstantsManager.class);
        Status review = mock(Status.class);
        when(review.getName()).thenReturn("In Review");
        when(constants.getStatus("10001")).thenReturn(review);
        PreviousStatusConditionFactory factory = new PreviousStatusConditionFactory(constants);

        Map<String, Object> params = factory.getVelocityParams("view", written("10001", PreviousStatusHistory.Mode.ANY_PREVIOUS, true));
        assertEquals("10001", params.get("statusId"));
        assertEquals("In Review", params.get("statusName"));
        assertEquals("ANY_PREVIOUS", params.get("mode"));
        assertEquals(Boolean.TRUE, params.get("invert"));

        Map<String, Object> direct = factory.getVelocityParams("view", written("10001", PreviousStatusHistory.Mode.IMMEDIATELY_PREVIOUS, false));
        assertEquals("IMMEDIATELY_PREVIOUS", direct.get("mode"));
        assertEquals(Boolean.FALSE, direct.get("invert"));

        Map<String, Object> gone = factory.getVelocityParams("view", written("777", PreviousStatusHistory.Mode.ANY_PREVIOUS, false));
        assertEquals("777", gone.get("statusId"));
        assertTrue("a status that Jira no longer has is shown by its ID", gone.containsKey("statusName"));
        assertNull(gone.get("statusName"));
    }

    @Test
    public void theArgumentsThatTheDescriptorGetsAreExactlyTheOnesTheConditionReads() {
        ConditionDescriptor descriptor = written("10001", PreviousStatusHistory.Mode.ANY_PREVIOUS, true);
        assertEquals(PreviousStatusHistory.ARGS, descriptor.getArgs().keySet());
        PreviousStatusHistory.Spec spec = PreviousStatusHistory.parse(descriptor.getArgs());
        assertNotNull(spec);
        assertEquals("10001", spec.statusId());
        assertEquals(PreviousStatusHistory.Mode.ANY_PREVIOUS, spec.mode());
        assertTrue(spec.invert());
        assertEquals("class", descriptor.getType());
        assertEquals("", descriptor.getName());
        assertEquals(false, descriptor.isNegate());
    }
}
