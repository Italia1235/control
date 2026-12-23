package ru.rasulov.common.rest;

import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.jira.util.thread.JiraThreadLocalUtil;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.sal.api.ApplicationProperties;
import com.atlassian.sal.api.UrlMode;
import com.atlassian.sal.api.auth.LoginUriProvider;
import com.atlassian.sal.api.message.I18nResolver;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import com.atlassian.sal.api.websudo.WebSudoManager;
import com.atlassian.sal.api.xsrf.XsrfTokenAccessor;
import com.atlassian.sal.api.xsrf.XsrfTokenValidator;
import com.atlassian.templaterenderer.TemplateRenderer;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.applies.ApplyJournal;
import ru.rasulov.common.impl.applies.ApplyReader;
import ru.rasulov.common.impl.drafts.DraftArchive;
import ru.rasulov.common.impl.settings.ControlSettingsService;
import ru.rasulov.common.impl.tools.ChangeTools;
import ru.rasulov.common.impl.tools.McpServer;
import ru.rasulov.common.impl.tools.OperationRunner;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolCatalog;
import ru.rasulov.common.impl.tools.ToolProvider;
import ru.rasulov.common.impl.tools.ToolRegistry;
import ru.rasulov.common.impl.undo.JournalOperation;
import ru.rasulov.common.impl.undo.UndoTestFixture;
import ru.rasulov.common.web.AppliesAdminServlet;
import ru.rasulov.common.web.DraftsAdminServlet;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.Response;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ChangesResourceTest {

    private static final String BODY = "{\"dryRun\":true}";

    private ToolCall tool;
    private AdministratorGuard guard;
    private ChangesResource resource;

    @Before
    public void setUp() {
        tool = mock(ToolCall.class);
        when(tool.call(any())).thenReturn(Collections.singletonMap("ok", true));
        Map<String, ToolCall> tools = new HashMap<String, ToolCall>();
        for (String name : Arrays.asList("create_change_session", "list_change_sessions", "begin_change_set",
                "list_session_changes", "finish_change_set", "start_operation", "get_operation", "cancel_operation",
                "rollback_changes")) {
            tools.put(name, tool);
        }
        ChangeTools changes = mock(ChangeTools.class);
        when(changes.tools()).thenReturn(tools);
        ApplicationProperties properties = mock(ApplicationProperties.class);
        when(properties.getBaseUrl(UrlMode.CANONICAL)).thenReturn("https://jira.example.com/jira");
        guard = mock(AdministratorGuard.class);
        resource = new ChangesResource(changes, new BearerGate(properties), guard);
    }

    /** Every endpoint of the resource, called with the given request headers. */
    private List<Consumer<HttpHeaders>> endpoints() {
        return Arrays.<Consumer<HttpHeaders>>asList(
                h -> resource.createSession(h),
                h -> resource.sessions(h),
                h -> resource.beginSet(h, "s"),
                h -> resource.changes(h, "s"),
                h -> resource.finishSet(h, "c"),
                h -> resource.start(h, BODY),
                h -> resource.operation(h, "o"),
                h -> resource.cancel(h, "o", "{\"rollback\":false}"),
                h -> resource.rollback(h, BODY));
    }

    private static HttpHeaders headers(String authorization, String origin) {
        HttpHeaders headers = mock(HttpHeaders.class);
        if (authorization != null) {
            when(headers.getRequestHeader(HttpHeaders.AUTHORIZATION)).thenReturn(Collections.singletonList(authorization));
        }
        if (origin != null) when(headers.getRequestHeader("Origin")).thenReturn(Collections.singletonList(origin));
        return headers;
    }

    @Test
    public void aSessionCookieOrBasicRequestIs401OnEveryEndpointAndNeverReachesATool() {
        for (String authorization : new String[] {null, "Basic YWRtaW46YWRtaW4="}) {
            for (Consumer<HttpHeaders> endpoint : endpoints()) {
                try {
                    endpoint.accept(headers(authorization, null));
                    fail(String.valueOf(authorization));
                } catch (AccessException e) {
                    assertEquals(Response.Status.UNAUTHORIZED, ServiceExceptionMapper.statusOf(e));
                }
            }
        }
        verifyNoInteractions(tool);
    }

    @Test
    public void aForeignOriginIs403OnEveryEndpointEvenWithBearer() {
        for (Consumer<HttpHeaders> endpoint : endpoints()) {
            try {
                endpoint.accept(headers("Bearer token", "https://evil.example"));
                fail();
            } catch (AccessException e) {
                assertEquals(Response.Status.FORBIDDEN, ServiceExceptionMapper.statusOf(e));
            }
        }
        verifyNoInteractions(tool);
    }

    @Test
    public void bearerReachesTheToolOnEveryEndpoint() {
        for (Consumer<HttpHeaders> endpoint : endpoints()) endpoint.accept(headers("Bearer token", null));
        verify(tool, times(9)).call(any());
    }

    @Test
    public void excludedAdministratorWithMalformedJsonInStartGets403Not400AndNeverCallsTool() {
        when(guard.requireAdministrator()).thenThrow(
                new AccessException("Доступ запрещён: пользователь нет в белом списке Control.", false));
        ServiceExceptionMapper mapper = new ServiceExceptionMapper();
        try {
            resource.start(headers("Bearer token", "https://jira.example.com"), "{not-valid-json");
            fail("Expected AccessException before JSON parsing");
        } catch (AccessException e) {
            Response mapped = mapper.toResponse(e);
            assertEquals(Response.Status.FORBIDDEN.getStatusCode(), mapped.getStatus());
            assertTrue(e.getMessage().contains("белом списке Control"));
        }
        verifyNoInteractions(tool);
    }

    @Test
    public void ac2HttpSmokeAcrossMcpRestServletsAndPreIssuedPlanStartRefusal() throws Exception {
        AtomicReference<Object> storedPolicy = new AtomicReference<>(null);
        PluginSettings pluginSettings = mock(PluginSettings.class);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenAnswer(inv -> storedPolicy.get());
        PluginSettingsFactory settingsFactory = mock(PluginSettingsFactory.class);
        when(settingsFactory.createGlobalSettings()).thenReturn(pluginSettings);

        GlobalPermissionManager permissions = mock(GlobalPermissionManager.class);
        JiraAuthenticationContext auth = mock(JiraAuthenticationContext.class);
        ApplicationUser listedAdmin = activeAdmin("JIRAUSER1", "admin1", permissions, false);
        ApplicationUser secondAdmin = activeAdmin("JIRAUSER2", "sysadmin2", permissions, true);
        when(auth.getLoggedInUser()).thenReturn(secondAdmin);

        ControlSettingsService settingsService = new ControlSettingsService(
                settingsFactory, permissions, mock(GroupManager.class), mock(UserManager.class), mock(AvatarService.class));
        AdministratorGuard realGuard = new AdministratorGuard(auth, permissions, settingsService);
        ServiceExceptionMapper mapper = new ServiceExceptionMapper();

        ApplicationProperties properties = mock(ApplicationProperties.class);
        when(properties.getBaseUrl(UrlMode.CANONICAL)).thenReturn("https://jira.example.com/jira");
        BearerGate bearerGate = new BearerGate(properties);

        AtomicInteger actionCalls = new AtomicInteger(0);
        try (UndoTestFixture db = UndoTestFixture.create("JIRAUSER2")) {
            ToolCatalog catalog = new ToolCatalog(mock(PluginAccessor.class));
            AtomicReference<ToolRegistry> registryRef = new AtomicReference<>();
            OperationRunner runner = new OperationRunner(
                    db.journal, realGuard, registryRef::get, catalog,
                    auth, mock(JiraThreadLocalUtil.class), db.plans, mock(ApplyJournal.class));
            try {
                ChangeTools changeTools = new ChangeTools(db.journal, realGuard, runner, db.plans, mock(ApplyJournal.class));
                ToolProvider actionProvider = () -> {
                    Map<String, ToolCall> map = new HashMap<>();
                    map.put("create_screen", args -> {
                        actionCalls.incrementAndGet();
                        return Collections.singletonMap("status", "CREATED");
                    });
                    return map;
                };
                ToolRegistry registry = new ToolRegistry(Arrays.asList(changeTools, actionProvider));
                registryRef.set(registry);

                McpServer mcpServer = new McpServer(realGuard, catalog, registry);
                McpResource mcpResource = new McpResource(mcpServer, bearerGate);
                ChangesResource realChanges = new ChangesResource(changeTools, bearerGate, realGuard);

                ApplyReader applyReader = mock(ApplyReader.class);
                when(applyReader.list(any())).thenReturn(Collections.singletonMap("items", Collections.emptyList()));
                when(applyReader.facets()).thenReturn(Collections.singletonMap("actors", Collections.emptyList()));
                AppliesResource appliesResource = new AppliesResource(realGuard, applyReader);

                WebSudoManager webSudo = mock(WebSudoManager.class);
                when(webSudo.canExecuteRequest(any(HttpServletRequest.class))).thenReturn(true);
                LoginUriProvider loginUris = mock(LoginUriProvider.class);
                when(loginUris.getLoginUri(any(URI.class))).thenReturn(URI.create("https://jira.example.com/jira/login.jsp"));
                TemplateRenderer renderer = mock(TemplateRenderer.class);
                I18nResolver i18n = mock(I18nResolver.class);
                when(i18n.getText(anyString())).thenAnswer(inv -> inv.getArgument(0));
                when(i18n.getText(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
                AppliesAdminServlet appliesServlet = new AppliesAdminServlet(
                        realGuard, webSudo, loginUris, renderer, properties, i18n);

                XsrfTokenAccessor xsrfAccessor = mock(XsrfTokenAccessor.class);
                when(xsrfAccessor.getXsrfToken(any(), any(), anyBoolean())).thenReturn("xsrf-tok");
                XsrfTokenValidator xsrfValidator = mock(XsrfTokenValidator.class);
                when(xsrfValidator.getXsrfParameterName()).thenReturn("atl_token");
                when(xsrfValidator.validateFormEncodedToken(any())).thenReturn(true);
                DraftArchive draftArchive = mock(DraftArchive.class);
                DraftsAdminServlet draftsServlet = new DraftsAdminServlet(
                        realGuard, webSudo, loginUris, xsrfAccessor, xsrfValidator, renderer, i18n, draftArchive);

                // Phase 1: whitelist disabled -> secondAdmin (sysadmin2) succeeds on all surfaces and obtains a preview plan
                Response mcpInit = mcpResource.post("Bearer token", null, null,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
                assertEquals(200, mcpInit.getStatus());
                String sessionId = (String) mcpInit.getMetadata().getFirst(McpResource.SESSION_HEADER);
                assertNotNull(sessionId);

                Response mcpReuse = mcpResource.post("Bearer token", null, sessionId,
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
                assertEquals(200, mcpReuse.getStatus());

                assertNotNull(realChanges.sessions(headers("Bearer token", null)));
                assertNotNull(appliesResource.list(null, null, null, null, null, null, null, null));
                assertNotNull(appliesResource.facets());

                HttpServletResponse appliesGetResp = servletResponse();
                appliesServlet.service(servletRequest("GET", "/plugins/servlet/control/applies", null), appliesGetResp);
                verify(renderer).render(eq("templates/applies.vm"), anyMap(), any());

                HttpServletResponse draftsGetResp = servletResponse();
                draftsServlet.service(servletRequest("GET", "/plugins/servlet/control/drafts", null), draftsGetResp);
                verify(renderer).render(eq("templates/drafts.vm"), anyMap(), any());

                HttpServletResponse draftsPostResp = servletResponse();
                draftsServlet.service(servletRequest("POST", "/plugins/servlet/control/drafts", "enable"), draftsPostResp);
                verify(draftArchive).setEnabled(true);

                // Issue a valid local preview plan for secondAdmin before exclusion
                String planId = db.plans.issue("create_screen", "JIRAUSER2", "{}", "fp").getId();

                // Phase 2: enable whitelist excluding secondAdmin (even though secondAdmin is SYSTEM_ADMIN)
                storedPolicy.set("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");
                clearInvocations(applyReader, renderer, draftArchive);

                // MCP with reused session -> 403
                assertForbiddenWithoutListDisclosure(mapper, () -> mcpResource.post(
                        "Bearer token", null, sessionId, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}"));

                // MCP start_operation with previously obtained valid plan -> 403, no operation, no action call
                String startMcpBody = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"start_operation\",\"arguments\":{"
                        + "\"toolName\":\"create_screen\",\"arguments\":{\"dryRun\":false,\"planId\":\"" + planId + "\"}}}}";
                assertForbiddenWithoutListDisclosure(mapper, () -> mcpResource.post(
                        "Bearer token", null, sessionId, startMcpBody));

                // REST /changes/sessions -> 403
                assertForbiddenWithoutListDisclosure(mapper, () -> realChanges.sessions(headers("Bearer token", null)));

                // REST POST /changes/operations with previously obtained valid plan -> 403, no operation, no action call
                String startRestBody = "{\"toolName\":\"create_screen\",\"arguments\":{\"dryRun\":false,\"planId\":\"" + planId + "\"}}";
                assertForbiddenWithoutListDisclosure(mapper, () -> realChanges.start(headers("Bearer token", null), startRestBody));

                assertEquals(0, actionCalls.get());
                assertEquals(0, db.entityManager.count(JournalOperation.class));

                // REST /applies and /applies/facets -> 403, no reader call
                assertForbiddenWithoutListDisclosure(mapper, () -> appliesResource.list(null, null, null, null, null, null, null, null));
                assertForbiddenWithoutListDisclosure(mapper, appliesResource::facets);
                verifyNoInteractions(applyReader);

                // Admin pages GET /applies, GET /drafts, POST /drafts -> 403, no render or archive mutation
                HttpServletResponse deniedAppliesResp = servletResponse();
                appliesServlet.service(servletRequest("GET", "/plugins/servlet/control/applies", null), deniedAppliesResp);
                verify(deniedAppliesResp).sendError(HttpServletResponse.SC_FORBIDDEN);

                HttpServletResponse deniedDraftsGetResp = servletResponse();
                draftsServlet.service(servletRequest("GET", "/plugins/servlet/control/drafts", null), deniedDraftsGetResp);
                verify(deniedDraftsGetResp).sendError(HttpServletResponse.SC_FORBIDDEN);

                HttpServletResponse deniedDraftsPostResp = servletResponse();
                draftsServlet.service(servletRequest("POST", "/plugins/servlet/control/drafts", "disable"), deniedDraftsPostResp);
                verify(deniedDraftsPostResp).sendError(HttpServletResponse.SC_FORBIDDEN);

                verifyNoInteractions(renderer, draftArchive);

                // Phase 3: positive control — the exact same REST start payload and MCP start_operation succeed when allowed
                storedPolicy.set("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\",\"JIRAUSER2\"]}");
                Object restStarted = realChanges.start(headers("Bearer token", null), startRestBody);
                assertTrue("Expected Map response from REST start, got: " + restStarted, restStarted instanceof Map);
                assertNotNull(((Map<?, ?>) restStarted).get("operationId"));
                assertEquals(1, actionCalls.get());
                assertEquals(1, db.entityManager.count(JournalOperation.class));

                String planIdMcp = db.plans.issue("create_screen", "JIRAUSER2", "{}", "fp-mcp").getId();
                String startMcpPositiveBody = "{\"jsonrpc\":\"2.0\",\"id\":40,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"start_operation\",\"arguments\":{"
                        + "\"toolName\":\"create_screen\",\"arguments\":{\"dryRun\":false,\"planId\":\"" + planIdMcp + "\"}}}}";
                Response mcpStarted = mcpResource.post("Bearer token", null, sessionId, startMcpPositiveBody);
                assertEquals(200, mcpStarted.getStatus());
                String mcpStartedJson = String.valueOf(mcpStarted.getEntity());
                assertFalse("Expected MCP start_operation positive control to succeed, got: " + mcpStartedJson,
                        mcpStartedJson.contains("\"isError\":true"));
                assertTrue("Expected operationId in MCP start_operation result, got: " + mcpStartedJson,
                        mcpStartedJson.contains("operationId"));
                assertEquals(2, actionCalls.get());
                assertEquals(2, db.entityManager.count(JournalOperation.class));

                // Whitelisted admin still succeeds while whitelist is enabled
                storedPolicy.set("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");
                when(auth.getLoggedInUser()).thenReturn(listedAdmin);
                db.currentActor.set(listedAdmin);
                assertEquals(200, mcpResource.post("Bearer token", null, sessionId,
                        "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}").getStatus());
                assertNotNull(realChanges.sessions(headers("Bearer token", null)));
                assertNotNull(appliesResource.facets());

                // Transport failures preserved for allowed admin
                assertStatus(mapper, Response.Status.UNAUTHORIZED, () -> mcpResource.post(
                        null, null, sessionId, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"ping\"}"));
                assertStatus(mapper, Response.Status.FORBIDDEN, () -> mcpResource.post(
                        "Bearer token", "https://evil.example", sessionId, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}"));
                assertStatus(mapper, Response.Status.UNAUTHORIZED, () -> realChanges.sessions(headers(null, null)));
                assertStatus(mapper, Response.Status.FORBIDDEN, () -> realChanges.sessions(headers("Bearer token", "https://evil.example")));

                // Phase 4: anonymous gets 401 on API and redirect to Jira login on pages
                when(auth.getLoggedInUser()).thenReturn(null);
                assertStatus(mapper, Response.Status.UNAUTHORIZED, () -> mcpResource.post(
                        "Bearer token", null, sessionId, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ping\"}"));
                assertStatus(mapper, Response.Status.UNAUTHORIZED, () -> realChanges.sessions(headers("Bearer token", null)));
                assertStatus(mapper, Response.Status.UNAUTHORIZED, appliesResource::facets);

                HttpServletResponse anonAppliesResp = servletResponse();
                appliesServlet.service(servletRequest("GET", "/plugins/servlet/control/applies", null), anonAppliesResp);
                verify(anonAppliesResp).sendRedirect("https://jira.example.com/jira/login.jsp");

                HttpServletResponse anonDraftsResp = servletResponse();
                draftsServlet.service(servletRequest("GET", "/plugins/servlet/control/drafts", null), anonDraftsResp);
                verify(anonDraftsResp).sendRedirect("https://jira.example.com/jira/login.jsp");
            } finally {
                runner.destroy();
            }
        }
    }

    private static ApplicationUser activeAdmin(String key, String name, GlobalPermissionManager permissions, boolean sysAdmin) {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getKey()).thenReturn(key);
        when(user.getName()).thenReturn(name);
        when(user.getDisplayName()).thenReturn(name);
        when(user.isActive()).thenReturn(true);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, user)).thenReturn(true);
        when(permissions.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, user)).thenReturn(sysAdmin);
        return user;
    }

    private static HttpServletRequest servletRequest(String method, String path, String action) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn(method);
        when(req.getContextPath()).thenReturn("/jira");
        when(req.getRequestURI()).thenReturn("/jira" + path);
        when(req.getRequestURL()).thenReturn(new StringBuffer("https://jira.example.com/jira" + path));
        if (action != null) {
            when(req.getParameter("action")).thenReturn(action);
        }
        return req;
    }

    private static HttpServletResponse servletResponse() throws Exception {
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(resp.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        return resp;
    }

    @SuppressWarnings("unchecked")
    private static void assertForbiddenWithoutListDisclosure(ServiceExceptionMapper mapper, Runnable call) {
        try {
            call.run();
            fail("Expected AccessException (HTTP 403)");
        } catch (AccessException e) {
            Response mapped = mapper.toResponse(e);
            assertEquals(Response.Status.FORBIDDEN.getStatusCode(), mapped.getStatus());
            Map<String, Object> entity = (Map<String, Object>) mapped.getEntity();
            String message = String.valueOf(entity.get("message"));
            assertTrue("Expected whitelist reason in message, got: " + message,
                    message.contains("нет в белом списке Control"));
            assertFalse("Message must not disclose whitelist members: " + message, message.contains("JIRAUSER1"));
            assertFalse("Message must not disclose whitelist members: " + message, message.contains("admin1"));
        }
    }

    private static void assertStatus(ServiceExceptionMapper mapper, Response.Status expected, Runnable call) {
        try {
            call.run();
            fail("Expected AccessException (" + expected.getStatusCode() + ")");
        } catch (AccessException e) {
            Response mapped = mapper.toResponse(e);
            assertEquals(expected.getStatusCode(), mapped.getStatus());
        }
    }
}
