package ru.rasulov.screens.impl;

import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.screens.api.ScreenSchemeCreator;
import ru.rasulov.screens.api.dto.CreateScreenSchemeRequest;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.ErrorCode;
import ru.rasulov.screens.impl.ScreenSchemeCreatePlan.Failure;

import javax.inject.Inject;
import javax.inject.Named;

/**
 * Actor-bound, single-use preview/apply of the creation of a Screen Scheme. The write runs under the global screen-scheme
 * lock, which serializes Control operations only.
 */
@ExportAsService(ScreenSchemeCreator.class)
@Named
public class ScreenSchemeCreatorImpl implements ScreenSchemeCreator {
    private static final String OPERATION = "create_screen_scheme";
    private static final Logger log = LoggerFactory.getLogger(ScreenSchemeCreatorImpl.class);
    private final AdministratorGuard guard;
    private final NamedLock lock;
    private final ScreenSchemeCreatePlanner planner;
    private final ScreenSchemeCreateWriter writer;
    private final PreviewPlanExecutor executor;

    @Inject
    public ScreenSchemeCreatorImpl(AdministratorGuard guard, NamedLock lock, ScreenSchemeCreatePlanner planner,
            ScreenSchemeCreateWriter writer, PreviewPlanExecutor executor) {
        this.guard = guard; this.lock = lock; this.planner = planner; this.writer = writer; this.executor = executor;
    }

    @Override
    public CreateScreenSchemeResponse create(CreateScreenSchemeRequest request) {
        ApplicationUser actor = guard.requireAdministrator();
        CreateScreenSchemeResponse invalid = validateMode(request);
        if (invalid != null) return invalid;
        if (!request.isDryRun()) {
            return lock.run(ScreenSchemeServiceImpl.LOCK_NAME, "screen scheme create", () -> apply(request.getPlanId(), actor));
        }
        try {
            ScreenSchemeCreatePlan prepared = planner.plan(request);
            return executor.issue(OPERATION, actor.getKey(), request, prepared.fingerprint, prepared.response::withPlan);
        } catch (Failure e) {
            return CreateScreenSchemeResponse.failed(true, e.code, e.existingId, e.getMessage());
        } catch (RuntimeException e) {
            log.error("Could not preview the creation of a Screen Scheme", e);
            return CreateScreenSchemeResponse.failed(true, ErrorCode.JIRA_ERROR, null,
                    "Jira could not prepare the creation. Nothing was changed; retry preview.");
        }
    }

    private CreateScreenSchemeResponse apply(String planId, ApplicationUser actor) {
        return executor.apply(OPERATION, actor.getKey(), planId, CreateScreenSchemeRequest.class,
                ScreenSchemeCreatorImpl::stale, this::replan, current -> current != null,
                current -> current.fingerprint, writer::write);
    }

    /** The saved preview no longer plans at all (a name is taken, a screen is gone or ambiguous, Jira is unreadable): {@code null}, answered as stale. */
    private ScreenSchemeCreatePlan replan(CreateScreenSchemeRequest request) {
        try { return planner.plan(request); }
        catch (Failure e) { return null; }
        catch (RuntimeException e) {
            log.error("Could not re-plan the creation of a Screen Scheme at apply", e);
            return null;
        }
    }

    private static CreateScreenSchemeResponse validateMode(CreateScreenSchemeRequest request) {
        if (request == null || request.isDryRun() == null) return CreateScreenSchemeResponse.failed(true,
                ErrorCode.VALIDATION_ERROR, null, "dryRun must explicitly be true or false.");
        if (request.isDryRun()) {
            if (request.getPlanId() != null) return CreateScreenSchemeResponse.failed(true, ErrorCode.VALIDATION_ERROR, null,
                    "Preview takes name, description and screens, not planId.");
        } else if (request.getName() != null || request.getDescription() != null || request.getScreens() != null
                || request.getPlanId() == null || request.getPlanId().trim().isEmpty()) {
            return CreateScreenSchemeResponse.failed(false, ErrorCode.VALIDATION_ERROR, null,
                    "Apply takes only dryRun=false and planId from the confirmed preview.");
        }
        return null;
    }

    private static CreateScreenSchemeResponse stale() {
        return CreateScreenSchemeResponse.failed(false, ErrorCode.PREVIEW_STALE, null,
                "The preview is missing, expired, foreign, consumed, or Jira state changed. Run preview again and obtain new confirmation.");
    }
}
