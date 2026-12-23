package ru.rasulov.common.web;

import com.atlassian.jira.avatar.Avatar;
import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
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
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.settings.ControlSettingsService;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import com.atlassian.crowd.embedded.api.Group;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class SettingsAdminServletTest {

    private static final String PAGE_URL = "https://jira.example/jira/plugins/servlet/control/settings";

    private JiraAuthenticationContext auth;
    private GlobalPermissionManager permissions;
    private PluginSettingsFactory settingsFactory;
    private PluginSettings pluginSettings;
    private GroupManager groupManager;
    private UserManager userManager;
    private AvatarService avatarService;
    private FieldScreenManager fieldScreenManager;
    private ControlSettingsService settingsService;
    private AdministratorGuard guard;
    private WebSudoManager webSudo;
    private LoginUriProvider loginUris;
    private XsrfTokenAccessor tokens;
    private XsrfTokenValidator validator;
    private TemplateRenderer renderer;
    private ApplicationProperties appProperties;
    private I18nResolver i18n;
    private SettingsAdminServlet servlet;

    private HttpServletRequest request;
    private HttpServletResponse response;
    private StringWriter body;
    private Map<String, Object> salStore;

    private ApplicationUser sysAdminOutside;
    private ApplicationUser regularAdminInside;

    @Before
    public void setUp() throws Exception {
        auth = mock(JiraAuthenticationContext.class);
        permissions = mock(GlobalPermissionManager.class);
        settingsFactory = mock(PluginSettingsFactory.class);
        pluginSettings = mock(PluginSettings.class);
        groupManager = mock(GroupManager.class);
        userManager = mock(UserManager.class);
        avatarService = mock(AvatarService.class);
        fieldScreenManager = mock(FieldScreenManager.class);
        salStore = new HashMap<>();
        when(settingsFactory.createGlobalSettings()).thenReturn(pluginSettings);
        when(pluginSettings.get(any(String.class)))
                .thenAnswer(inv -> salStore.get(inv.getArgument(0)));
        when(pluginSettings.put(any(String.class), any()))
                .thenAnswer(inv -> salStore.put(inv.getArgument(0), inv.getArgument(1)));
        when(pluginSettings.remove(any(String.class)))
                .thenAnswer(inv -> salStore.remove(inv.getArgument(0)));
        when(avatarService.getAvatarURL(any(), any(ApplicationUser.class), any(Avatar.Size.class)))
                .thenReturn(URI.create("/jira/secure/useravatar?size=small"));

        settingsService = new ControlSettingsService(
                settingsFactory, permissions, groupManager, userManager, avatarService, fieldScreenManager);
        guard = new AdministratorGuard(auth, permissions, settingsService);

        webSudo = mock(WebSudoManager.class);
        loginUris = mock(LoginUriProvider.class);
        tokens = mock(XsrfTokenAccessor.class);
        validator = mock(XsrfTokenValidator.class);
        renderer = mock(TemplateRenderer.class);
        appProperties = mock(ApplicationProperties.class);
        i18n = mock(I18nResolver.class);

        when(webSudo.canExecuteRequest(any())).thenReturn(true);
        when(validator.validateFormEncodedToken(any())).thenReturn(true);
        when(validator.getXsrfParameterName()).thenReturn("atl_token");
        when(tokens.getXsrfToken(any(), any(), eq(true))).thenReturn("xsrf-tok");
        when(appProperties.getBaseUrl(UrlMode.CANONICAL)).thenReturn("https://jira.example/jira");
        when(loginUris.getLoginUri(any())).thenReturn(URI.create("/jira/login.jsp"));
        when(i18n.getText(any(String.class))).thenAnswer(inv -> inv.getArgument(0));

        servlet = new SettingsAdminServlet(
                guard, settingsService, webSudo, loginUris, tokens, validator, renderer, appProperties, i18n);

        sysAdminOutside = mockUser("KSYS", "sysadmin", "Sys <Admin>", true, true, true);
        regularAdminInside = mockUser("KADMIN", "admin1", "Regular Admin", true, true, false);
        salStore.put(ControlSettingsService.STORAGE_KEY, "{\"v\":1,\"enabled\":true,\"keys\":[\"KADMIN\"]}");

        newRequest();
    }

    private void newRequest() throws Exception {
        request = mock(HttpServletRequest.class);
        response = mock(HttpServletResponse.class);
        body = new StringWriter();
        when(request.getContextPath()).thenReturn("/jira");
        when(request.getRequestURL()).thenReturn(new StringBuffer(PAGE_URL));
        when(request.getHeaders("Origin")).thenAnswer(inv -> Collections.emptyEnumeration());
        when(response.getWriter()).thenReturn(new PrintWriter(body));
    }

    private void setOrigins(String... origins) {
        List<String> list = Arrays.asList(origins);
        when(request.getHeaders("Origin")).thenAnswer(inv -> Collections.enumeration(list));
        when(request.getHeader("Origin")).thenReturn(list.isEmpty() ? null : list.get(0));
    }

    private ApplicationUser mockUser(String key, String username, String displayName,
                                     boolean active, boolean admin, boolean sysAdmin) {
        ApplicationUser u = mock(ApplicationUser.class);
        when(u.getKey()).thenReturn(key);
        when(u.getName()).thenReturn(username);
        when(u.getDisplayName()).thenReturn(displayName);
        when(u.isActive()).thenReturn(active);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, u)).thenReturn(admin);
        when(permissions.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, u)).thenReturn(sysAdmin);
        when(userManager.getUserByKey(key)).thenReturn(u);
        return u;
    }

    // --- AC-3: Access control, WebSudo, XSRF, Origin, Cache-Control ---

    @Test
    public void anonymousIsRedirectedToLoginOnGetSearchAndPost() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(null);

        servlet.doGet(request, response);
        verify(response).sendRedirect("/jira/login.jsp");

        newRequest();
        when(request.getParameter("q")).thenReturn("admin");
        servlet.doGet(request, response);
        verify(response).sendRedirect("/jira/login.jsp");

        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/login.jsp");

        verify(pluginSettings, never()).put(any(), any());
        verifyNoInteractions(renderer);
    }

    @Test
    public void regularAdminEvenInsideWhitelistGets403OnGetSearchAndPostWithoutLeakingOrWriting() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(regularAdminInside);

        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        newRequest();
        when(request.getParameter("q")).thenReturn("");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        verify(pluginSettings, never()).put(any(), any());
        verifyNoInteractions(renderer);
    }

    @Test
    public void expiredWebSudoBlocksGetSearchAndPost() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(webSudo.canExecuteRequest(any())).thenReturn(false);

        servlet.doGet(request, response);
        verify(webSudo).enforceWebSudoProtection(request, response);

        newRequest();
        when(request.getParameter("q")).thenReturn("a");
        servlet.doGet(request, response);
        verify(webSudo).enforceWebSudoProtection(request, response);

        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(webSudo).enforceWebSudoProtection(request, response);

        verify(pluginSettings, never()).put(any(), any());
        verifyNoInteractions(renderer);
    }

    @Test
    public void postRejectsMissingOrInvalidXsrfAndForeignOriginEvenWithValidToken() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});

        // Missing/invalid XSRF token (no Origin)
        when(validator.validateFormEncodedToken(any())).thenReturn(false);
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        // Foreign Origin with valid XSRF token
        newRequest();
        when(validator.validateFormEncodedToken(any())).thenReturn(true);
        setOrigins("https://evil.example");
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        // Malformed Origin with valid XSRF token
        newRequest();
        setOrigins("null");
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void getPageAndSearchRejectForeignOrMalformedOriginWith403BeforeReadingData() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        clearInvocations(pluginSettings, groupManager, renderer);

        // GET page with foreign Origin
        setOrigins("https://evil.example");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        // GET page with malformed Origin ("null")
        newRequest();
        setOrigins("null");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

        // GET search with foreign Origin
        newRequest();
        when(request.getParameter("q")).thenReturn("admin");
        setOrigins("https://evil.example");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertEquals("", body.toString());

        // GET search with malformed Origin
        newRequest();
        when(request.getParameter("q")).thenReturn("");
        setOrigins("not a url");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertEquals("", body.toString());

        verify(pluginSettings, never()).get(any());
        verify(pluginSettings, never()).put(any(), any());
        verifyNoInteractions(groupManager, renderer);
    }

    @Test
    public void multipleOrCombinedOriginHeadersAreRejectedWith403BeforeReadingOrWritingOnGetSearchAndPost() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(validator.validateFormEncodedToken(any())).thenReturn(true);
        clearInvocations(pluginSettings, groupManager, renderer);

        String[][] invalidCases = new String[][] {
                {"https://jira.example", "https://evil.example"},
                {"https://jira.example", "https://jira.example"},
                {"https://jira.example, https://evil.example"},
                {"https://jira.example,https://evil.example"},
                {"https://jira.example https://evil.example"}
        };

        for (String[] origins : invalidCases) {
            // GET page
            newRequest();
            setOrigins(origins);
            servlet.doGet(request, response);
            verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
            assertEquals("", body.toString());

            // GET search
            newRequest();
            when(request.getParameter("q")).thenReturn("admin");
            setOrigins(origins);
            servlet.doGet(request, response);
            verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
            assertEquals("", body.toString());

            // POST with valid XSRF token
            newRequest();
            setOrigins(origins);
            when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
            servlet.doPost(request, response);
            verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        }

        verify(pluginSettings, never()).get(any());
        verify(pluginSettings, never()).put(any(), any());
        verifyNoInteractions(groupManager, renderer);
    }

    @Test
    public void absentOrSingleValidOriginAllowsGetPageSearchAndPost() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(validator.validateFormEncodedToken(any())).thenReturn(true);
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER)).thenReturn(Collections.emptyList());
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN)).thenReturn(Collections.emptyList());

        String[][] allowedCases = new String[][] {
                {},
                {"https://jira.example"}
        };

        for (String[] origins : allowedCases) {
            // GET page
            newRequest();
            setOrigins(origins);
            servlet.doGet(request, response);
            verify(response, never()).sendError(anyInt());
            verify(response, never()).sendError(anyInt(), any());
            verify(response).setHeader("Cache-Control", "no-store");

            // GET search
            newRequest();
            when(request.getParameter("q")).thenReturn("");
            setOrigins(origins);
            servlet.doGet(request, response);
            verify(response, never()).sendError(anyInt());
            verify(response, never()).sendError(anyInt(), any());
            verify(response).setHeader("Cache-Control", "no-store");
            assertTrue(body.toString().contains("\"results\""));

            // POST with valid XSRF token
            newRequest();
            setOrigins(origins);
            when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
            when(request.getParameterValues("keys")).thenReturn(new String[] {"KADMIN"});
            servlet.doPost(request, response);
            verify(response).sendRedirect("/jira" + SettingsAdminServlet.PATH + "?saved=1");
        }
    }

    // --- AC-3 & AC-4: SysAdmin outside list can open page, search, and see escaped data ---

    @Test
    @SuppressWarnings("unchecked")
    public void sysAdminOutsideWhitelistOpensPageWithNoStoreAndEscapedHtmlWithoutMutatingState() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        salStore.put(ControlSettingsService.STORAGE_KEY, "{\"v\":1,\"enabled\":true,\"keys\":[\"KSYS\"]}");

        servlet.doGet(request, response);

        verify(response).setHeader("Cache-Control", "no-store");
        ArgumentCaptor<Map> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), ctxCaptor.capture(), any(Writer.class));
        verify(pluginSettings, never()).put(any(), any());

        Map<String, Object> ctx = ctxCaptor.getValue();
        assertEquals(Boolean.TRUE, ctx.get("enabled"));
        assertFalse(String.valueOf(ctx).contains("<Admin>"));
    }

    @Test
    public void searchEndpointReturnsJsonWithNoStoreForSysAdmin() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(request.getParameter("q")).thenReturn("");
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER)).thenReturn(Collections.emptyList());
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN)).thenReturn(Collections.emptyList());

        servlet.doGet(request, response);

        verify(response).setHeader("Cache-Control", "no-store");
        verify(response).setContentType("application/json;charset=UTF-8");
        assertTrue("Expected JSON body, got: " + body, body.toString().trim().startsWith("{")
                || body.toString().trim().startsWith("["));
        verifyNoInteractions(renderer);
    }

    // --- AC-5: Save validation, ambiguous mode, corrupted replacement, SAL read failure ---

    @Test
    public void postRejectsAmbiguousModeAndInvalidEnabledKeysWithLocalized400WithoutWriting() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);

        // Missing enabled -> localized ambiguousMode
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.ambiguousMode");

        // Ambiguous enabled -> localized ambiguousMode
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true", "false"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.ambiguousMode");

        // Enabled with empty key set -> localized emptyKeys
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.emptyKeys");

        // Enabled without self -> localized selfRequired
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KADMIN"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.selfRequired");

        // Enabled with invalid/unknown key -> localized invalidUser
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KSYS", "UNKNOWN_KEY"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.invalidUser");

        // Enabled with blank key -> localized invalidUser
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KSYS", "   "});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.invalidUser");

        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void revocationBetweenSearchAndPostRejectsEnabledSaveWithLocalized400AndCleansDisabledSave() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        ApplicationUser candidate = mockUser("KREVOKED", "revoked_admin", "Revoked Admin", true, true, false);
        Group adminsGroup = mock(Group.class);
        when(adminsGroup.getName()).thenReturn("jira-administrators");
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER))
                .thenReturn(Collections.singletonList(adminsGroup));
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN))
                .thenReturn(Collections.emptyList());
        when(groupManager.getUsersInGroup("jira-administrators", Boolean.FALSE))
                .thenReturn(Collections.singletonList(candidate));

        // 1. Search sees the candidate as valid
        when(request.getParameter("q")).thenReturn("revoked");
        servlet.doGet(request, response);
        JsonNode results = new ObjectMapper().readTree(body.toString()).get("results");
        assertEquals(1, results.size());
        assertEquals("KREVOKED", results.get(0).get("key").asText());
        assertTrue(results.get(0).get("valid").asBoolean());

        // 2. Candidate loses ADMINISTER between search and POST
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, candidate)).thenReturn(false);

        // 3. Enabled POST rejects with localized invalidUser without writing
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KSYS", "KREVOKED"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.error.invalidUser");
        verify(pluginSettings, never()).put(any(), any());

        // 4. Disabled POST strips the revoked candidate and saves cleanly
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KSYS", "KREVOKED"});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira" + SettingsAdminServlet.PATH + "?saved=1");
        ControlSettingsService.PolicySnapshot saved = settingsService.readPolicy();
        assertFalse(saved.enabled());
        assertEquals(Collections.singletonList("KSYS"), saved.keys());
    }

    @Test
    public void sysAdminOutsideListCanReplaceCorruptedPolicyAndCannotWriteWhenSalReadFails() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        salStore.put(ControlSettingsService.STORAGE_KEY, "{corrupted");

        // Valid replacement succeeds
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"true"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KSYS"});
        servlet.doPost(request, response);

        verify(response).sendRedirect(contains(SettingsAdminServlet.PATH));
        assertTrue(settingsService.readPolicy().isAllowed("KSYS"));

        // Direct POST when SAL read fails must not write and must not redirect
        newRequest();
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("SAL down"));
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);

        verify(response, never()).sendRedirect(any());
        verify(response).sendError(anyInt(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void corruptedPageShowsWarningWithoutFakeDisabledAndUnavailableHidesForm() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        salStore.put(ControlSettingsService.STORAGE_KEY, "{corrupted");

        servlet.doGet(request, response);
        ArgumentCaptor<Map> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), ctxCaptor.capture(), any(Writer.class));
        Map<String, Object> ctx = ctxCaptor.getValue();
        assertEquals(Boolean.TRUE, ctx.get("corrupted"));
        assertEquals(Boolean.FALSE, ctx.get("unavailable"));
        assertEquals(Boolean.TRUE, ctx.get("canEdit"));
        assertEquals("CORRUPTED", ctx.get("status"));
        verify(pluginSettings, never()).put(any(), any());

        // Unavailable SAL read hides edit form
        newRequest();
        reset(renderer);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("SAL down"));
        servlet.doGet(request, response);
        ArgumentCaptor<Map> unavailCaptor = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), unavailCaptor.capture(), any(Writer.class));
        Map<String, Object> unavailableContext = unavailCaptor.getValue();
        assertEquals(Boolean.TRUE, unavailableContext.get("unavailable"));
        assertEquals(Boolean.FALSE, unavailableContext.get("canEdit"));
        assertEquals("UNAVAILABLE", unavailableContext.get("status"));
    }

    @Test
    public void postWithSameOriginAndValidTokenDisablesAndCleansInvalidAndDuplicateKeys() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        setOrigins("https://jira.example");
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        when(request.getParameterValues("keys")).thenReturn(new String[] {"KADMIN", "DELETED_KEY", "KADMIN"});

        servlet.doPost(request, response);

        verify(response).sendRedirect("/jira" + SettingsAdminServlet.PATH + "?saved=1");
        ControlSettingsService.PolicySnapshot saved = settingsService.readPolicy();
        assertEquals(ControlSettingsService.PolicyStatus.VALID, saved.status());
        assertFalse(saved.enabled());
        assertEquals(Collections.singletonList("KADMIN"), saved.keys());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void searchReturnsCandidateFieldsAndPageMarksInvalidSelectedWithEscaping() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        Group adminsGroup = mock(Group.class);
        when(adminsGroup.getName()).thenReturn("jira-administrators");
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER))
                .thenReturn(Collections.singletonList(adminsGroup));
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN))
                .thenReturn(Collections.emptyList());
        when(groupManager.getUsersInGroup("jira-administrators", Boolean.FALSE))
                .thenReturn(Collections.singletonList(sysAdminOutside));

        when(request.getParameter("q")).thenReturn("sys");
        servlet.doGet(request, response);

        JsonNode json = new ObjectMapper().readTree(body.toString());
        JsonNode results = json.get("results");
        assertNotNull(results);
        assertEquals(1, results.size());
        assertEquals("KSYS", results.get(0).get("key").asText());
        assertEquals("sysadmin", results.get(0).get("username").asText());
        assertEquals("Sys <Admin>", results.get(0).get("displayName").asText());
        assertEquals("/jira/secure/useravatar?size=small", results.get(0).get("avatarUrl").asText());
        assertTrue(results.get(0).get("valid").asBoolean());

        // Page render with an invalid/deleted key and HTML characters in user fields
        newRequest();
        reset(renderer);
        ApplicationUser xssUser = mockUser("KXSS", "xss<user>", "<script>alert(1)</script>", false, true, false);
        salStore.put(ControlSettingsService.STORAGE_KEY, "{\"v\":1,\"enabled\":false,\"keys\":[\"KXSS\",\"MISSING\"]}");
        servlet.doGet(request, response);

        ArgumentCaptor<Map> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), ctxCaptor.capture(), any(Writer.class));
        Map<String, Object> ctx = ctxCaptor.getValue();
        String ctxDump = String.valueOf(ctx);
        assertFalse("Unescaped <script> leaked into Velocity context", ctxDump.contains("<script>"));
        assertFalse("Unescaped <user> leaked into Velocity context", ctxDump.contains("<user>"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) ctx.get("selectedItems");
        assertEquals(2, items.size());
        assertEquals(Boolean.FALSE, items.get(0).get("valid"));
        assertEquals(Boolean.FALSE, items.get(1).get("valid"));
        assertNotNull(xssUser);
    }

    @Test
    public void descriptorDefinesSettingsMenuServletWebResourcesAndI18nKeys() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        Document doc;
        try (InputStream in = Files.newInputStream(Paths.get("src/main/resources/atlassian-plugin.xml"))) {
            doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
        }

        Element appliesItem = findByKey(doc, "web-item", "control-applies-item");
        Element draftsItem = findByKey(doc, "web-item", "control-drafts-item");
        Element settingsItem = findByKey(doc, "web-item", "control-settings-item");
        assertNotNull(appliesItem);
        assertNotNull(draftsItem);
        assertNotNull(settingsItem);

        assertEquals("com.atlassian.jira.plugin.webfragment.conditions.UserIsAdminCondition",
                childAttr(appliesItem, "condition", "class"));
        assertEquals("com.atlassian.jira.plugin.webfragment.conditions.UserIsAdminCondition",
                childAttr(draftsItem, "condition", "class"));
        assertEquals("com.atlassian.jira.plugin.webfragment.conditions.UserIsSysAdminCondition",
                childAttr(settingsItem, "condition", "class"));
        assertEquals(SettingsAdminServlet.PATH, childText(settingsItem, "link"));

        Element settingsServlet = findByKey(doc, "servlet", "control-settings-servlet");
        assertNotNull(settingsServlet);
        assertEquals(SettingsAdminServlet.class.getName(), settingsServlet.getAttribute("class"));
        assertEquals("/control/settings", childText(settingsServlet, "url-pattern"));

        Element settingsRes = findByKey(doc, "web-resource", "control-settings-resources");
        assertNotNull(settingsRes);
        assertTrue(hasChildText(settingsRes, "dependency", "com.atlassian.auiplugin:aui-select2"));
        assertNotNull(cl.getResource("css/control-settings.css"));
        assertNotNull(cl.getResource("js/control-settings.js"));
        assertNotNull(cl.getResource("templates/settings.vm"));

        Properties props = new Properties();
        try (InputStream in = cl.getResourceAsStream("control.properties")) {
            assertNotNull("control.properties must be on classpath", in);
            props.load(in);
        }
        assertNotNull(props.getProperty("control.settings.title"));
        assertNotNull(props.getProperty("control.settings.enabled.label"));
        assertNotNull(props.getProperty("control.settings.corrupted.title"));
        assertNotNull(props.getProperty("control.settings.unavailable.title"));
    }

    private FieldScreen mockScreen(long id, String name) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(id);
        when(screen.getName()).thenReturn(name);
        when(fieldScreenManager.getFieldScreen(id)).thenReturn(screen);
        return screen;
    }

    // --- GH-66: comment_required screen section ---

    @Test
    @SuppressWarnings("unchecked")
    public void getPageRendersCommentScreenSectionForSetAbsentMissingCorruptedAndEscapesName() throws Exception {
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);

        // Absent
        servlet.doGet(request, response);
        ArgumentCaptor<Map> cap1 = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), cap1.capture(), any(Writer.class));
        assertEquals("ABSENT", cap1.getValue().get("commentScreenStatus"));
        assertEquals(Boolean.FALSE, cap1.getValue().get("commentScreenSet"));
        assertEquals(Boolean.TRUE, cap1.getValue().get("commentScreenCanEdit"));

        // Valid with HTML special chars
        reset(renderer);
        newRequest();
        mockScreen(77L, "Comment <script>alert(1)</script> & \"Screen\"");
        salStore.put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "77");
        servlet.doGet(request, response);
        ArgumentCaptor<Map> cap2 = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), cap2.capture(), any(Writer.class));
        Map<String, Object> ctx2 = cap2.getValue();
        assertEquals("VALID", ctx2.get("commentScreenStatus"));
        assertEquals(Boolean.TRUE, ctx2.get("commentScreenSet"));
        assertEquals("77", ctx2.get("commentScreenIdHtml"));
        assertFalse("Unescaped <script> leaked into context", String.valueOf(ctx2).contains("<script>"));
        assertTrue(String.valueOf(ctx2.get("commentScreenNameHtml")).contains("&lt;script&gt;"));

        // Missing screen
        reset(renderer);
        newRequest();
        salStore.put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "888");
        when(fieldScreenManager.getFieldScreen(888L)).thenReturn(null);
        servlet.doGet(request, response);
        ArgumentCaptor<Map> cap3 = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), cap3.capture(), any(Writer.class));
        assertEquals("MISSING", cap3.getValue().get("commentScreenStatus"));
        assertEquals(Boolean.TRUE, cap3.getValue().get("commentScreenMissing"));
        assertEquals(Boolean.TRUE, cap3.getValue().get("commentScreenCanEdit"));

        // Corrupted value
        reset(renderer);
        newRequest();
        salStore.put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "bad-id");
        servlet.doGet(request, response);
        ArgumentCaptor<Map> cap4 = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/settings.vm"), cap4.capture(), any(Writer.class));
        assertEquals("CORRUPTED", cap4.getValue().get("commentScreenStatus"));
        assertEquals(Boolean.TRUE, cap4.getValue().get("commentScreenCorrupted"));
        assertEquals(Boolean.TRUE, cap4.getValue().get("commentScreenCanEdit"));
    }

    @Test
    public void getScreenQueryReturnsSortedCappedJsonWithNoStoreAndEnforcesAccess() throws Exception {
        java.util.List<FieldScreen> list = new java.util.ArrayList<>();
        list.add(mockScreen(20L, "Resolve Comment"));
        list.add(mockScreen(5L, "resolve comment"));
        for (int i = 1; i <= 25; i++) {
            list.add(mockScreen(100L + i, String.format("ZZ Screen %02d", i)));
        }
        when(fieldScreenManager.getFieldScreens()).thenReturn(list);

        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(request.getParameter("screenQuery")).thenReturn("resolve");
        servlet.doGet(request, response);
        verify(response).setHeader("Cache-Control", "no-store");
        verify(response).setContentType("application/json;charset=UTF-8");
        JsonNode json = new ObjectMapper().readTree(body.toString());
        assertEquals(2, json.get("results").size());
        assertEquals(5L, json.get("results").get(0).get("id").asLong());
        assertEquals("resolve comment", json.get("results").get(0).get("name").asText());
        assertEquals(20L, json.get("results").get(1).get("id").asLong());

        // Empty query -> first 20
        newRequest();
        when(request.getParameter("screenQuery")).thenReturn("");
        servlet.doGet(request, response);
        JsonNode allJson = new ObjectMapper().readTree(body.toString());
        assertEquals(20, allJson.get("results").size());

        // Match by id
        newRequest();
        when(request.getParameter("screenQuery")).thenReturn("125");
        servlet.doGet(request, response);
        JsonNode idJson = new ObjectMapper().readTree(body.toString());
        assertEquals(1, idJson.get("results").size());
        assertEquals(125L, idJson.get("results").get(0).get("id").asLong());

        // Regular admin -> 403
        newRequest();
        when(auth.getLoggedInUser()).thenReturn(regularAdminInside);
        when(request.getParameter("screenQuery")).thenReturn("");
        servlet.doGet(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertEquals("", body.toString());

        // Anonymous -> redirect to login
        newRequest();
        when(auth.getLoggedInUser()).thenReturn(null);
        when(request.getParameter("screenQuery")).thenReturn("");
        servlet.doGet(request, response);
        verify(response).sendRedirect("/jira/login.jsp");
    }

    @Test
    public void postCommentScreenSavesClearsValidatesEnforcesSecurityAndKeepsSectionsIndependent() throws Exception {
        mockScreen(55L, "Comment Only");
        String initialWhitelist = (String) salStore.get(ControlSettingsService.STORAGE_KEY);

        // Save valid screen
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {"55"});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/plugins/servlet/control/settings?saved=1");
        assertEquals("55", salStore.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        assertEquals(initialWhitelist, salStore.get(ControlSettingsService.STORAGE_KEY));

        // Saving whitelist does not change commentRequiredScreen
        newRequest();
        when(request.getParameterValues("enabled")).thenReturn(new String[] {"false"});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/plugins/servlet/control/settings?saved=1");
        assertEquals("55", salStore.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        // Clear comment screen with empty screenId
        newRequest();
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {""});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/plugins/servlet/control/settings?saved=1");
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        // Invalid screenIds -> 400 without writing
        for (String bad : Arrays.asList("9999", "0", "-5", "abc")) {
            newRequest();
            when(request.getParameter("section")).thenReturn("commentRequiredScreen");
            when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
            when(request.getParameterValues("screenId")).thenReturn(new String[] {bad});
            servlet.doPost(request, response);
            verify(response).sendError(eq(HttpServletResponse.SC_BAD_REQUEST), any(String.class));
            assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        }

        // Unknown section -> 400 without writing
        newRequest();
        when(request.getParameter("section")).thenReturn("unknownSection");
        when(request.getParameterValues("section")).thenReturn(new String[] {"unknownSection"});
        servlet.doPost(request, response);
        verify(response).sendError(eq(HttpServletResponse.SC_BAD_REQUEST), any(String.class));

        // Regular admin -> 403 without writing
        newRequest();
        when(auth.getLoggedInUser()).thenReturn(regularAdminInside);
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {"55"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        // Missing XSRF -> 403 without writing
        newRequest();
        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(validator.validateFormEncodedToken(request)).thenReturn(false);
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {"55"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        when(validator.validateFormEncodedToken(any())).thenReturn(true);

        // Foreign Origin -> 403 without writing
        newRequest();
        setOrigins("https://evil.example");
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {"55"});
        servlet.doPost(request, response);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        // WebSudo required -> enforced without writing
        newRequest();
        when(webSudo.canExecuteRequest(request)).thenReturn(false);
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {"55"});
        servlet.doPost(request, response);
        verify(webSudo).enforceWebSudoProtection(request, response);
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
    }

    @Test
    public void postCommentScreenWithoutScreenIdReturns400AndPreservesBothSettings() throws Exception {
        mockScreen(55L, "Comment Only");
        String initialWhitelist = "{\"v\":1,\"enabled\":true,\"keys\":[\"KSYS\"]}";
        salStore.put(ControlSettingsService.STORAGE_KEY, initialWhitelist);
        salStore.put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "55");

        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        // screenId intentionally omitted (both getParameter and getParameterValues return null)

        servlet.doPost(request, response);

        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.commentScreen.error.invalidId");
        verify(response, never()).sendRedirect(any(String.class));
        assertEquals("55", salStore.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        assertEquals(initialWhitelist, salStore.get(ControlSettingsService.STORAGE_KEY));

        // Explicit empty screenId still clears the setting
        newRequest();
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {""});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/plugins/servlet/control/settings?saved=1");
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        assertEquals(initialWhitelist, salStore.get(ControlSettingsService.STORAGE_KEY));
    }

    @Test
    public void postCommentScreenWithWhitespaceOnlyScreenIdReturns400AndPreservesBothSettings() throws Exception {
        mockScreen(55L, "Comment Only");
        String initialWhitelist = "{\"v\":1,\"enabled\":true,\"keys\":[\"KSYS\"]}";
        salStore.put(ControlSettingsService.STORAGE_KEY, initialWhitelist);
        salStore.put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "55");

        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        for (String whitespace : Arrays.asList(" ", "\t", "  \r\n ")) {
            newRequest();
            when(request.getParameter("section")).thenReturn("commentRequiredScreen");
            when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
            when(request.getParameterValues("screenId")).thenReturn(new String[] {whitespace});

            servlet.doPost(request, response);

            verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "control.settings.commentScreen.error.invalidId");
            verify(response, never()).sendRedirect(any(String.class));
            assertEquals("55", salStore.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
            assertEquals(initialWhitelist, salStore.get(ControlSettingsService.STORAGE_KEY));
        }

        // Explicit empty screenId still clears the setting
        newRequest();
        when(request.getParameter("section")).thenReturn("commentRequiredScreen");
        when(request.getParameterValues("section")).thenReturn(new String[] {"commentRequiredScreen"});
        when(request.getParameterValues("screenId")).thenReturn(new String[] {""});
        servlet.doPost(request, response);
        verify(response).sendRedirect("/jira/plugins/servlet/control/settings?saved=1");
        assertFalse(salStore.containsKey(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        assertEquals(initialWhitelist, salStore.get(ControlSettingsService.STORAGE_KEY));
    }

    @Test
    public void controlPropertiesContainsCommentScreenI18nKeys() throws Exception {
        Properties props = new Properties();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("control.properties")) {
            assertNotNull("control.properties must be on classpath", in);
            props.load(in);
        }
        assertNotNull(props.getProperty("control.settings.commentScreen.heading"));
        assertNotNull(props.getProperty("control.settings.commentScreen.label"));
        assertNotNull(props.getProperty("control.settings.commentScreen.notSet"));
        assertNotNull(props.getProperty("control.settings.commentScreen.missing.title"));
        assertNotNull(props.getProperty("control.settings.commentScreen.corrupted.title"));
        assertNotNull(props.getProperty("control.settings.commentScreen.error.invalidId"));
        assertNotNull(props.getProperty("control.settings.commentScreen.error.notFound"));
        assertNotNull(props.getProperty("control.settings.commentScreen.error.unknownSection"));
    }

    private static Element findByKey(Document doc, String tag, String key) {
        NodeList nodes = doc.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            Element el = (Element) nodes.item(i);
            if (key.equals(el.getAttribute("key"))) {
                return el;
            }
        }
        return null;
    }

    private static String childAttr(Element parent, String tag, String attr) {
        NodeList nodes = parent.getElementsByTagName(tag);
        assertTrue("Expected child <" + tag + ">", nodes.getLength() > 0);
        return ((Element) nodes.item(0)).getAttribute(attr);
    }

    private static String childText(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        assertTrue("Expected child <" + tag + ">", nodes.getLength() > 0);
        return nodes.item(0).getTextContent().trim();
    }

    private static boolean hasChildText(Element parent, String tag, String expected) {
        NodeList nodes = parent.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            if (expected.equals(nodes.item(i).getTextContent().trim())) {
                return true;
            }
        }
        return false;
    }
}
