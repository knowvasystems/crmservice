package com.kvs.crm.sales.repo;

import com.kvs.crm.sales.entity.Pipeline;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PipelineRepository extends JpaRepository<Pipeline, UUID> {
    Optional<Pipeline> findByCode(String code);
}
