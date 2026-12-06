package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.automation.service.FlowLogic.Fallback;
import com.kvs.crm.automation.service.FlowLogic.Policy;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Runs WhatsApp flows (plan 16): walks a customer through a flow's steps, stopping at each step that waits for a tap,
 * and hands the lead to routing at the end. One ACTIVE run per contact (a partial unique index). Callers hold the
 * sender's advisory lock (WhatsAppInboundProcessor), so two messages from one customer are applied in order.
 *
 * Steps (flow_node.node_type): start, send_message, send_buttons, send_list (static rows, or rows from products,
 * doctors or branches), condition, set_field, route, end. Edges are node keys in each step's config.
 */
@Slf4j
@Service
public class FlowEngine {

    /** Most steps run for one customer message; the validator refuses longer chains (plan 16) */
    static final int MAX_STEPS = 25;
    static final int MAX_LIST_ROWS = 10;
    /**
     * A doctor is of the lead's product when the doctor's speciality, written as a code (lower case, other characters
     * joined by hyphens, as Settings makes a product code: "General physician" is "general-physician"), is the product's
     * code. Joined to the lead's deal as x; the doctor's branch is checked beside it.
     */
    static final String DOCTOR_OF_PRODUCT = "trim(both '-' from regexp_replace(lower(d.speciality), '[^a-z0-9]+', '-', 'g')) = x.product";
    static final int BUTTON_TITLE_MAX = 20;
    static final int ROW_TITLE_MAX = 24;

    /** How a run ended up after advancing */
    enum Outcome { WAITING, ROUTED, COMPLETED, FAILED }

    record Flow(UUID id, int version, String entryKey, Policy policy) {
    }

    record Node(String key, String type, JsonNode config) {
    }

    record Run(UUID id, UUID flowId, UUID contactId, UUID dealId, String currentKey, int reprompts) {
    }

    /** One option the customer can tap: its reply id, label, the value it saves, and the step it leads to */
    record Option(String replyId, String title, String value, String next) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ContactMessenger messenger;
    private final RoutingEngine routing;
    private final LeadBranch leadBranch;

    public FlowEngine(JdbcTemplate jdbc, ObjectMapper json, ContactMessenger messenger, RoutingEngine routing, LeadBranch leadBranch) {
        this.jdbc = jdbc;
        this.json = json;
        this.messenger = messenger;
        this.routing = routing;
        this.leadBranch = leadBranch;
    }

    // ===== Entry points =====

    /**
     * Starts the active new-lead flow for a lead just created. Returns false when there is no such flow, or when the
     * flow failed before routing: the caller then routes the lead at once (as with the bot).
     */
    public boolean startNewLead(UUID contactId, UUID dealId, UUID conversationId, Instant now) {
        Flow flow = newLeadFlow(dealId).orElse(null);
        if (flow == null || flow.entryKey() == null) {
            return false;
        }
        // A new lead replaces whatever this customer was going through
        for (Run old : activeRuns("contact_id = ?", contactId)) {
            end(old, "TAKEN_OVER", "new_lead", now);
        }
        UUID runId;
        try {
            runId = jdbc.queryForObject("INSERT INTO flow_run (tenant_id, flow_id, flow_version, contact_id, deal_id, current_node_key, "
                            + "started_at, last_advanced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id", UUID.class,
                    tenant(), flow.id(), flow.version(), contactId, dealId, flow.entryKey(), Timestamp.from(now), Timestamp.from(now));
        } catch (DuplicateKeyException e) {
            // Another delivery started a run for this customer at the same moment: that one goes on
            return true;
        }
        jdbc.update("UPDATE flow SET run_count = run_count + 1, last_run_at = ? WHERE id = ?", Timestamp.from(now), flow.id());
        Run run = new Run(runId, flow.id(), contactId, dealId, flow.entryKey(), 0);
        event(run, "STARTED", flow.entryKey(), Map.of("flowVersion", flow.version()));
        Outcome outcome = advance(run, flow, nodes(flow.id()), flow.entryKey(), now, false);
        return outcome != Outcome.FAILED;
    }

    /**
     * A customer message for a contact in a flow. replyId is the button or list row tapped, or null for free text.
     * Returns false when the contact has no active run, so the caller can try the bot.
     */
    public boolean onCustomerReply(UUID contactId, String replyId, Instant now) {
        Run run = activeRuns("contact_id = ?", contactId).stream().findFirst().orElse(null);
        if (run == null) {
            return false;
        }
        Flow flow = flow(run.flowId());
        Map<String, Node> nodes = nodes(run.flowId());
        Node node = nodes.get(run.currentKey());
        if (node == null) {
            // The step was removed by an edit since the run reached it
            end(run, "ROUTED", "flow_changed", now);
            routeLead(run.dealId(), now);
            return true;
        }
        Option picked = replyId == null ? null : options(node, run).stream()
                .filter(o -> optionMatches(node, o, replyId)).findFirst().orElse(null);
        if (picked != null) {
            String value = valueOf(node, picked, replyId);
            event(run, "REPLY", node.key(), payload("replyId", replyId, "value", value));
            String field = node.config().path("save_to").asText(null);
            if (field != null) {
                save(run, field, value, now);
            }
            jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
            advance(run, flow, nodes, picked.next(), now, true);
            return true;
        }
        event(run, "REPLY", node.key(), payload("replyId", replyId, "matched", "false"));
        Fallback action = FlowLogic.decide(flow.policy(), run.reprompts());
        event(run, "FALLBACK", node.key(), Map.of("action", action.name()));
        switch (action) {
            case IGNORE -> { }
            case REPROMPT -> {
                jdbc.update("UPDATE flow_run SET reprompt_count = reprompt_count + 1 WHERE id = ?", run.id());
                advance(run, flow, nodes, node.key(), now, true);
            }
            case END -> end(run, "COMPLETED", "unknown_reply", now);
            case ROUTE -> {
                end(run, "ROUTED", "unknown_reply", now);
                routeLead(run.dealId(), now);
            }
        }
        return true;
    }

    /** Ends the runs that waited longer than their flow's timeout, and routes their leads. Returns how many. */
    public int expireStale(Instant now) {
        List<Map<String, Object>> waiting = jdbc.queryForList("SELECT r.id, f.fallback_policy::text AS policy, r.last_advanced_at "
                + "FROM flow_run r JOIN flow f ON f.id = r.flow_id WHERE r.status = 'ACTIVE'");
        int ended = 0;
        for (Map<String, Object> row : waiting) {
            Policy policy = Policy.of(tree((String) row.get("policy")));
            Instant last = ((Timestamp) row.get("last_advanced_at")).toInstant();
            if (last.plus(Duration.ofMinutes(policy.timeoutMinutes())).isAfter(now)) {
                continue;
            }
            Run run = activeRuns("id = ?", row.get("id")).stream().findFirst().orElse(null);
            if (run == null) {
                continue;
            }
            event(run, "TIMEOUT", run.currentKey(), Map.of("minutes", policy.timeoutMinutes()));
            end(run, "TIMED_OUT", "timeout", now);
            routeLead(run.dealId(), now);
            ended++;
        }
        return ended;
    }

    /** A rep wrote in the conversation: the flow stops, so the customer is not asked anything more by the flow */
    public void takeOver(UUID conversationId, Instant now) {
        for (Run run : activeRuns("deal_id IN (SELECT id FROM deals WHERE conversation_id = ?)", conversationId)) {
            event(run, "TAKEN_OVER", run.currentKey(), Map.of());
            end(run, "TAKEN_OVER", "rep_replied", now);
        }
    }

    /** Whether this contact is in a flow now */
    public boolean inFlow(UUID contactId) {
        return !activeRuns("contact_id = ?", contactId).isEmpty();
    }

    // ===== Walking the steps =====

    /**
     * Runs steps from key until one waits for the customer or the run ends. A failed send ends the run; with
     * routeOnFailure it also routes the lead (the start leaves that to its caller).
     */
    Outcome advance(Run run, Flow flow, Map<String, Node> nodes, String key, Instant now, boolean routeOnFailure) {
        String language = contactLanguage(run.contactId());
        for (int step = 0; step < MAX_STEPS; step++) {
            Node node = key == null ? null : nodes.get(key);
            if (node == null) {
                event(run, "ERROR", key, Map.of("error", "missing_step"));
                end(run, "ROUTED", "missing_step", now);
                routeLead(run.dealId(), now);
                return Outcome.ROUTED;
            }
            JsonNode c = node.config();
            try {
                switch (node.type()) {
                    case "start" -> key = c.path("next").asText(null);
                    case "send_message" -> {
                        String body = fill(FlowLogic.text(c.path("text"), language), run);
                        String metaId = messenger.sendText(run.contactId(), body);
                        record(run, "text", body, metaId, now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_buttons" -> {
                        String body = fill(FlowLogic.text(c.path("text"), language), run);
                        List<Map<String, String>> buttons = options(node, run).stream()
                                .map(o -> button(o.replyId(), FlowLogic.truncate(o.title(), BUTTON_TITLE_MAX))).toList();
                        String metaId = messenger.sendButtons(run.contactId(), body, buttons);
                        record(run, "interactive", body, metaId, now);
                        return wait(run, node, now);
                    }
                    case "send_list" -> {
                        List<Option> rows = options(node, run);
                        String whenOne = c.path("when_one").asText("ask");
                        if (rows.isEmpty()) {
                            event(run, "SKIPPED", node.key(), Map.of("rows", 0));
                            key = c.hasNonNull("empty_next") ? c.path("empty_next").asText() : c.path("next").asText(null);
                            continue;
                        }
                        if (rows.size() == 1 && !"ask".equals(whenOne)) {
                            // One choice: "pick" takes it without asking (one doctor), "skip" moves on (one branch)
                            event(run, "SKIPPED", node.key(), Map.of("rows", 1, "when_one", whenOne));
                            if ("pick".equals(whenOne) && c.hasNonNull("save_to")) {
                                save(run, c.path("save_to").asText(), rows.get(0).value(), now);
                            }
                            key = rows.get(0).next();
                            continue;
                        }
                        String body = fill(FlowLogic.text(c.path("text"), language), run);
                        String label = FlowLogic.text(c.path("button_label"), language);
                        List<Map<String, String>> list = rows.stream()
                                .map(o -> button(o.replyId(), FlowLogic.truncate(o.title(), ROW_TITLE_MAX))).toList();
                        String metaId = messenger.sendList(run.contactId(), body, label.isBlank() ? "Choose" : label, list);
                        record(run, "interactive", body, metaId, now);
                        return wait(run, node, now);
                    }
                    case "condition" -> {
                        boolean yes = FlowLogic.compare(c.path("operator").asText("equals"),
                                subject(run, c.path("subject").asText("")), c.path("value").asText(null));
                        key = yes ? c.path("true_next").asText(null) : c.path("false_next").asText(null);
                    }
                    case "set_field" -> {
                        save(run, c.path("field").asText(""), c.hasNonNull("value") ? c.path("value").asText() : null, now);
                        key = c.path("next").asText(null);
                    }
                    case "route" -> {
                        event(run, "ROUTED", node.key(), Map.of());
                        end(run, "ROUTED", "route", now);
                        routeLead(run.dealId(), now);
                        return Outcome.ROUTED;
                    }
                    case "end" -> {
                        event(run, "COMPLETED", node.key(), Map.of());
                        end(run, "COMPLETED", "end", now);
                        return Outcome.COMPLETED;
                    }
                    default -> {
                        event(run, "ERROR", node.key(), Map.of("error", "unknown_step_type", "type", node.type()));
                        end(run, "ROUTED", "unknown_step_type", now);
                        routeLead(run.dealId(), now);
                        return Outcome.ROUTED;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Flow step {} failed, ending the run: {}", node.key(), e.getMessage());
                event(run, "ERROR", node.key(), Map.of("error", String.valueOf(e.getMessage())));
                end(run, "FAILED", "send_failed", now);
                if (routeOnFailure) {
                    routeLead(run.dealId(), now);
                }
                return Outcome.FAILED;
            }
        }
        event(run, "ERROR", key, Map.of("error", "too_many_steps"));
        end(run, "ROUTED", "too_many_steps", now);
        routeLead(run.dealId(), now);
        return Outcome.ROUTED;
    }

    private Outcome wait(Run run, Node node, Instant now) {
        jdbc.update("UPDATE flow_run SET current_node_key = ?, last_advanced_at = ? WHERE id = ?", node.key(), Timestamp.from(now), run.id());
        event(run, "SENT", node.key(), Map.of());
        return Outcome.WAITING;
    }

    /** The options of a button or list step: its static buttons or rows, or rows from the tenant's data */
    List<Option> options(Node node, Run run) {
        JsonNode c = node.config();
        String next = c.path("next").asText(null);
        String source = c.path("source").asText("static");
        if ("send_buttons".equals(node.type())) {
            return staticOptions(c.path("buttons"), run, next);
        }
        return switch (source) {
            case "products" -> jdbc.query("SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY code LIMIT ?",
                    (rs, i) -> new Option("prod:" + rs.getString("code"), rs.getString("label"), rs.getString("code"), next), MAX_LIST_ROWS);
            case "doctors" -> jdbc.query("SELECT d.id, d.name FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.active AND " + DOCTOR_OF_PRODUCT + " AND d.branch_id = x.branch_id ORDER BY d.name LIMIT ?",
                    (rs, i) -> new Option("doc:" + rs.getString("id"), rs.getString("name"), rs.getString("id"), next),
                    run.dealId(), MAX_LIST_ROWS);
            case "branches" -> leadBranch.activeBranches().stream().limit(MAX_LIST_ROWS)
                    .map(b -> new Option("branch:" + b.get("id"), String.valueOf(b.get("name")), String.valueOf(b.get("id")), next))
                    .toList();
            default -> staticOptions(c.path("rows"), run, next);
        };
    }

    private List<Option> staticOptions(JsonNode items, Run run, String defaultNext) {
        String language = contactLanguage(run.contactId());
        List<Option> out = new ArrayList<>();
        for (JsonNode b : items) {
            out.add(new Option(b.path("reply_id").asText(), FlowLogic.text(b.path("title"), language),
                    b.hasNonNull("value") ? b.path("value").asText() : null,
                    b.hasNonNull("next") ? b.path("next").asText() : defaultNext));
        }
        return out;
    }

    /**
     * Whether a reply picks this option. A data list also accepts any reply with its prefix (prod:, doc:, branch:), as
     * the bot did: the value is checked where it is saved (a doctor must be of the product; a branch must exist).
     */
    private static boolean optionMatches(Node node, Option option, String replyId) {
        if (option.replyId().equals(replyId)) {
            return true;
        }
        String prefix = prefixOf(node.config().path("source").asText("static"));
        return prefix != null && replyId.startsWith(prefix);
    }

    private static String valueOf(Node node, Option option, String replyId) {
        String prefix = prefixOf(node.config().path("source").asText("static"));
        if (prefix != null && replyId.startsWith(prefix)) {
            return replyId.substring(prefix.length());
        }
        return option.value();
    }

    private static String prefixOf(String source) {
        return switch (source) {
            case "products" -> "prod:";
            case "doctors" -> "doc:";
            case "branches" -> "branch:";
            default -> null;
        };
    }

    /** Saves an answer on the contact or the lead: contact.language, lead.product, lead.doctor, lead.branch */
    private void save(Run run, String field, String value, Instant now) {
        Timestamp at = Timestamp.from(now);
        switch (field) {
            case "contact.language" -> jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    "other".equals(value) ? null : value, at, run.contactId());
            case "lead.product" -> jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?", value, at, run.dealId());
            // Only an active doctor of the lead's product at the lead's branch is accepted; anything else leaves the lead without one
            case "lead.doctor" -> jdbc.update("UPDATE deals SET doctor_id = (SELECT d.id FROM doctor d JOIN deals x ON x.id = ? "
                    + "WHERE d.id = CAST(? AS uuid) AND d.active AND " + DOCTOR_OF_PRODUCT + " AND d.branch_id = x.branch_id), "
                    + "updated_at = ? WHERE id = ?",
                    run.dealId(), uuidOrNull(value), at, run.dealId());
            case "lead.branch" -> {
                UUID branch = uuidOrNull(value) == null ? null : UUID.fromString(value);
                try {
                    if (branch != null) {
                        leadBranch.move(run.dealId(), branch, now);
                    }
                } catch (IllegalArgumentException e) {
                    log.warn("Flow got a branch reply it could not use: {}", value);
                }
            }
            default -> log.warn("Flow tried to save an unknown field {}", field);
        }
        event(run, "SAVED", null, payload("field", field, "value", value));
    }

    /** A value a condition step compares */
    private String subject(Run run, String subject) {
        return switch (subject) {
            case "contact.language" -> contactLanguage(run.contactId());
            case "lead.product" -> one("SELECT product FROM deals WHERE id = ?", run.dealId());
            case "lead.doctor" -> one("SELECT doctor_id::text FROM deals WHERE id = ?", run.dealId());
            case "count.doctors" -> one("SELECT count(*)::text FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.active AND " + DOCTOR_OF_PRODUCT + " AND d.branch_id = x.branch_id",
                    run.dealId());
            case "count.branches" -> String.valueOf(leadBranch.activeBranches().size());
            default -> null;
        };
    }

    /** Fills {{contact.firstName}} and {{lead.product}} in a text */
    private String fill(String text, Run run) {
        if (text == null || !text.contains("{{")) {
            return text;
        }
        String name = one("SELECT name FROM contacts WHERE id = ?", run.contactId());
        String first = name == null || name.isBlank() ? "" : name.trim().split("\\s+")[0];
        String product = one("SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.code = d.product AND s.type = 'PRODUCT' "
                + "WHERE d.id = ?", run.dealId());
        return text.replace("{{contact.firstName}}", first).replace("{{lead.product}}", product == null ? "" : product);
    }

    // ===== Storage =====

    private Optional<Flow> newLeadFlow(UUID dealId) {
        return jdbc.query("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow "
                        + "WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' "
                        + "AND (branch_id IS NULL OR branch_id = (SELECT branch_id FROM deals WHERE id = ?)) "
                        + "ORDER BY branch_id NULLS LAST LIMIT 1",
                (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                        Policy.of(tree(rs.getString("policy")))), dealId).stream().findFirst();
    }

    private Flow flow(UUID id) {
        return jdbc.queryForObject("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow WHERE id = ?",
                (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                        Policy.of(tree(rs.getString("policy")))), id);
    }

    Map<String, Node> nodes(UUID flowId) {
        Map<String, Node> out = new LinkedHashMap<>();
        jdbc.query("SELECT node_key, node_type, config::text AS config FROM flow_node WHERE flow_id = ?", rs -> {
            out.put(rs.getString("node_key"), new Node(rs.getString("node_key"), rs.getString("node_type"), tree(rs.getString("config"))));
        }, flowId);
        return out;
    }

    private List<Run> activeRuns(String where, Object arg) {
        return jdbc.query("SELECT id, flow_id, contact_id, deal_id, current_node_key, reprompt_count FROM flow_run WHERE status = 'ACTIVE' AND " + where,
                (rs, i) -> new Run(rs.getObject("id", UUID.class), rs.getObject("flow_id", UUID.class), rs.getObject("contact_id", UUID.class),
                        rs.getObject("deal_id", UUID.class), rs.getString("current_node_key"), rs.getInt("reprompt_count")), arg);
    }

    private void end(Run run, String status, String reason, Instant now) {
        jdbc.update("UPDATE flow_run SET status = ?, end_reason = ?, ended_at = ? WHERE id = ? AND status = 'ACTIVE'",
                status, reason, Timestamp.from(now), run.id());
    }

    /** Routes the lead, unless it was closed or already has an owner (as the bot's finish) */
    private void routeLead(UUID dealId, Instant now) {
        if (dealId == null) {
            return;
        }
        Boolean unowned = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deals WHERE id = ? AND status = 'open' AND assigned_to IS NULL)", Boolean.class, dealId);
        if (Boolean.TRUE.equals(unowned)) {
            routing.route(dealId, Set.of(), "NEW", now);
        }
    }

    /** Stores what the flow sent in the lead's conversation, read now because a branch move can change it */
    private void record(Run run, String type, String body, String metaId, Instant now) {
        UUID conversation = jdbc.queryForObject("SELECT conversation_id FROM deals WHERE id = ?", UUID.class, run.dealId());
        if (conversation != null) {
            messenger.recordBotMessage(conversation, type, body, metaId, now);
        }
    }

    private void event(Run run, String type, String nodeKey, Map<String, ?> payload) {
        jdbc.update("INSERT INTO flow_run_event (run_id, event_type, node_key, payload) VALUES (?, ?, ?, CAST(? AS jsonb))",
                run.id(), type, nodeKey, write(payload));
    }

    private String contactLanguage(UUID contactId) {
        return one("SELECT language FROM contacts WHERE id = ?", contactId);
    }

    private String one(String sql, Object arg) {
        List<String> rows = jdbc.queryForList(sql, String.class, arg);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private JsonNode tree(String text) {
        try {
            return text == null ? json.createObjectNode() : json.readTree(text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private String write(Map<String, ?> payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** A map that allows null values (Map.of does not) */
    private static Map<String, Object> payload(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new HashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    private static String uuidOrNull(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> button(String id, String title) {
        return Map.of("id", id, "title", title);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
