package modi.backend.ingestion.domain.orchestration.entity;

import java.io.Serializable;

import modi.backend.ingestion.domain.step.StepType;

/** ingestion_step 복합 키(external_id, step_type). */
public record IngestionStepId(String externalId, StepType stepType) implements Serializable {
}
