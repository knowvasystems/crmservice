package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.automation.service.FlowLogic.Fallback;
import com.kvs.crm.automation.service.FlowLogic.Policy;
import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.booking.service.SlotMath;
import com.kvs.crm.booking.service.SlotService;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 *
 * Hand-over: start_flow ends this run (COMPLETED, "handed_over") and starts a run of another ACTIVE flow for the same lead, so a
 * flow can be split (an outside-hours flow hands to Lead intake, which hands a buyer to Product sale). The new run's vars hold
 * handed_from and hops, and a chain stops after MAX_HAND_OVERS so two flows can never hand over to each other for ever. A target
 * that is missing, not active, the same flow, or one hand-over too many routes the lead to a rep.
 *
 * Booking (docs/plans/08, Phase 4, built in flows): the lists "days" and "slots" offer the lead's doctor's free days and times
 * (the chosen day and time are kept in the run's vars, as vars.day and vars.slot, with vars.page for "More times"), and
 * book_appointment books the chosen time. {{appointment.datetime}} and {{appointment.doctor}} name the booking in a message.
 *
 * Business hours: a condition on business.open ("true" while the tenant is open) and the text fields
 * {{business.hours}} and {{business.opening}} let a flow send the after-hours reply itself (the after_hours_text step of
 * Lead intake). A flow with such a condition takes that reply over from WhatsAppInboundProcessor (handlesAfterHours).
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
    /**
     * The doctors a flow offers a lead, and accepts as its doctor: those of the lead's product, or every active doctor of
     * its branch while the lead has no product (a flow that asks no product question, as the booking path of Lead
     * intake). Used by the doctors list and by lead.doctor only; count.doctors and the bot keep DOCTOR_OF_PRODUCT.
     */
    static final String DOCTOR_FOR_LEAD = "(COALESCE(x.product, '') = '' OR " + DOCTOR_OF_PRODUCT + ")";
    /** A list holds 10 rows: with more times than fit, 9 show and the 10th row is "More times" */
    static final int SLOTS_PER_PAGE = MAX_LIST_ROWS - 1;
    static final int DAYS_AHEAD = 14;
    /** Hand-overs one customer can go through in a row (outside hours → Lead intake → Product sale is two) */
    static final int MAX_HAND_OVERS = 3;
    static final String MORE_TIMES = "more:";
    static final DateTimeFormatter DAY_TITLE = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);
    static final DateTimeFormatter TIME_TITLE = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);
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
    private final BusinessHours hours;
    private final SlotService slotService;
    private final AppointmentService appointments;
    private final Clock clock;

    public FlowEngine(JdbcTemplate jdbc, ObjectMapper json, ContactMessenger messenger, RoutingEngine routing, LeadBranch leadBranch,
                      BusinessHours hours, SlotService slotService, AppointmentService appointments, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.messenger = messenger;
        this.routing = routing;
        this.leadBranch = leadBranch;
        this.hours = hours;
        this.slotService = slotService;
        this.appointments = appointments;
        this.clock = clock;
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
        if (MORE_TIMES.equals(replyId) && "slots".equals(node.config().path("source").asText())) {
            // "More times": the same question again, one page on
            event(run, "REPLY", node.key(), payload("replyId", replyId, "page", "next"));
            saveVar(run, "page", String.valueOf(page(run) + 1));
            jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
            advance(run, flow, nodes, node.key(), now, true);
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

    /**
     * Whether the new-lead flow this lead would start checks business hours itself (a condition on business.open), so
     * the inbound processor leaves the after-hours reply to it.
     */
    public boolean handlesAfterHours(UUID dealId) {
        return newLeadFlow(dealId).map(f -> Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM flow_node WHERE flow_id = ? AND node_type = 'condition' AND config->>'subject' = 'business.open')",
                Boolean.class, f.id()))).orElse(false);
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
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String metaId = messenger.sendText(run.contactId(), body);
                        record(run, "text", body, metaId, now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_buttons" -> {
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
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
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String label = FlowLogic.text(c.path("button_label"));
                        List<Map<String, String>> list = rows.stream()
                                .map(o -> button(o.replyId(), FlowLogic.truncate(o.title(), ROW_TITLE_MAX))).toList();
                        String metaId = messenger.sendList(run.contactId(), body, label.isBlank() ? "Choose" : label, list);
                        record(run, "interactive", body, metaId, now);
                        return wait(run, node, now);
                    }
                    case "condition" -> {
                        boolean yes = FlowLogic.compare(c.path("operator").asText("equals"),
                                subject(run, c.path("subject").asText(""), now), c.path("value").asText(null));
                        key = yes ? c.path("true_next").asText(null) : c.path("false_next").asText(null);
                    }
                    case "set_field" -> {
                        save(run, c.path("field").asText(""), c.hasNonNull("value") ? c.path("value").asText() : null, now);
                        key = c.path("next").asText(null);
                    }
                    case "book_appointment" -> {
                        String failed = book(run, now);
                        if (failed == null) {
                            key = c.path("next").asText(null);
                        } else if (c.hasNonNull("fail_next") && ("SLOT_TAKEN".equals(failed) || "not_a_slot".equals(failed))) {
                            key = c.path("fail_next").asText();
                        } else {
                            // Anything else (no doctor, already booked): a rep takes it from here
                            end(run, "ROUTED", "booking_failed", now);
                            routeLead(run.dealId(), now);
                            return Outcome.ROUTED;
                        }
                    }
                    case "start_flow" -> {
                        return handOver(run, c.path("flow").asText(null), node.key(), now, routeOnFailure);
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
                            + "WHERE d.active AND " + DOCTOR_FOR_LEAD + " AND d.branch_id = x.branch_id ORDER BY d.name LIMIT ?",
                    (rs, i) -> new Option("doc:" + rs.getString("id"), rs.getString("name"), rs.getString("id"), next),
                    run.dealId(), MAX_LIST_ROWS);
            case "days" -> dayOptions(run, next);
            case "slots" -> slotOptions(run, next);
            case "branches" -> leadBranch.activeBranches().stream().limit(MAX_LIST_ROWS)
                    .map(b -> new Option("branch:" + b.get("id"), String.valueOf(b.get("name")), String.valueOf(b.get("id")), next))
                    .toList();
            default -> staticOptions(c.path("rows"), run, next);
        };
    }

    private List<Option> staticOptions(JsonNode items, Run run, String defaultNext) {
        List<Option> out = new ArrayList<>();
        for (JsonNode b : items) {
            out.add(new Option(b.path("reply_id").asText(), FlowLogic.text(b.path("title")),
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
            case "days" -> "day:";
            case "slots" -> "slot:";
            default -> null;
        };
    }

    /** Saves an answer on the contact or the lead: contact.language, lead.product, lead.quantity, lead.doctor, lead.branch */
    private void save(Run run, String field, String value, Instant now) {
        Timestamp at = Timestamp.from(now);
        if (field.startsWith("vars.")) {
            // A value the flow keeps for later steps (the chosen day and time)
            saveVar(run, field.substring("vars.".length()), value);
            event(run, "SAVED", null, payload("field", field, "value", value));
            return;
        }
        switch (field) {
            case "contact.language" -> jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    "other".equals(value) ? null : value, at, run.contactId());
            case "lead.product" -> jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?", value, at, run.dealId());
            // 1 to 9999 (ck_deals_quantity): anything else is left out, since a violation would abort the whole message
            case "lead.quantity" -> {
                Integer quantity = quantityOf(value);
                if (quantity != null) {
                    jdbc.update("UPDATE deals SET quantity = ?, updated_at = ? WHERE id = ?", quantity, at, run.dealId());
                }
            }
            // Only an active doctor of the lead's product at the lead's branch is accepted; anything else leaves the lead without one
            case "lead.doctor" -> jdbc.update("UPDATE deals SET doctor_id = (SELECT d.id FROM doctor d JOIN deals x ON x.id = ? "
                    + "WHERE d.id = CAST(? AS uuid) AND d.active AND " + DOCTOR_FOR_LEAD + " AND d.branch_id = x.branch_id), "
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

    private static Integer quantityOf(String value) {
        try {
            int q = Integer.parseInt(value == null ? "" : value.trim());
            return q >= 1 && q <= 9999 ? q : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A value a condition step compares */
    private String subject(Run run, String subject, Instant now) {
        return switch (subject) {
            case "business.open" -> String.valueOf(hours.isOpen(now));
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

    // ===== Hand-over to another flow =====

    /**
     * Ends this run and starts the target flow's run for the same lead. The target must be ACTIVE, another flow, and this run
     * must not itself come from a hand-over. Otherwise the lead goes to a rep, never left without an owner.
     */
    private Outcome handOver(Run run, String target, String stepKey, Instant now, boolean routeOnFailure) {
        String id = uuidOrNull(target);
        String problem = null;
        Flow next = null;
        if (id == null) {
            problem = "no_flow";
        } else if (id.equals(run.flowId().toString())) {
            problem = "same_flow";
        } else if (hops(run) >= MAX_HAND_OVERS) {
            problem = "too_many_hand_overs";
        } else {
            next = jdbc.query("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow WHERE id = CAST(? AS uuid) AND status = 'ACTIVE'",
                    (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                            Policy.of(tree(rs.getString("policy")))), id).stream().findFirst().orElse(null);
            if (next == null || next.entryKey() == null) {
                problem = "flow_unavailable";
            }
        }
        if (problem != null) {
            event(run, "ERROR", stepKey, Map.of("error", problem));
            end(run, "ROUTED", problem, now);
            routeLead(run.dealId(), now);
            return Outcome.ROUTED;
        }
        event(run, "HANDED_OVER", stepKey, Map.of("toFlow", id));
        end(run, "COMPLETED", "handed_over", now);
        UUID runId = jdbc.queryForObject("INSERT INTO flow_run (tenant_id, flow_id, flow_version, contact_id, deal_id, current_node_key, vars, "
                        + "started_at, last_advanced_at) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) RETURNING id", UUID.class,
                tenant(), next.id(), next.version(), run.contactId(), run.dealId(), next.entryKey(),
                write(Map.of("handed_from", run.flowId().toString(), "hops", String.valueOf(hops(run) + 1))), Timestamp.from(now), Timestamp.from(now));
        jdbc.update("UPDATE flow SET run_count = run_count + 1, last_run_at = ? WHERE id = ?", Timestamp.from(now), next.id());
        Run started = new Run(runId, next.id(), run.contactId(), run.dealId(), next.entryKey(), 0);
        event(started, "STARTED", next.entryKey(), Map.of("flowVersion", next.version(), "handedFrom", run.flowId().toString()));
        return advance(started, next, nodes(next.id()), next.entryKey(), now, routeOnFailure);
    }

    // ===== Booking =====

    /** The doctor the lead has chosen (or was given), or null */
    private UUID leadDoctor(Run run) {
        List<UUID> rows = jdbc.query("SELECT doctor_id FROM deals WHERE id = ?", (rs, i) -> rs.getObject("doctor_id", UUID.class), run.dealId());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The next days with free times for the lead's doctor, up to 10 rows: "Wed 9 Dec · 4 free". No doctor: no rows. */
    private List<Option> dayOptions(Run run, String next) {
        UUID doctor = leadDoctor(run);
        if (doctor == null) {
            return List.of();
        }
        LocalDate today = LocalDate.now(clock.withZone(BusinessHours.ZONE));
        return slotService.free(doctor, today, today.plusDays(DAYS_AHEAD)).countByDay().entrySet().stream()
                .filter(e -> e.getValue() > 0).limit(MAX_LIST_ROWS)
                .map(e -> new Option("day:" + e.getKey(), DAY_TITLE.format(e.getKey()) + " · " + e.getValue() + " free",
                        e.getKey().toString(), next))
                .toList();
    }

    /**
     * The free times of the chosen day (vars.day), 9 to a page and a "More times" row when more follow. The row for a time
     * is slot:<epoch seconds>, and that is the value kept.
     */
    private List<Option> slotOptions(Run run, String next) {
        UUID doctor = leadDoctor(run);
        String day = var(run, "day");
        if (doctor == null || day == null) {
            return List.of();
        }
        LocalDate date;
        try {
            date = LocalDate.parse(day);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<SlotMath.Slot> free = slotService.free(doctor, date, date).slots();
        int from = Math.min(page(run) * SLOTS_PER_PAGE, free.size());
        List<Option> out = new ArrayList<>();
        for (SlotMath.Slot slot : free.subList(from, Math.min(from + SLOTS_PER_PAGE, free.size()))) {
            long at = slot.startAt().getEpochSecond();
            out.add(new Option("slot:" + at, TIME_TITLE.format(slot.startAt().atZone(BusinessHours.ZONE)), String.valueOf(at), next));
        }
        if (from + SLOTS_PER_PAGE < free.size()) {
            out.add(new Option(MORE_TIMES, "More times", null, null));
        }
        return out;
    }

    /**
     * Books the time kept in vars.slot. Returns null when it is booked, otherwise the reason code (SLOT_TAKEN and
     * not_a_slot mean "ask for another time"). The booking is real: an appointment for the lead's doctor, shown in
     * Appointments and on the lead.
     */
    private String book(Run run, Instant now) {
        String slot = var(run, "slot");
        try {
            Instant start = Instant.ofEpochSecond(Long.parseLong(slot));
            UUID id = appointments.bookForCustomer(run.dealId(), start);
            event(run, "BOOKED", null, payload("appointmentId", id.toString(), "startAt", start.toString()));
            return null;
        } catch (ApiException e) {
            event(run, "BOOKING_FAILED", null, payload("code", e.code(), "message", e.getMessage()));
            return e.code();
        } catch (NumberFormatException e) {
            event(run, "BOOKING_FAILED", null, payload("code", "no_slot", "message", "No time was chosen"));
            return "no_slot";
        }
    }

    /** A value kept for later steps in this run */
    private String var(Run run, String key) {
        List<String> rows = jdbc.queryForList("SELECT vars ->> ? FROM flow_run WHERE id = ?", String.class, key, run.id());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** How many hand-overs led to this run */
    private int hops(Run run) {
        try {
            String h = var(run, "hops");
            return h == null ? 0 : Integer.parseInt(h);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private int page(Run run) {
        try {
            String p = var(run, "page");
            return p == null ? 0 : Math.max(0, Integer.parseInt(p));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Keeps a value for later steps. Choosing another day starts its times at the first page. */
    private void saveVar(Run run, String key, String value) {
        if (!key.matches("[a-z0-9_]{1,30}")) {
            log.warn("Flow tried to keep a value under a bad name {}", key);
            return;
        }
        jdbc.update("UPDATE flow_run SET vars = jsonb_set(vars, ARRAY[?], to_jsonb(CAST(? AS text)), true) WHERE id = ?", key, value, run.id());
        if ("day".equals(key)) {
            jdbc.update("UPDATE flow_run SET vars = vars - 'page' WHERE id = ?", run.id());
        }
    }

    /**
     * Fills {{contact.firstName}}, {{lead.product}}, {{business.hours}} (the tenant's hours in words) and
     * {{business.opening}} (the next opening after now), {{appointment.datetime}} and {{appointment.doctor}} (the lead's booked time) in a text
     */
    private String fill(String text, Run run, Instant now) {
        if (text == null || !text.contains("{{")) {
            return text;
        }
        String out = text;
        if (out.contains("{{contact.firstName}}")) {
            String name = one("SELECT name FROM contacts WHERE id = ?", run.contactId());
            String first = name == null || name.isBlank() ? "" : name.trim().split("\\s+")[0];
            out = out.replace("{{contact.firstName}}", first);
        }
        if (out.contains("{{lead.quantity}}")) {
            String quantity = one("SELECT quantity::text FROM deals WHERE id = ?", run.dealId());
            out = out.replace("{{lead.quantity}}", quantity == null ? "" : quantity);
        }
        if (out.contains("{{lead.product}}")) {
            String product = one("SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.code = d.product AND s.type = 'PRODUCT' "
                    + "WHERE d.id = ?", run.dealId());
            out = out.replace("{{lead.product}}", product == null ? "" : product);
        }
        if (out.contains("{{appointment.")) {
            List<Map<String, Object>> booked = jdbc.queryForList("SELECT a.start_at, d.name FROM appointment a JOIN doctor d ON d.id = a.doctor_id "
                    + "WHERE a.deal_id = ? AND a.status IN ('BOOKED','CONFIRMED') ORDER BY a.created_at DESC LIMIT 1", run.dealId());
            String when = booked.isEmpty() ? "" : TemplateService.appointmentDateTime(((Timestamp) booked.get(0).get("start_at")).toInstant());
            String doctor = booked.isEmpty() ? "" : String.valueOf(booked.get(0).get("name"));
            out = out.replace("{{appointment.datetime}}", when).replace("{{appointment.doctor}}", doctor);
        }
        if (out.contains("{{business.")) {
            BusinessHours.Week week = hours.week();
            out = out.replace("{{business.hours}}", week.describe()).replace("{{business.opening}}", week.describeOpening(now));
        }
        return out;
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
