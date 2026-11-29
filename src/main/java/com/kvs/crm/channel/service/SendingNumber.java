package com.kvs.crm.channel.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * The WhatsApp number a message goes out from (docs/plans/10-multiple-numbers.md), in this order:
 * <ol>
 *   <li>the number the customer last wrote to in this conversation (replies stay on the number they came in on);</li>
 *   <li>the WhatsApp number paired with the ExoPhone the lead came in on (a missed-call template);</li>
 *   <li>the tenant's default number;</li>
 *   <li>any number of the tenant.</li>
 * </ol>
 * Numbers belong to the tenant, not to a branch.
 */
@Component
public class SendingNumber {

    private final JdbcTemplate jdbc;

    public SendingNumber(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String forConversation(UUID conversationId) {
        List<String> conv = jdbc.query("SELECT phone_number_id FROM conversations WHERE id = ?",
                (rs, i) -> rs.getString("phone_number_id"), conversationId);
        if (conv.isEmpty()) {
            throw new IllegalStateException("The conversation does not exist");
        }
        String own = conv.get(0);
        if (own != null) {
            return own;
        }

        List<String> paired = jdbc.queryForList(
                "SELECT e.whatsapp_phone_number_id FROM deals d JOIN exotel_config e ON e.exophone = d.entry_number "
                        + "WHERE d.conversation_id = ? AND e.whatsapp_phone_number_id IS NOT NULL "
                        + "ORDER BY d.created_at DESC LIMIT 1",
                String.class, conversationId);
        if (!paired.isEmpty()) {
            return paired.get(0);
        }

        return forTenant();
    }

    /** The tenant's default number, or any of its numbers when there is no default. */
    public String forTenant() {
        List<String> numbers = jdbc.queryForList(
                "SELECT phone_number_id FROM whatsapp_config ORDER BY is_default DESC, phone_number_id LIMIT 1", String.class);
        if (numbers.isEmpty()) {
            throw new IllegalStateException("No WhatsApp number is set up");
        }
        return numbers.get(0);
    }
}
