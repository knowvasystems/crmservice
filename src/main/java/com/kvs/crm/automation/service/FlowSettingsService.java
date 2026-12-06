package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.automation.service.BotSettingsService.Texts;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which engine answers a new lead (plan 16): the fixed bot (BOT, the default) or the flows (FLOW). Turning flows on
 * creates the "Lead intake" flow from the Bot page's texts when the tenant has no active new-lead flow, so the customer
 * is asked the same questions as before.
 */
@Service
public class FlowSettingsService {

    public static final String LEAD_INTAKE = "Lead intake";
    static final String DOCTOR_QUESTION_HI = "आप किस डॉक्टर से मिलना चाहेंगे?";
    static final String LANGUAGE_QUESTION_HI = "नमस्ते! आप किस भाषा में बात करना चाहेंगे?";
    static final String LABEL_ENGLISH_HI = "अंग्रेज़ी";
    static final String LABEL_HINDI_HI = "हिंदी";
    static final String LABEL_OTHER_HI = "अन्य";
    static final String PRODUCT_QUESTION_HI = "आप किस उत्पाद में रुचि रखते हैं?";
    static final String BRANCH_QUESTION_HI = "आप किस शाखा में आना चाहेंगे?";

    public record EngineBody(String engine) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final BotSettingsService botSettings;
    private final ObjectMapper json;
    private final Clock clock;

    public FlowSettingsService(JdbcTemplate jdbc, LeadAccess access, BotSettingsService botSettings, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.botSettings = botSettings;
        this.json = json;
        this.clock = clock;
    }

    /** Whether new leads go through flows. Read on every new lead, so it does not check who is asking. */
    public boolean useFlows() {
        List<String> rows = jdbc.queryForList("SELECT engine FROM flow_settings WHERE tenant_id = ?", String.class, tenant());
        return !rows.isEmpty() && "FLOW".equals(rows.get(0));
    }

    /** Managers can read which engine is on (the Flows page shows it read-only); only admins change it. */
    public Map<String, Object> engine(UserRef caller) {
        access.requireManager(caller);
        return describe();
    }

    @Transactional
    public Map<String, Object> setEngine(UserRef caller, EngineBody body) {
        access.requireAdmin(caller);
        String engine = body == null || body.engine() == null ? "" : body.engine().trim().toUpperCase();
        if (!"BOT".equals(engine) && !"FLOW".equals(engine)) {
            throw ApiException.badRequest("bad_engine", "The engine is BOT or FLOW");
        }
        Instant now = clock.instant();
        if ("FLOW".equals(engine)) {
            ensureLeadIntake(caller.id(), now);
        }
        jdbc.update("INSERT INTO flow_settings (tenant_id, engine, updated_at, updated_by) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET engine = EXCLUDED.engine, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by",
                tenant(), engine, Timestamp.from(now), caller.id());
        return describe();
    }

    /**
     * The active new-lead flow for every branch, created from the Bot page's texts when there is none. Returns its id.
     */
    public UUID ensureLeadIntake(UUID by, Instant now) {
        List<UUID> existing = jdbc.queryForList("SELECT id FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' AND branch_id IS NULL",
                UUID.class);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        Timestamp at = Timestamp.from(now);
        // Same behaviour as the bot: free text or a reply that matches nothing routes at once; silence for 2 minutes routes
        UUID flow = jdbc.queryForObject("INSERT INTO flow (tenant_id, name, description, status, trigger_type, entry_node_key, fallback_policy, "
                        + "created_by, updated_by, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', 'NEW_LEAD', 'start', "
                        + "'{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}'::jsonb, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenant(), LEAD_INTAKE, "Language, product, branch and doctor, then the lead goes to a rep (the former bot)",
                by, by, at, at);
        int y = 0;
        for (Map.Entry<String, ObjectNode> node : leadIntakeNodes(botSettings.current()).entrySet()) {
            jdbc.update("INSERT INTO flow_node (flow_id, node_key, node_type, config, position_x, position_y) VALUES (?, ?, ?, CAST(? AS jsonb), 0, ?)",
                    flow, node.getKey(), node.getValue().remove("type").asText(), node.getValue().toString(), y);
            y += 120;
        }
        return flow;
    }

    /**
     * The Lead intake steps, in order, keyed by node_key. Each value holds its "type" (removed before saving) and config.
     * The language and product questions are the admin's texts from the Bot page.
     */
    Map<String, ObjectNode> leadIntakeNodes(BotSettingsService.Texts texts) {
        Map<String, ObjectNode> nodes = new LinkedHashMap<>();
        nodes.put("start", node("start").put("next", "ask_language"));

        ObjectNode language = node("send_buttons").put("save_to", "contact.language");
        language.set("text", withHindi(texts.languageQuestion(), Texts.DEFAULTS.languageQuestion(), LANGUAGE_QUESTION_HI));
        ArrayNode buttons = language.putArray("buttons");
        buttons.add(json.createObjectNode().put("reply_id", "lang:en").put("value", "en").put("next", "ask_product")
                .set("title", withHindi(texts.labelEnglish(), Texts.DEFAULTS.labelEnglish(), LABEL_ENGLISH_HI)));
        buttons.add(json.createObjectNode().put("reply_id", "lang:hi").put("value", "hi").put("next", "ask_product")
                .set("title", withHindi(texts.labelHindi(), Texts.DEFAULTS.labelHindi(), LABEL_HINDI_HI)));
        buttons.add(json.createObjectNode().put("reply_id", "lang:other").put("value", "other").put("next", "ask_product")
                .set("title", withHindi(texts.labelOther(), Texts.DEFAULTS.labelOther(), LABEL_OTHER_HI)));
        nodes.put("ask_language", language);

        // Then the branch, before the doctor: a doctor works at one branch, so the doctor list is that branch's doctors
        ObjectNode product = node("send_list").put("source", "products").put("save_to", "lead.product")
                .put("next", "ask_branch").put("empty_next", "ask_branch");
        product.set("text", withHindi(texts.productQuestion(), Texts.DEFAULTS.productQuestion(), PRODUCT_QUESTION_HI));
        product.set("button_label", both("Choose", "चुनें"));
        nodes.put("ask_product", product);

        // Asked only with 2 or more active branches; the lead's branch is the one it is moved to, or its own
        ObjectNode branch = node("send_list").put("source", "branches").put("save_to", "lead.branch").put("when_one", "skip")
                .put("next", "ask_doctor").put("empty_next", "ask_doctor");
        branch.set("text", withHindi(texts.branchQuestion(), Texts.DEFAULT_BRANCH_QUESTION, BRANCH_QUESTION_HI));
        branch.set("button_label", both("Choose", "चुनें"));
        nodes.put("ask_branch", branch);

        // The doctors of the product at the lead's branch. With one of them, the lead gets that doctor without a question (as the bot did)
        ObjectNode doctor = node("send_list").put("source", "doctors").put("save_to", "lead.doctor").put("when_one", "pick")
                .put("next", "route").put("empty_next", "route");
        doctor.set("text", both(BotService.DOCTOR_QUESTION, DOCTOR_QUESTION_HI));
        doctor.set("button_label", both("Choose", "चुनें"));
        nodes.put("ask_doctor", doctor);

        nodes.put("route", node("route"));
        return nodes;
    }

    private Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engine", useFlows() ? "FLOW" : "BOT");
        List<UUID> lead = jdbc.queryForList("SELECT id FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' AND branch_id IS NULL",
                UUID.class);
        m.put("leadFlowId", lead.isEmpty() ? null : lead.get(0));
        return m;
    }

    private ObjectNode node(String type) {
        return json.createObjectNode().put("type", type);
    }

    private ObjectNode en(String text) {
        return json.createObjectNode().put("en", text);
    }

    private ObjectNode both(String en, String hi) {
        return json.createObjectNode().put("en", en).put("hi", hi);
    }

    /**
     * English from the admin's text, with the Hindi default only while the admin has kept the built-in English. A
     * changed English text has no Hindi until someone writes one, so the checks panel warns about it.
     */
    private ObjectNode withHindi(String en, String defaultEn, String defaultHi) {
        return en.equals(defaultEn) ? both(en, defaultHi) : en(en);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
