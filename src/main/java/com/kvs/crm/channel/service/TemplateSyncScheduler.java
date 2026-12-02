package com.kvs.crm.channel.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The hourly fallback for template status (plan 14, phase 3). The webhook is the main path; this pulls every template of
 * every tenant's WhatsApp accounts from Meta in case a webhook was missed. Tests drive TemplateService directly.
 */
@Component
public class TemplateSyncScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final TemplateService templates;

    public TemplateSyncScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, TemplateService templates) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.templates = templates;
    }

    @Scheduled(fixedDelay = 3_600_000)
    public void run() {
        JobLock.runOnce(jobLock.getIfAvailable(), "channel.template-sync", Duration.ofMinutes(30), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Template sync", tenantId -> templates.syncTenant()));
    }
}
