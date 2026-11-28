package com.kvs.crm.inbox.repo;

import com.kvs.crm.inbox.entity.Message;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MessageRepository extends JpaRepository<Message, UUID> {
    Optional<Message> findByMessageId(String messageId);

    boolean existsByMessageId(String messageId);
}
