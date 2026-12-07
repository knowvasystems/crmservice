package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.automation.service.FlowSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.SCHEMA;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Every bot scenario of BotIT again, with flows switched on (plan 16, Phase 1): the "Lead intake" flow made from the
 * Bot page's texts must ask the same questions, save the same answers and route the same way as the bot.
 */
class FlowBotIT extends BotIT {

    @Autowired FlowSettingsService flowSettings;

    @BeforeEach
    void useFlows() {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_settings (tenant_id, engine) VALUES (?, 'FLOW')", TENANT);
        TenantContext.runAs(TENANT, () -> flowSettings.ensureLeadIntake(null, NOW));
    }

    @Override
    protected boolean flowsOn() {
        return true;
    }

    /** The bot's step names from the run: the waiting step's key in capitals, or DONE once the run has ended */
    @Override
    protected String step() {
        List<Map<String, Object>> runs = jdbc.queryForList("SELECT status, current_node_key FROM " + SCHEMA
                + ".flow_run WHERE contact_id = ? ORDER BY started_at DESC LIMIT 1", contact);
        if (runs.isEmpty()) {
            return null;
        }
        return "ACTIVE".equals(runs.get(0).get("status")) ? ((String) runs.get(0).get("current_node_key")).toUpperCase() : "DONE";
    }

    @Test
    void theRunRecordsWhatHappened() {
        UUID deal = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".deals WHERE contact_id = ?", UUID.class, contact);
        UUID conversation = jdbc.queryForObject("SELECT conversation_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:hi", NOW));
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:product-a", NOW));

        assertThat(jdbc.queryForObject("SELECT end_reason FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("route");
        assertThat(jdbc.queryForList("SELECT event_type FROM " + SCHEMA + ".flow_run_event e JOIN " + SCHEMA
                + ".flow_run r ON r.id = e.run_id WHERE r.contact_id = ? ORDER BY e.id", String.class, contact))
                .startsWith("STARTED", "SENT", "REPLY").contains("SAVED", "ROUTED");
    }

    @Test
    void aRepWhoWritesStopsTheFlow() {
        UUID deal = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".deals WHERE contact_id = ?", UUID.class, contact);
        UUID conversation = jdbc.queryForObject("SELECT conversation_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.BTN9");
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.takeOver(conversation, NOW));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("TAKEN_OVER");
        // The next tap no longer moves a flow; the lead stays where the rep has it
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));
        assertThat(jdbc.queryForObject("SELECT language FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact)).isNull();
    }

    @Autowired com.kvs.crm.automation.service.FlowEngine flows;
}
