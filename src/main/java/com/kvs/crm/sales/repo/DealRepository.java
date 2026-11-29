package com.kvs.crm.sales.repo;

import com.kvs.crm.sales.entity.Deal;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface DealRepository extends JpaRepository<Deal, UUID> {
    Optional<Deal> findFirstByContactIdAndBranchIdAndPipelineIdAndStatus(UUID contactId, UUID branchId, UUID pipelineId, String status);

    Optional<Deal> findFirstByConversationIdAndStatus(UUID conversationId, String status);
}
