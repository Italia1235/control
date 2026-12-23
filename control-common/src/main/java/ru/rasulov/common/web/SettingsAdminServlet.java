package ru.rasulov.common.web;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.sal.api.ApplicationProperties;
import com.atlassian.sal.api.UrlMode;
import com.atlassian.sal.api.auth.LoginUriProvider;
import com.atlassian.sal.api.message.I18nResolver;
import com.atlassian.sal.api.websudo.WebSudoManager;
import com.atlassian.sal.api.xsrf.XsrfTokenAccessor;
import com.atlassian.sal.api.xsrf.XsrfTokenValidator;
import com.atlassian.templaterenderer.TemplateRenderer;
import com.fasterxml.jackson.databind.ObjectMapper;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.settings.ControlSettingsService;

import javax.inject.Inject;
import javax.inject.Named;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static ru.rasulov.common.web.AppliesAdminServlet.html;

/**
 * System administrator settings page and candidate search endpoint for the Control administrator whitelist.
 */
@Named
public class SettingsAdminServlet extends HttpServlet {
    public static final String PATH = "/plugins/servlet/control/settings";
    static final String TEMPLATE = "templates/settings.vm";
    private static final String I18N_PREFIX = "control.settings.";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> I18N_KEYS = List.of(
            "title",
            "heading",
            "description",
            "status.enabled",
            "status.disabled",
            "status.corrupted",
            "status.unavailable",
            "enabled.label",
            "enabled.description",
            "admins.label",
            "admins.placeholder",
            "admins.description",
            "admins.invalid",
            "admins.unknown",
            "admins.noMatches",
            "admins.searching",
            "admins.loadFailed",
            "save",
            "saved",
            "corrupted.title",
            "corrupted.message",
            "unavailable.title",
            "unavailable.message",
            "error.ambiguousMode",
            "error.emptyKeys",
            "error.selfRequired",
            "error.invalidUser",
            "error.saveFailed",
            "error.searchFailed",
            "commentScreen.heading",
            "commentScreen.description",
            "commentScreen.label",
            "commentScreen.placeholder",
            "commentScreen.fieldDescription",
            "commentScreen.notSet",
            "commentScreen.save",
            "commentScreen.clear",
            "commentScreen.noMatches",
            "commentScreen.searching",
            "commentScreen.loadFailed",
            "commentScreen.missing.title",
            "commentScreen.missing.message",
            "commentScreen.corrupted.title",
            "commentScreen.corrupted.message",
            "commentScreen.unavailable.title",
            "commentScreen.unavailable.message",
            "commentScreen.error.invalidId",
            "commentScreen.error.notFound",
            "commentScreen.error.saveFailed",
            "commentScreen.error.searchFailed",
            "commentScreen.error.unknownSection"
    );

    private final AdministratorGuard guard;
    private final ControlSettingsService settingsService;
    private final WebSudoManager webSudo;
    private final LoginUriProvider loginUris;
    private final XsrfTokenAccessor tokens;
    private final XsrfTokenValidator validator;
    private final TemplateRenderer renderer;
    private final ApplicationProperties applicationProperties;
    private final I18nResolver i18n;

    @Inject
    public SettingsAdminServlet(AdministratorGuard guard,
                                ControlSettingsService settingsService,
                                @ComponentImport WebSudoManager webSudo,
                                @ComponentImport LoginUriProvider loginUris,
                                @ComponentImport XsrfTokenAccessor tokens,
                                @ComponentImport XsrfTokenValidator validator,
                                @ComponentImport TemplateRenderer renderer,
                                @ComponentImport ApplicationProperties applicationProperties,
                                @ComponentImport I18nResolver i18n) {
        this.guard = guard;
        this.settingsService = settingsService;
        this.webSudo = webSudo;
        this.loginUris = loginUris;
        this.tokens = tokens;
        this.validator = validator;
        this.renderer = renderer;
        this.applicationProperties = applicationProperties;
        this.i18n = i18n;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ApplicationUser actor = authorize(request, response);
        if (actor == null) {
            return;
        }
        String screenQuery = request.getParameter("screenQuery");
        if (screenQuery != null) {
            handleScreenSearch(screenQuery, response);
            return;
        }
        String query = request.getParameter("q");
        if (query != null) {
            handleSearch(actor, query, response);
            return;
        }
        renderPage(actor, request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ApplicationUser actor = authorize(request, response);
        if (actor == null) {
            return;
        }
        if (!validator.validateFormEncodedToken(request)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        String[] sections = request.getParameterValues("section");
        String section = null;
        if (sections != null && sections.length > 0) {
            if (sections.length > 1) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("commentScreen.error.unknownSection"));
                return;
            }
            section = sections[0];
        } else {
            section = request.getParameter("section");
        }
        if (section != null) {
            if ("commentRequiredScreen".equals(section)) {
                handleSaveCommentScreen(actor, request, response);
                return;
            }
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("commentScreen.error.unknownSection"));
            return;
        }
        Boolean enabled = parseEnabled(request.getParameterValues("enabled"));
        if (enabled == null) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("error.ambiguousMode"));
            return;
        }
        String[] rawKeys = request.getParameterValues("keys");
        List<String> keys = rawKeys == null ? Collections.emptyList() : Arrays.asList(rawKeys);
        try {
            settingsService.save(actor, enabled, keys);
        } catch (AccessException denied) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, denied.getMessage());
            return;
        } catch (ControlSettingsService.SettingsValidationException invalid) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text(invalid.i18nSuffix()));
            return;
        } catch (InvalidRequestException invalid) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("error.invalidUser"));
            return;
        } catch (ControlSettingsService.StorageUnavailableException unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("error.saveFailed"));
            return;
        } catch (RuntimeException unexpected) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("error.saveFailed"));
            return;
        }
        response.sendRedirect(request.getContextPath() + PATH + "?saved=1");
    }

    private ApplicationUser authorize(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ApplicationUser actor;
        try {
            actor = guard.requireSystemAdministrator();
        } catch (AccessException denied) {
            if (denied.isAnonymous()) {
                response.sendRedirect(loginUris.getLoginUri(requested(request)).toASCIIString());
            } else {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
            }
            return null;
        }
        if (!webSudo.canExecuteRequest(request)) {
            webSudo.enforceWebSudoProtection(request, response);
            return null;
        }
        if (!isOriginAllowed(request)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return null;
        }
        response.setHeader("Cache-Control", "no-store");
        return actor;
    }

    private void handleSaveCommentScreen(ApplicationUser actor,
                                         HttpServletRequest request,
                                         HttpServletResponse response) throws IOException {
        String[] rawScreenIds = request.getParameterValues("screenId");
        String rawScreenId;
        if (rawScreenIds != null && rawScreenIds.length > 1) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("commentScreen.error.invalidId"));
            return;
        } else if (rawScreenIds != null && rawScreenIds.length == 1) {
            rawScreenId = rawScreenIds[0];
        } else {
            rawScreenId = request.getParameter("screenId");
        }
        if (rawScreenId == null) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("commentScreen.error.invalidId"));
            return;
        }
        try {
            settingsService.saveCommentRequiredScreen(actor, rawScreenId);
        } catch (AccessException denied) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, denied.getMessage());
            return;
        } catch (ControlSettingsService.SettingsValidationException invalid) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text(invalid.i18nSuffix()));
            return;
        } catch (InvalidRequestException invalid) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, text("commentScreen.error.invalidId"));
            return;
        } catch (ControlSettingsService.StorageUnavailableException unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("commentScreen.error.saveFailed"));
            return;
        } catch (RuntimeException unexpected) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("commentScreen.error.saveFailed"));
            return;
        }
        response.sendRedirect(request.getContextPath() + PATH + "?saved=1");
    }

    private void handleScreenSearch(String query, HttpServletResponse response) throws IOException {
        List<ControlSettingsService.ScreenOption> screens;
        try {
            screens = settingsService.searchScreens(query);
        } catch (RuntimeException unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("commentScreen.error.searchFailed"));
            return;
        }
        List<Map<String, Object>> results = new ArrayList<>(screens.size());
        for (ControlSettingsService.ScreenOption option : screens) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", option.id());
            item.put("name", option.name());
            results.add(item);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("results", results);
        response.setContentType("application/json;charset=UTF-8");
        JSON.writeValue(response.getWriter(), payload);
    }

    private void handleSearch(ApplicationUser actor, String query, HttpServletResponse response) throws IOException {
        List<ControlSettingsService.AdminCandidate> candidates;
        try {
            candidates = settingsService.searchAdmins(actor, query);
        } catch (RuntimeException unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, text("error.searchFailed"));
            return;
        }
        List<Map<String, Object>> results = new ArrayList<>(candidates.size());
        for (ControlSettingsService.AdminCandidate c : candidates) {
            results.add(toCandidateMap(c));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("results", results);
        response.setContentType("application/json;charset=UTF-8");
        JSON.writeValue(response.getWriter(), payload);
    }

    private void renderPage(ApplicationUser actor, HttpServletRequest request, HttpServletResponse response) throws IOException {
        ControlSettingsService.PageState state = settingsService.loadPageState(actor);
        ControlSettingsService.PolicyStatus status = state.status();
        boolean enabled = status == ControlSettingsService.PolicyStatus.VALID && state.enabled();
        boolean corrupted = status == ControlSettingsService.PolicyStatus.CORRUPTED;
        boolean unavailable = status == ControlSettingsService.PolicyStatus.UNAVAILABLE;
        boolean canEdit = !unavailable;

        Map<String, Object> context = new HashMap<>();
        context.put("enabled", enabled);
        context.put("corrupted", corrupted);
        context.put("unavailable", unavailable);
        context.put("canEdit", canEdit);
        context.put("saved", "1".equals(request.getParameter("saved")));
        context.put("status", status.name());

        Map<String, String> i18nMap = new TreeMap<>();
        for (String suffix : I18N_KEYS) {
            String fullKey = I18N_PREFIX + suffix;
            i18nMap.put(fullKey, i18n.getText(fullKey));
        }
        context.put("i18nHtml", html(JSON.writeValueAsString(i18nMap)));

        context.put("titleHtml", html(text("title")));
        context.put("headingHtml", html(text("heading")));
        context.put("descriptionHtml", html(text("description")));
        context.put("statusEnabledHtml", html(text("status.enabled")));
        context.put("statusDisabledHtml", html(text("status.disabled")));
        context.put("statusCorruptedHtml", html(text("status.corrupted")));
        context.put("statusUnavailableHtml", html(text("status.unavailable")));
        context.put("enabledLabelHtml", html(text("enabled.label")));
        context.put("enabledDescriptionHtml", html(text("enabled.description")));
        context.put("adminsLabelHtml", html(text("admins.label")));
        context.put("adminsDescriptionHtml", html(text("admins.description")));
        context.put("saveHtml", html(text("save")));
        context.put("savedHtml", html(text("saved")));
        context.put("corruptedTitleHtml", html(text("corrupted.title")));
        context.put("corruptedMessageHtml", html(text("corrupted.message")));
        context.put("unavailableTitleHtml", html(text("unavailable.title")));
        context.put("unavailableMessageHtml", html(text("unavailable.message")));

        List<Map<String, Object>> selectedRaw = new ArrayList<>(state.selected().size());
        List<Map<String, Object>> selectedItemsHtml = new ArrayList<>(state.selected().size());
        for (ControlSettingsService.AdminCandidate c : state.selected()) {
            selectedRaw.add(toCandidateMap(c));
            Map<String, Object> escaped = new LinkedHashMap<>();
            escaped.put("keyHtml", html(c.key()));
            escaped.put("usernameHtml", html(c.username()));
            escaped.put("displayNameHtml", html(c.displayName()));
            escaped.put("avatarUrlHtml", html(c.avatarUrl()));
            escaped.put("valid", c.valid());
            selectedItemsHtml.add(escaped);
        }
        context.put("selectedHtml", html(JSON.writeValueAsString(selectedRaw)));
        context.put("selectedItems", selectedItemsHtml);

        String fullPath = request.getContextPath() + PATH;
        context.put("actionHtml", html(fullPath));
        context.put("searchUrlHtml", html(fullPath));
        context.put("tokenNameHtml", html(validator.getXsrfParameterName()));
        context.put("tokenHtml", html(tokens.getXsrfToken(request, response, true)));
        context.put("currentUserKeyHtml", html(actor.getKey()));

        ControlSettingsService.CommentScreenPageState commentScreen = settingsService.loadCommentScreenPageState();
        ControlSettingsService.CommentScreenPageStatus csStatus = commentScreen.status();
        boolean csSet = csStatus == ControlSettingsService.CommentScreenPageStatus.VALID;
        boolean csMissing = csStatus == ControlSettingsService.CommentScreenPageStatus.MISSING;
        boolean csCorrupted = csStatus == ControlSettingsService.CommentScreenPageStatus.CORRUPTED;
        boolean csUnavailable = csStatus == ControlSettingsService.CommentScreenPageStatus.UNAVAILABLE;
        boolean csCanEdit = !csUnavailable;

        context.put("commentScreenStatus", csStatus.name());
        context.put("commentScreenSet", csSet);
        context.put("commentScreenMissing", csMissing);
        context.put("commentScreenCorrupted", csCorrupted);
        context.put("commentScreenUnavailable", csUnavailable);
        context.put("commentScreenCanEdit", csCanEdit);
        String csIdStr = commentScreen.screenId() != null ? Long.toString(commentScreen.screenId()) : "";
        context.put("commentScreenIdHtml", html(csIdStr));
        context.put("commentScreenNameHtml", html(commentScreen.screenName() != null ? commentScreen.screenName() : ""));
        context.put("commentScreenRawHtml", html(commentScreen.rawValue() != null ? commentScreen.rawValue() : ""));
        if (csSet) {
            Map<String, Object> selectedScreen = new LinkedHashMap<>();
            selectedScreen.put("id", commentScreen.screenId());
            selectedScreen.put("name", commentScreen.screenName());
            context.put("commentScreenSelectedHtml", html(JSON.writeValueAsString(selectedScreen)));
        } else {
            context.put("commentScreenSelectedHtml", "");
        }

        context.put("commentScreenHeadingHtml", html(text("commentScreen.heading")));
        context.put("commentScreenDescriptionHtml", html(text("commentScreen.description")));
        context.put("commentScreenLabelHtml", html(text("commentScreen.label")));
        context.put("commentScreenFieldDescriptionHtml", html(text("commentScreen.fieldDescription")));
        context.put("commentScreenNotSetHtml", html(text("commentScreen.notSet")));
        context.put("commentScreenSaveHtml", html(text("commentScreen.save")));
        context.put("commentScreenClearHtml", html(text("commentScreen.clear")));
        context.put("commentScreenMissingTitleHtml", html(text("commentScreen.missing.title")));
        context.put("commentScreenMissingMessageHtml", html(text("commentScreen.missing.message").replace("{0}", csIdStr)));
        context.put("commentScreenCorruptedTitleHtml", html(text("commentScreen.corrupted.title")));
        context.put("commentScreenCorruptedMessageHtml", html(text("commentScreen.corrupted.message")));
        context.put("commentScreenUnavailableTitleHtml", html(text("commentScreen.unavailable.title")));
        context.put("commentScreenUnavailableMessageHtml", html(text("commentScreen.unavailable.message")));

        response.setContentType("text/html;charset=UTF-8");
        renderer.render(TEMPLATE, context, response.getWriter());
    }

    private String text(String suffix) {
        return i18n.getText(I18N_PREFIX + suffix);
    }

    private static Map<String, Object> toCandidateMap(ControlSettingsService.AdminCandidate c) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("key", c.key());
        map.put("username", c.username());
        map.put("displayName", c.displayName());
        map.put("avatarUrl", c.avatarUrl());
        map.put("valid", c.valid());
        return map;
    }

    private static Boolean parseEnabled(String[] values) {
        if (values == null || values.length != 1 || values[0] == null) {
            return null;
        }
        if ("true".equals(values[0])) {
            return Boolean.TRUE;
        }
        if ("false".equals(values[0])) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static URI requested(HttpServletRequest request) {
        StringBuffer url = request.getRequestURL();
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()) {
            try {
                return URI.create(url.toString() + "?" + query);
            } catch (IllegalArgumentException ignored) {
                // Fall back to base request URL without malformed query string.
            }
        }
        return URI.create(url.toString());
    }

    private boolean isOriginAllowed(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders("Origin");
        if (headers != null) {
            if (!headers.hasMoreElements()) {
                return true;
            }
            String origin = headers.nextElement();
            if (headers.hasMoreElements()) {
                return false;
            }
            return sameOrigin(origin, applicationProperties.getBaseUrl(UrlMode.CANONICAL));
        }
        String origin = request.getHeader("Origin");
        return origin == null || sameOrigin(origin, applicationProperties.getBaseUrl(UrlMode.CANONICAL));
    }

    /** Scheme, host and effective port of {@code origin} equal those of {@code baseUrl}; "null" and garbage never do. */
    static boolean sameOrigin(String origin, String baseUrl) {
        if (origin == null || baseUrl == null) {
            return false;
        }
        try {
            URI o = new URI(origin.trim());
            URI b = new URI(baseUrl.trim());
            if (o.getScheme() == null || o.getHost() == null || b.getScheme() == null || b.getHost() == null) {
                return false;
            }
            if (o.getUserInfo() != null
                    || (o.getRawPath() != null && !o.getRawPath().isEmpty())
                    || o.getRawQuery() != null
                    || o.getRawFragment() != null) {
                return false;
            }
            String scheme = o.getScheme().toLowerCase(Locale.ROOT);
            return scheme.equals(b.getScheme().toLowerCase(Locale.ROOT))
                    && o.getHost().equalsIgnoreCase(b.getHost())
                    && effectivePort(scheme, o.getPort()) == effectivePort(scheme, b.getPort());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static int effectivePort(String scheme, int port) {
        if (port != -1) {
            return port;
        }
        if ("https".equals(scheme)) {
            return 443;
        }
        if ("http".equals(scheme)) {
            return 80;
        }
        return -1;
    }
}
