package com.kvs.crm.inbox.service;

import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.inbox.repo.ConversationRepository;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class ConversationService {

    private final ConversationRepository conversations;

    public ConversationService(ConversationRepository conversations) {
        this.conversations = conversations;
    }

    /** One conversation per contact: returns the existing one or creates it. */
    public Conversation findOrCreate(UUID contactId) {
        return conversations.findByContactId(contactId).orElseGet(() -> conversations.save(new Conversation(contactId)));
    }
}
