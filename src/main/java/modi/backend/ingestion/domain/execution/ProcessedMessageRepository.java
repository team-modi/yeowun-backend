package modi.backend.ingestion.domain.execution;

import java.time.LocalDateTime;

import modi.backend.ingestion.domain.step.StepCommand;

/** 워커가 처리한 커맨드 메시지(처리 이력). 메시지 ID에 UNIQUE 제약이 있다. */
public interface ProcessedMessageRepository {

	/** 사전 체크. 트랜잭션 밖에서 부르면 조회가 끝나는 대로 커넥션을 돌려준다. */
	boolean exists(String messageId);

	/** 사후 체크. 호출자의 트랜잭션에서 남기고, 같은 메시지 ID가 이미 있으면(UNIQUE 위반) 남기지 않고 false. */
	boolean record(String messageId, StepCommand command, LocalDateTime now);
}
