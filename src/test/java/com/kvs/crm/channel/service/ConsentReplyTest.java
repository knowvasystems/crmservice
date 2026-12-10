package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A tap on the call-consent template's buttons (plan 14) is read as the customer's yes or no */
class ConsentReplyTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void theYesButtonIsAConsentAnswer() throws Exception {
        var content = WhatsAppInboundProcessor.Content.of(json.readTree("""
                {"type":"button","button":{"payload":"हाँ","text":"हाँ"}}"""));

        assertThat(content.replyId()).isEqualTo("call_consent:yes");
        assertThat(content.text()).isEqualTo("हाँ");
    }

    @Test
    void theNoButtonIsAConsentAnswer() throws Exception {
        var content = WhatsAppInboundProcessor.Content.of(json.readTree("""
                {"type":"button","button":{"payload":"नहीं","text":"नहीं"}}"""));

        assertThat(content.replyId()).isEqualTo("call_consent:no");
    }

    @Test
    void anyOtherTemplateButtonIsNotAConsentAnswerButCarriesItsTextForATemplateReplyFlow() throws Exception {
        var content = WhatsAppInboundProcessor.Content.of(json.readTree("""
                {"type":"button","button":{"payload":"Later","text":"Later"}}"""));

        assertThat(content.replyId()).isEqualTo("template_button:Later");
        assertThat(content.text()).isEqualTo("Later");
    }
}
