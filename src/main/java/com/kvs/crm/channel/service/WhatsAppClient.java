package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/** Sends WhatsApp messages through the Cloud API. Returns Meta's message ID (wamid) for each send. */
@Component
public class WhatsAppClient {

    private final WhatsAppApiProperties props;
    private final RestClient rest;

    public WhatsAppClient(WhatsAppApiProperties props) {
        this.props = props;
        this.rest = RestClient.builder().baseUrl("https://graph.facebook.com").build();
    }

    /** Reply buttons (at most 3). Each button is {id, title}; the id comes back as the customer's reply. */
    public String sendButtons(String phoneNumberId, String to, String body, List<Map<String, String>> buttons) {
        List<Map<String, Object>> actions = buttons.stream().map(b -> Map.<String, Object>of(
                "type", "reply",
                "reply", Map.of("id", b.get("id"), "title", b.get("title")))).toList();
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "interactive",
                "interactive", Map.of(
                        "type", "button",
                        "body", Map.of("text", body),
                        "action", Map.of("buttons", actions))));
    }

    /** A list message (at most 10 rows in total). rows are {id, title}. */
    public String sendList(String phoneNumberId, String to, String body, String buttonLabel, List<Map<String, String>> rows) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "interactive",
                "interactive", Map.of(
                        "type", "list",
                        "body", Map.of("text", body),
                        "action", Map.of(
                                "button", buttonLabel,
                                "sections", List.of(Map.of("title", "Products", "rows", rows))))));
    }

    /** to is the recipient's number as digits only, the form Meta expects */
    public String sendText(String phoneNumberId, String to, String body) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "text",
                "text", Map.of("body", body)));
    }

    /** Sends an approved template. Used outside the 24-hour customer-service window. */
    public String sendTemplate(String phoneNumberId, String to, String name, String language, List<String> params) {
        Map<String, Object> template = Map.of(
                "name", name,
                "language", Map.of("code", language),
                "components", List.of(Map.of(
                        "type", "body",
                        "parameters", params.stream().map(p -> Map.of("type", "text", "text", p)).toList())));
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "template",
                "template", template));
    }

    private String send(String phoneNumberId, Map<String, Object> payload) {
        if (props.accessToken().isBlank()) {
            throw new IllegalStateException("WhatsApp access token is not configured (WA_ACCESS_TOKEN)");
        }
        JsonNode response = rest.post()
                .uri("/{version}/{phoneNumberId}/messages", props.graphVersion(), phoneNumberId)
                .header("Authorization", "Bearer " + props.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(JsonNode.class);
        String id = response == null ? null : response.path("messages").path(0).path("id").asText(null);
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("WhatsApp accepted the request without a message ID");
        }
        return id;
    }
}
