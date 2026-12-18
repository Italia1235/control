package ru.rasulov.common.rest;

import com.atlassian.sal.api.ApplicationProperties;
import com.atlassian.sal.api.UrlMode;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.tools.McpServer;

import javax.ws.rs.core.Response;
import java.util.regex.Pattern;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class McpResourceTest {
    private static final String BODY = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";

    private McpServer server;
    private McpResource resource;

    @Before
    public void setUp() {
        server = mock(McpServer.class);
        ApplicationProperties properties = mock(ApplicationProperties.class);
        when(properties.getBaseUrl(UrlMode.CANONICAL)).thenReturn("https://jira.example.com/jira");
        when(server.handle(eq(BODY), anyString())).thenReturn("{}");
        resource = new McpResource(server, new BearerGate(properties));
    }

    @Test
    public void withoutBearerTheRequestIs401AndNeverReachesTheServer() {
        for (String authorization : new String[] {null, "", "Basic YWRtaW46YWRtaW4=", "Bearer", "Bearer   ", "Bearerx abc"}) {
            try {
                resource.post(authorization, null, null, BODY);
                fail(String.valueOf(authorization));
            } catch (AccessException e) {
                assertEquals(Response.Status.UNAUTHORIZED, ServiceExceptionMapper.statusOf(e));
            }
        }
        verifyNoInteractions(server);
    }

    @Test
    public void ac9_aRefusedRequestNeverReachesTheServerWhateverTheSession() {
        try {
            resource.post(null, null, "abc", BODY);
            fail();
        } catch (AccessException e) {
            assertEquals(Response.Status.UNAUTHORIZED, ServiceExceptionMapper.statusOf(e));
        }
        verifyNoInteractions(server);
    }

    @Test
    public void aForeignOriginIs403EvenWithBearerAndNeverReachesTheServer() {
        for (String origin : new String[] {"https://evil.example", "null", "http://jira.example.com",
                "https://jira.example.com:8443", "https://jira.example.com.evil.example", "not a url"}) {
            try {
                resource.post("Bearer token", origin, null, BODY);
                fail(origin);
            } catch (AccessException e) {
                assertEquals(Response.Status.FORBIDDEN, ServiceExceptionMapper.statusOf(e));
            }
        }
        verifyNoInteractions(server);
    }

    @Test
    public void bearerWithoutOriginOrWithTheBaseUrlOriginIsHandled() {
        for (String origin : new String[] {null, "https://jira.example.com", "HTTPS://JIRA.example.com:443"}) {
            assertEquals(200, resource.post("bearer token", origin, null, BODY).getStatus());
        }
        verify(server, times(3)).handle(eq(BODY), anyString());
    }

    private static void assertNotEquals(String unexpected, String actual) {
        assertFalse("must differ: " + actual, unexpected.equals(actual));
    }

    private static final Pattern UUID_RE =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    @Test
    public void ac9_withoutASessionHeaderTheServerIssuesOneAndPassesItOn() {
        Response first = resource.post("Bearer TOKEN-MARKER-4", null, null, BODY);
        Response second = resource.post("Bearer TOKEN-MARKER-4", null, null, BODY);

        String firstSession = (String) first.getMetadata().getFirst("Mcp-Session-Id");
        String secondSession = (String) second.getMetadata().getFirst("Mcp-Session-Id");
        assertEquals(200, first.getStatus());
        assertTrue(String.valueOf(firstSession), UUID_RE.matcher(String.valueOf(firstSession)).matches());
        assertTrue(String.valueOf(secondSession), UUID_RE.matcher(String.valueOf(secondSession)).matches());
        assertNotEquals(firstSession, secondSession);
        ArgumentCaptor<String> passed = ArgumentCaptor.forClass(String.class);
        verify(server, times(2)).handle(eq(BODY), passed.capture());
        assertEquals(firstSession, passed.getAllValues().get(0));
        assertEquals(secondSession, passed.getAllValues().get(1));
        assertFalse(passed.getAllValues().toString().contains("TOKEN-MARKER-4"));
    }

    @Test
    public void ac9_aNotificationIs202AndStillGetsTheSessionHeader() {
        String notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
        when(server.handle(eq(notification), anyString())).thenReturn(null);

        Response response = resource.post("Bearer token", null, null, notification);

        assertEquals(202, response.getStatus());
        String session = (String) response.getMetadata().getFirst("Mcp-Session-Id");
        assertTrue(String.valueOf(session), UUID_RE.matcher(String.valueOf(session)).matches());
        verify(server).handle(notification, session);
    }

    @Test
    public void ac9_aSessionHeaderOfTheClientIsPassedAsItIsAndNotIssuedAgain() {
        Response response = resource.post("Bearer token", null, "abc", BODY);

        assertEquals(200, response.getStatus());
        assertNull(response.getMetadata().getFirst("Mcp-Session-Id"));
        verify(server).handle(BODY, "abc");
    }
}
