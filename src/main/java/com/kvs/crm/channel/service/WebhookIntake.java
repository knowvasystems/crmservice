package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.channel.entity.WebhookEvent;
import com.kvs.crm.channel.repo.WebhookEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/**
 * Stores the raw event and queues its job in one transaction: either both exist or neither does. The caller must already be
 * inside TenantContext.runAs, so the transaction runs on the tenant's schema.
 */
@Service
public class WebhookIntake {

    private final WebhookEventRepository events;
    private final JobQueue jobs;
    private final ObjectMapper json;

    public WebhookIntake(WebhookEventRepository events, JobQueue jobs, ObjectMapper json) {
        this.events = events;
        this.jobs = jobs;
        this.json = json;
    }

    @Transactional
    public UUID store(String source, byte[] rawBody, String jobType) {
        String text = new String(rawBody, StandardCharsets.UTF_8);
        try {
            json.readTree(text); // refuse non-JSON before it reaches the jsonb column
        } catch (Exception e) {
            throw new IllegalArgumentException("Webhook body is not JSON", e);
        }
        WebhookEvent event = events.saveAndFlush(new WebhookEvent(source, text));
        jobs.enqueue(jobType, Map.of("eventId", event.getId().toString()));
        return event.getId();
    }
}
