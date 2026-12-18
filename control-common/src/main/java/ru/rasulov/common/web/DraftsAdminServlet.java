package ru.rasulov.common.web;

import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.sal.api.auth.LoginUriProvider;
import com.atlassian.sal.api.message.I18nResolver;
import com.atlassian.sal.api.websudo.WebSudoManager;
import com.atlassian.sal.api.xsrf.XsrfTokenAccessor;
import com.atlassian.sal.api.xsrf.XsrfTokenValidator;
import com.atlassian.templaterenderer.TemplateRenderer;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.drafts.DraftArchive;

import javax.inject.Inject;
import javax.inject.Named;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.rasulov.common.web.AppliesAdminServlet.html;

@Named
public class DraftsAdminServlet extends HttpServlet {
    private static final String PATH = "/plugins/servlet/control/drafts";
    private static final String PREFIX = "control.drafts.";
    private static final List<String> LABELS = List.of("title", "description", "failure", "collection", "on", "off",
            "enable", "disable", "period", "dates", "from", "to", "format", "warning", "export", "clearTitle", "confirm", "clear");

    private final AdministratorGuard guard;
    private final WebSudoManager webSudo;
    private final LoginUriProvider loginUris;
    private final XsrfTokenAccessor tokens;
    private final XsrfTokenValidator validator;
    private final TemplateRenderer renderer;
    private final I18nResolver i18n;
    private final DraftArchive archive;

    @Inject
    public DraftsAdminServlet(AdministratorGuard guard, @ComponentImport WebSudoManager webSudo,
                              @ComponentImport LoginUriProvider loginUris, @ComponentImport XsrfTokenAccessor tokens,
                              @ComponentImport XsrfTokenValidator validator, @ComponentImport TemplateRenderer renderer,
                              @ComponentImport I18nResolver i18n, DraftArchive archive) {
        this.guard = guard;
        this.webSudo = webSudo;
        this.loginUris = loginUris;
        this.tokens = tokens;
        this.validator = validator;
        this.renderer = renderer;
        this.i18n = i18n;
        this.archive = archive;
    }

    private boolean authorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            guard.requireAdministrator();
        } catch (AccessException denied) {
            if (denied.isAnonymous()) {
                URI page = URI.create(request.getRequestURL().toString());
                response.sendRedirect(loginUris.getLoginUri(page).toASCIIString());
            } else {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
            }
            return false;
        }
        if (!webSudo.canExecuteRequest(request)) {
            webSudo.enforceWebSudoProtection(request, response);
            return false;
        }
        response.setHeader("Cache-Control", "no-store");
        return true;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authorized(request, response)) return;
        Map<String, Object> context = new HashMap<>();
        int count;
        try {
            context.put("enabled", archive.enabled());
            count = archive.count();
            context.put("failed", archive.failed());
        } catch (RuntimeException unavailable) {
            archiveError(response);
            return;
        }
        for (String label : LABELS) context.put(label + "Html", html(i18n.getText(PREFIX + label)));
        context.put("recordsHtml", html(i18n.getText(PREFIX + "records", count)));
        context.put("retentionHtml", html(i18n.getText(PREFIX + "retention", DraftArchive.RETENTION_DAYS)));
        context.put("actionHtml", html(request.getContextPath() + PATH));
        context.put("tokenNameHtml", html(validator.getXsrfParameterName()));
        context.put("tokenHtml", html(tokens.getXsrfToken(request, response, true)));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        context.put("firstDate", today.minusDays(DraftArchive.RETENTION_DAYS).toString());
        context.put("lastDate", today.toString());
        response.setContentType("text/html;charset=UTF-8");
        renderer.render("templates/drafts.vm", context, response.getWriter());
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authorized(request, response)) return;
        if (!validator.validateFormEncodedToken(request)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        String action = request.getParameter("action");
        if ("export".equals(action)) {
            export(request, response);
            return;
        }
        boolean clear = "clear".equals(action) && "yes".equals(request.getParameter("confirm"));
        boolean enable = "enable".equals(action);
        if (!clear && !enable && !"disable".equals(action)) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        try {
            if (clear) archive.clear();
            else archive.setEnabled(enable);
        } catch (RuntimeException unavailable) {
            archiveError(response);
            return;
        }
        response.sendRedirect(request.getContextPath() + PATH);
    }

    private void export(HttpServletRequest request, HttpServletResponse response) throws IOException {
        LocalDate from = date(request.getParameter("from"));
        LocalDate to = date(request.getParameter("to"));
        if (from == null || to == null || from.isAfter(to)) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, i18n.getText(PREFIX + "invalidDates"));
            return;
        }
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition", "attachment; filename=\"drafts-" + from + "-" + to + ".zip\"");
        try {
            archive.export(from.atStartOfDay().toInstant(ZoneOffset.UTC),
                    to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), response.getOutputStream());
        } catch (RuntimeException | IOException unavailable) {
            // Never append an error page to a partial ZIP or expose archive contents via an exception.
            if (response.isCommitted()) throw new IOException("Draft export interrupted");
            response.reset();
            archiveError(response);
        }
    }

    private static LocalDate date(String value) {
        if (value == null || value.length() != 10) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            return date.getYear() > 0 ? date : null;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private void archiveError(HttpServletResponse response) throws IOException {
        response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, i18n.getText(PREFIX + "unavailable"));
    }
}
