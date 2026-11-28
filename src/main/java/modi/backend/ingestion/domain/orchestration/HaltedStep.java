package modi.backend.ingestion.domain.orchestration;

import modi.backend.ingestion.domain.step.StepType;

/** 이번 변화로 중단된 단계와 그 사유. 오케스트레이터가 같은 트랜잭션에서 DLQ로 보낸다. */
public record HaltedStep(StepType stepType, String reason) {
}
