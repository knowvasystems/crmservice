package com.kvs.crm.exotel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobFailedException;
import com.kvs.core.messaging.JobHandler;
import com.kvs.crm.channel.entity.WebhookEvent;
import com.kvs.crm.channel.repo.WebhookEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Runs channel.exotel-passthru: reads the stored Exotel report and applies it to the lead. */
@Slf4j
@Component
public class ExotelPassthruJob implements JobHandler {

    public static final String TYPE = "channel.exotel-passthru";

    public record Payload(String eventId) {
    }

    private final WebhookEventRepository events;
    private final ExotelPassthruService service;
    private final ObjectMapper json;

    public ExotelPassthruJob(WebhookEventRepository events, ExotelPassthruService service, ObjectMapper json) {
        this.events = events;
        this.service = service;
        this.json = json;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void run(JobContext job) throws Exception {
        UUID eventId = UUID.fromString(job.payload(Payload.class).eventId());
        WebhookEvent event = events.findById(eventId)
                .orElseThrow(() -> new JobFailedException("Webhook event not found", false));
        if (event.getProcessedAt() != null) {
            return;
        }
        try {
            Map<String, String> params = json.readValue(event.getPayload(), new TypeReference<Map<String, String>>() {
            });
            service.apply(params, Instant.now());
        } catch (Exception e) {
            event.setError(e.getClass().getSimpleName());
            events.save(event);
            throw e;
        }
        event.setProcessedAt(Instant.now());
        event.setError(null);
        events.save(event);
    }
}
