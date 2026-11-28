package com.kvs.crm.routing.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Runs the routing tick every 30 seconds. JobLock lets one replica run it; TenantJobs runs it once per tenant.
 * Disable with crm.routing.scheduler-enabled=false (tests do this and call RoutingTick directly).
 */
@Component
public class RoutingScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final RoutingTick tick;
    private final Clock clock;
    private final boolean enabled;

    public RoutingScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, RoutingTick tick, Clock clock,
                            @Value("${crm.routing.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.tick = tick;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 30_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "routing.tick", Duration.ofMinutes(2), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Routing tick", tenantId -> tick.tickTenant(clock.instant())));
    }
}
