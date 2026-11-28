package modi.backend.ingestion.domain.execution;

import java.time.LocalDateTime;

import modi.backend.ingestion.domain.step.StepCommand;

/** 외부 API 요청 기록. 쓰기마다 바로 커밋한다(요청 기록은 요청하기 전에 남아 있어야 한다). */
public interface ExternalApiCallRepository {

	/** 요청하기 전에 남기고 기록 id를 돌려준다. */
	long recordRequest(String messageId, String api, StepCommand command, LocalDateTime now);

	void recordSuccess(long callId, LocalDateTime now);

	void recordFailure(long callId, String reason, LocalDateTime now);
}
