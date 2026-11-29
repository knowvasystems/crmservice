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

    /** One conversation per contact and branch: returns the existing one or creates it. */
    public Conversation findOrCreate(UUID contactId, UUID branchId) {
        return conversations.findByContactIdAndBranchId(contactId, branchId)
                .orElseGet(() -> conversations.save(new Conversation(contactId, branchId)));
    }
}
