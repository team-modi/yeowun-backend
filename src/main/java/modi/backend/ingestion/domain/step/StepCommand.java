package modi.backend.ingestion.domain.step;

import java.time.LocalDateTime;

/** 워커에게 보내는 커맨드. expiresAt이 지난 커맨드는 오케스트레이터가 이미 다시 지시했으므로 워커가 실행하지 않는다. */
public record StepCommand(String externalId, StepType stepType, int attemptNo, LocalDateTime expiresAt) {
}
