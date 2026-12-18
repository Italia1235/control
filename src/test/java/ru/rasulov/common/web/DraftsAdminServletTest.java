package ru.rasulov.common.web;

import com.atlassian.sal.api.auth.LoginUriProvider;
import com.atlassian.sal.api.message.I18nResolver;
import com.atlassian.sal.api.websudo.WebSudoManager;
import com.atlassian.sal.api.xsrf.XsrfTokenAccessor;
import com.atlassian.sal.api.xsrf.XsrfTokenValidator;
import com.atlassian.templaterenderer.TemplateRenderer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.drafts.DraftArchive;

import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DraftsAdminServletTest {
    private static final String PATH = "/jira/plugins/servlet/control/drafts";
    private static final List<String> ACTIONS = List.of("enable", "disable", "clear", "export");
    private final AdministratorGuard guard = mock(AdministratorGuard.class);
    private final WebSudoManager webSudo = mock(WebSudoManager.class);
    private final LoginUriProvider login = mock(LoginUriProvider.class);
    private final XsrfTokenAccessor tokens = mock(XsrfTokenAccessor.class);
    private final XsrfTokenValidator validator = mock(XsrfTokenValidator.class);
    private final TemplateRenderer renderer = mock(TemplateRenderer.class);
    private final I18nResolver i18n = mock(I18nResolver.class);
    private final DraftArchive archive = mock(DraftArchive.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final HttpServletResponse response = mock(HttpServletResponse.class);
    private final ServletOutputStream output = mock(ServletOutputStream.class);
    private final DraftsAdminServlet servlet = new DraftsAdminServlet(guard, webSudo, login, tokens, validator,
            renderer, i18n, archive);

    @Before
    public void setUp() throws Exception {
        when(webSudo.canExecuteRequest(request)).thenReturn(true);
        when(validator.validateFormEncodedToken(request)).thenReturn(true);
        when(request.getContextPath()).thenReturn("/jira");
        when(request.getRequestURL()).thenReturn(new StringBuffer("https://jira.example" + PATH));
        when(request.getParameter("confirm")).thenReturn("yes");
        when(request.getParameter("from")).thenReturn("2024-02-29");
        when(request.getParameter("to")).thenReturn("2024-02-29");
        when(response.getOutputStream()).thenReturn(output);
        when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        when(i18n.getText("control.drafts.unavailable")).thenReturn("Archive unavailable");
        when(i18n.getText("control.drafts.invalidDates")).thenReturn("Invalid dates");
    }

    private void post(String action) throws IOException {
        when(request.getParameter("action")).thenReturn(action);
        servlet.doPost(request, response);
    }

    @Test
    public void anonymousRequestsReturnToPageAfterLoginWithoutReplayingAction() throws Exception {
        when(guard.requireAdministrator()).thenThrow(new AccessException("login", true));
        when(login.getLoginUri(URI.create("https://jira.example" + PATH))).thenReturn(URI.create("/login.jsp"));
        servlet.doGet(request, response);
        post("export");
        verify(response, times(2)).sendRedirect("/login.jsp");
        verifyNoInteractions(archive, renderer, webSudo, validator);
    }

    @Test
    public void nonAdministratorCannotReadExportOrChangeArchive() throws Exception {
        when(guard.requireAdministrator()).thenThrow(new AccessException("admin", false));
        servlet.doGet(request, response);
        for (String action : ACTIONS) post(action);
        verify(response, times(1 + ACTIONS.size())).sendError(HttpServletResponse.SC_FORBIDDEN);
        verifyNoInteractions(archive, renderer, webSudo, validator);
    }

    @Test
    public void expiredWebSudoStopsEveryActionAndPageRead() throws Exception {
        when(webSudo.canExecuteRequest(request)).thenReturn(false);
        servlet.doGet(request, response);
        for (String action : ACTIONS) post(action);
        verify(webSudo, times(1 + ACTIONS.size())).enforceWebSudoProtection(request, response);
        verifyNoInteractions(archive, renderer, validator);
    }

    @Test
    public void everyPostIncludingDownloadRequiresValidFormToken() throws Exception {
        when(validator.validateFormEncodedToken(request)).thenReturn(false);
        for (String action : ACTIONS) post(action);
        verify(response, times(ACTIONS.size())).sendError(HttpServletResponse.SC_FORBIDDEN);
        verify(response, never()).getOutputStream();
        verifyNoInteractions(archive, renderer);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void pageShowsArchiveStateFailureAndEscapedFormValuesWithoutRunningAction() throws Exception {
        when(request.getParameter("action")).thenReturn("clear");
        when(tokens.getXsrfToken(request, response, true)).thenReturn("x\"&");
        when(validator.getXsrfParameterName()).thenReturn("atl_token");
        when(i18n.getText("control.drafts.title")).thenReturn("<Drafts>");
        when(i18n.getText("control.drafts.records", 7)).thenReturn("Checks: 7");
        when(archive.enabled()).thenReturn(true);
        when(archive.count()).thenReturn(7);
        when(archive.failed()).thenReturn(true);
        servlet.doGet(request, response);
        ArgumentCaptor<Map> context = ArgumentCaptor.forClass(Map.class);
        verify(renderer).render(eq("templates/drafts.vm"), context.capture(), any(Writer.class));
        Map<?, ?> page = context.getValue();
        assertEquals("&lt;Drafts&gt;", page.get("titleHtml"));
        assertEquals("atl_token", page.get("tokenNameHtml"));
        assertEquals("x&quot;&amp;", page.get("tokenHtml"));
        assertEquals(PATH, page.get("actionHtml"));
        assertEquals(true, page.get("enabled"));
        assertEquals(true, page.get("failed"));
        assertEquals("Checks: 7", page.get("recordsHtml"));
        verify(response).setHeader("Cache-Control", "no-store");
        verify(archive, never()).clear();
    }

    @Test
    public void enableAndDisableAreExplicitAndRedirectToPage() throws Exception {
        post("enable");
        verify(archive).setEnabled(true);
        post("disable");
        verify(archive).setEnabled(false);
        verify(response, times(2)).sendRedirect(PATH);
        verifyNoMoreInteractions(archive);
    }

    @Test
    public void missingOrUnknownActionAndUnconfirmedClearCannotChangeData() throws Exception {
        post(null);
        post("other");
        when(request.getParameter("confirm")).thenReturn(null, "no");
        post("clear");
        post("clear");
        verify(response, times(4)).sendError(HttpServletResponse.SC_BAD_REQUEST);
        verifyNoInteractions(archive);
    }

    @Test
    public void confirmedClearDoesNotChangeCollectionSetting() throws Exception {
        post("clear");
        verify(archive).clear();
        verifyNoMoreInteractions(archive);
        verify(response).sendRedirect(PATH);
    }

    @Test
    public void oneDayExportIncludesWholeLeapDayUtcAndStreamsWithoutDeleting() throws Exception {
        post("export");
        verify(response).setHeader("Cache-Control", "no-store");
        verify(response).setContentType("application/zip");
        verify(response).setHeader(eq("Content-Disposition"), startsWith("attachment;"));
        verify(archive).export(Instant.parse("2024-02-29T00:00:00Z"), Instant.parse("2024-03-01T00:00:00Z"), output);
        verifyNoMoreInteractions(archive);
        verify(response, never()).getWriter();
    }

    @Test
    public void missingImpossibleReversedAndOversizedDatesDoNotStartDownload() throws Exception {
        when(request.getParameter("to")).thenReturn(null, "2024-02-30", "2024-02-28", "+999999999-12-31");
        for (int i = 0; i < 4; i++) post("export");
        verify(response, times(4)).sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid dates");
        verify(response, never()).getOutputStream();
        verifyNoInteractions(archive);
    }

    @Test
    public void failedClearDoesNotRedirectOrExposeStorageError() throws Exception {
        doThrow(new IllegalStateException("private content")).when(archive).clear();
        post("clear");
        verify(response).sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Archive unavailable");
        verify(response, never()).sendRedirect(anyString());
    }

    @Test
    public void failedExportDiscardsUncommittedZipBeforeSendingSafeError() throws Exception {
        doThrow(new IOException("private content")).when(archive).export(any(), any(), same(output));
        post("export");
        var order = inOrder(response);
        order.verify(response).reset();
        order.verify(response).sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Archive unavailable");
    }

    @Test
    public void interruptedDownloadDoesNotAppendAnErrorPageOrLeakContents() throws Exception {
        when(response.isCommitted()).thenReturn(true);
        doThrow(new IOException("private content")).when(archive).export(any(), any(), same(output));
        try {
            post("export");
            fail("A partial download must not complete normally");
        } catch (IOException interrupted) {
            assertFalse(interrupted.getMessage().contains("private content"));
            assertNull(interrupted.getCause());
        }
        verify(response, never()).sendError(anyInt(), anyString());
        verify(response, never()).reset();
    }
}
