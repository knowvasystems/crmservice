package com.kvs.crm.inbox.controller;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** What a rep sees under "Not delivered" when Meta refuses a reply */
class MetaRefusalTest {

    @Test
    void aTestNumberSendingToARecipientNotInItsListSaysWhatToDo() {
        var refusal = ConversationController.MetaRefusal.from(
                "{\"error\":{\"message\":\"(#131030) Recipient phone number not in allowed list\",\"code\":131030,"
                        + "\"error_data\":{\"details\":\"Recipient phone number not in allowed list: Add recipient phone number to recipient list and try again.\"}}}");

        assertThat(refusal.code()).isEqualTo(131030);
        assertThat(refusal.explain()).contains("Meta test number").contains("API Setup");
    }

    @Test
    void anyOtherRefusalShowsMetasDetailsAndCode() {
        var refusal = ConversationController.MetaRefusal.from(
                "{\"error\":{\"message\":\"(#131047) Re-engagement message\",\"code\":131047,\"error_data\":{\"details\":\"More than 24 hours have passed.\"}}}");

        assertThat(refusal.explain()).isEqualTo("WhatsApp refused it: More than 24 hours have passed. (code 131047)");
    }

    @Test
    void anUnreadableBodyStillGivesAMessage() {
        assertThat(ConversationController.MetaRefusal.from("<html>").explain()).isEqualTo("WhatsApp refused it.");
    }
}
