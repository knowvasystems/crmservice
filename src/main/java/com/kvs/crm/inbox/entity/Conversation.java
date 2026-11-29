package com.kvs.crm.inbox.entity;

import com.kvs.crm.config.TenantOwnedEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "conversations")
@Getter
@Setter
@NoArgsConstructor
public class Conversation extends TenantOwnedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** One conversation per contact and branch (unique in the schema) */
    @Column(name = "contact_id", nullable = false)
    private UUID contactId;

    /** The branch this conversation belongs to. Contacts are tenant-wide; conversations are per branch. */
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    @Column(nullable = false)
    private String status = "open";

    @Column(name = "assigned_agent_id")
    private UUID assignedAgentId;

    @Column(name = "last_message_text")
    private String lastMessageText;

    @Column(name = "last_message_at")
    private Instant lastMessageAt;

    @Column(name = "unread_count", nullable = false)
    private int unreadCount;

    @Column(name = "first_inbound_at")
    private Instant firstInboundAt;

    @Column(name = "last_inbound_at")
    private Instant lastInboundAt;

    @Column(name = "last_reply_at")
    private Instant lastReplyAt;

    /** The WhatsApp business number the customer last wrote to. Replies go out from it. */
    @Column(name = "phone_number_id")
    private String phoneNumberId;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public Conversation(UUID contactId, UUID branchId) {
        this.contactId = contactId;
        this.branchId = branchId;
    }
}
