package com.kvs.crm.monitor;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/** Every five minutes, alerts the managers about background jobs that have ended DEAD */
@Component
public class DeadJobScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final DeadJobMonitor monitor;
    private final Clock clock;
    private final boolean enabled;

    public DeadJobScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, DeadJobMonitor monitor, Clock clock,
                            @Value("${crm.monitor.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.monitor = monitor;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 300_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "monitor.dead-jobs", Duration.ofMinutes(4), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Dead job alerts", tenantId -> monitor.alertNewDeadJobs(clock.instant())));
    }
}
