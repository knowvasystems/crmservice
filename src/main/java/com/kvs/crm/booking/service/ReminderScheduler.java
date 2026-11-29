package com.kvs.crm.booking.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Runs the appointment reminder tick every minute. Off unless crm.booking.reminders-enabled is true, which stays false
 * until Meta approves the appointment templates. Tests drive ReminderService directly.
 */
@Component
public class ReminderScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final ReminderService reminders;
    private final Clock clock;
    private final boolean enabled;

    public ReminderScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, ReminderService reminders, Clock clock,
                             @Value("${crm.booking.reminders-enabled:false}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.reminders = reminders;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "booking.reminders", Duration.ofMinutes(2), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Appointment reminders", tenantId -> reminders.tick(clock.instant())));
    }
}
