package com.kvs.crm.automation.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/** The bot's own 30-second tick: routes leads whose bot has been silent for two minutes */
@Component
public class BotScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final BotService bot;
    private final Clock clock;
    private final boolean enabled;

    public BotScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, BotService bot, Clock clock,
                        @Value("${crm.bot.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.bot = bot;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 30_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "automation.bot-timeouts", Duration.ofMinutes(2), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Bot timeouts", tenantId -> bot.expireStale(clock.instant())));
    }
}
