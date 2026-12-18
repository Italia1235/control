package ru.rasulov.common.impl.drafts;

import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.scheduler.JobRunner;
import com.atlassian.scheduler.JobRunnerRequest;
import com.atlassian.scheduler.JobRunnerResponse;
import com.atlassian.scheduler.SchedulerService;
import com.atlassian.scheduler.config.JobConfig;
import com.atlassian.scheduler.config.JobId;
import com.atlassian.scheduler.config.JobRunnerKey;
import com.atlassian.scheduler.config.RunMode;
import com.atlassian.scheduler.config.Schedule;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.Date;

@Named
public final class DraftCleanup implements InitializingBean, DisposableBean, JobRunner {
    private static final JobRunnerKey RUNNER = JobRunnerKey.of("ru.rasulov.control.drafts.cleanup");
    private static final JobId JOB = JobId.of("ru.rasulov.control.drafts.cleanup.hourly");
    private final SchedulerService scheduler;
    private final DraftArchive archive;

    @Inject
    public DraftCleanup(@ComponentImport SchedulerService scheduler, DraftArchive archive) {
        this.scheduler = scheduler;
        this.archive = archive;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        scheduler.registerJobRunner(RUNNER, this);
        try {
            if (scheduler.getJobDetails(JOB) == null) {
                scheduler.scheduleJob(JOB, JobConfig.forJobRunnerKey(RUNNER).withRunMode(RunMode.RUN_ONCE_PER_CLUSTER)
                        .withSchedule(Schedule.forInterval(3600000L, new Date())));
            }
        } catch (Exception failure) {
            scheduler.unregisterJobRunner(RUNNER);
            throw failure;
        }
    }

    @Override
    public JobRunnerResponse runJob(JobRunnerRequest request) {
        try {
            archive.expire();
            return JobRunnerResponse.success();
        } catch (RuntimeException failure) {
            return JobRunnerResponse.failed("Draft archive cleanup failed");
        }
    }

    @Override
    public void destroy() { scheduler.unregisterJobRunner(RUNNER); }
}
