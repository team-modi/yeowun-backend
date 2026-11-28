package modi.backend.ingestion.domain.step;

import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;

/**
 * 오케스트레이터와 워커 사이를 오가는 큐와 컨슈머 그룹. 커맨드는 단계마다 따로, 결과 보고는 하나로 모은다.
 * 커맨드 큐는 단계 종류에서 파생해 단계를 더해도 여기를 고치지 않는다.
 */
public final class IngestionQueues {

	/** 워커들이 커맨드 큐를 함께 읽는 그룹. */
	public static final StreamGroup WORKERS = new StreamGroup("workers");

	/** 오케스트레이터가 결과 보고를 읽는 그룹. */
	public static final StreamGroup ORCHESTRATOR = new StreamGroup("orchestrator");

	/** 모든 워커의 결과 보고가 모이는 큐. */
	public static final StreamName RESULTS = new StreamName("collect.step-results");

	/** 처리하지 못한 메시지가 모이는 큐(DLQ). */
	public static final StreamName DEAD_LETTERS = new StreamName("collect.dlq");

	/** DLQ를 읽어 보관하는 그룹. */
	public static final StreamGroup DEAD_LETTER_KEEPER = new StreamGroup("dead-letter-keeper");

	private IngestionQueues() {
	}

	public static StreamName commandOf(StepType stepType) {
		return new StreamName("collect.cmd." + stepType.queueSuffix());
	}
}
