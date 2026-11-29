package com.kvs.crm.inbox.entity;

import com.kvs.crm.config.TenantOwnedEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "messages")
@Getter
@Setter
@NoArgsConstructor
public class Message extends TenantOwnedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "conversation_id", nullable = false)
    private UUID conversationId;

    @Column(name = "sender_type", nullable = false)
    private String senderType;

    /** The business number this message went through (sent from), or arrived on */
    @Column(name = "phone_number_id")
    private String phoneNumberId;

    @Column(name = "sender_id")
    private UUID senderId;

    @Column(name = "content_type", nullable = false)
    private String contentType = "text";

    @Column(name = "content_text")
    private String contentText;

    @Column(name = "media_url")
    private String mediaUrl;

    @Column(name = "media_type")
    private String mediaType;

    @Column(name = "template_name")
    private String templateName;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "interactive_payload", columnDefinition = "jsonb")
    private String interactivePayload;

    @Column(name = "interactive_reply_id")
    private String interactiveReplyId;

    /** Meta's message ID (inbound) or the ID Meta returned for our send (outbound). Unique: duplicates are ignored. */
    @Column(name = "message_id", unique = true)
    private String messageId;

    @Column(nullable = false)
    private String status = "sent";

    @Column(name = "error_code")
    private Integer errorCode;

    @Column(name = "error_title")
    private String errorTitle;

    @Column(name = "error_details")
    private String errorDetails;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();
}
