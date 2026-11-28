package modi.backend.ingestion.domain.orchestration;

import java.time.LocalDateTime;

import modi.backend.ingestion.domain.step.StepType;

/** 단계의 상태가 바뀌었다는 사실. 이력으로 남긴다. 다시 지시하면 이전과 이후가 모두 DISPATCHED다. */
public record StepTransitioned(String externalId, StepType stepType, int attemptNo, StepStatus from, StepStatus to,
		String reason, LocalDateTime occurredAt) {
}
