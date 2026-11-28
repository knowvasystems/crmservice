package com.kvs.crm.sales.repo;

import com.kvs.crm.sales.entity.PipelineStage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PipelineStageRepository extends JpaRepository<PipelineStage, UUID> {
    Optional<PipelineStage> findByPipelineIdAndCode(UUID pipelineId, String code);
}
