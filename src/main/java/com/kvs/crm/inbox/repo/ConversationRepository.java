package com.kvs.crm.inbox.repo;

import com.kvs.crm.inbox.entity.Conversation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ConversationRepository extends JpaRepository<Conversation, UUID> {
    Optional<Conversation> findByContactIdAndBranchId(UUID contactId, UUID branchId);
}
