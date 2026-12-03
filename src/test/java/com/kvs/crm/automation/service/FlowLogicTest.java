package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.automation.service.FlowLogic.Fallback;
import com.kvs.crm.automation.service.FlowLogic.Policy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The flow engine's decisions without a database (plan 16) */
class FlowLogicTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void anUnknownReplyIsAskedAgainThenRouted() {
        Policy p = new Policy("REPROMPT", 2, 2, "ROUTE");

        assertThat(FlowLogic.decide(p, 0)).isEqualTo(Fallback.REPROMPT);
        assertThat(FlowLogic.decide(p, 1)).isEqualTo(Fallback.REPROMPT);
        assertThat(FlowLogic.decide(p, 2)).isEqualTo(Fallback.ROUTE);
        assertThat(FlowLogic.decide(new Policy("REPROMPT", 1, 2, "END"), 1)).isEqualTo(Fallback.END);
        assertThat(FlowLogic.decide(new Policy("ROUTE", 2, 2, "ROUTE"), 0)).isEqualTo(Fallback.ROUTE);
        assertThat(FlowLogic.decide(new Policy("IGNORE", 2, 2, "ROUTE"), 9)).isEqualTo(Fallback.IGNORE);
    }

    @Test
    void aBrokenPolicyFallsBackToTheDefaults() throws Exception {
        assertThat(Policy.of(null)).isEqualTo(Policy.DEFAULT);
        Policy p = Policy.of(json.readTree("{\"onUnknownReply\":\"nonsense\",\"maxReprompts\":99,\"timeoutMinutes\":0}"));

        assertThat(p.onUnknownReply()).isEqualTo("REPROMPT");
        assertThat(p.maxReprompts()).isEqualTo(5);
        assertThat(p.timeoutMinutes()).isEqualTo(1);
        assertThat(p.onExhaust()).isEqualTo("ROUTE");
    }

    @Test
    void aHindiCustomerReadsHindiWhenItIsThere() throws Exception {
        var both = json.readTree("{\"en\":\"Which product?\",\"hi\":\"कौन सा प्रोडक्ट?\"}");
        var englishOnly = json.readTree("{\"en\":\"Which product?\"}");

        assertThat(FlowLogic.text(both, "hi")).isEqualTo("कौन सा प्रोडक्ट?");
        assertThat(FlowLogic.text(both, "en")).isEqualTo("Which product?");
        assertThat(FlowLogic.text(both, null)).isEqualTo("Which product?");
        assertThat(FlowLogic.text(englishOnly, "hi")).isEqualTo("Which product?");
        assertThat(FlowLogic.text(json.readTree("\"plain\""), "hi")).isEqualTo("plain");
    }

    @Test
    void conditionsCompare() {
        assertThat(FlowLogic.compare("equals", "HI", "hi")).isTrue();
        assertThat(FlowLogic.compare("not_equals", "en", "hi")).isTrue();
        assertThat(FlowLogic.compare("present", " ", null)).isFalse();
        assertThat(FlowLogic.compare("absent", null, null)).isTrue();
        assertThat(FlowLogic.compare("gte", "2", "2")).isTrue();
        assertThat(FlowLogic.compare("gte", "1", "2")).isFalse();
        assertThat(FlowLogic.compare("gte", "x", "1")).isFalse();
    }
}
