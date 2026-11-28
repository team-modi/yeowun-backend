package modi.backend.ingestion.interfaces.delivery;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.StreamReader;

/**
 * 수집 모듈의 큐와 컨슈머 그룹을 만든다. 커맨드 큐는 순서에 있는 단계만큼 만든다.
 * 기동 훅이 아니다: 컨슈머 루프가 시작할 때(비상 정지 스위치가 켜졌을 때만) 부른다. 그래서 스위치를 끄면 기동 때 Redis를 부르지
 * 않는다. 그 뒤 그룹이 없으면(Redis가 기동 때 내려가 있었거나 데이터 없이 재시작됨) 읽는 쪽이 NOGROUP을 보고 다시 만든다.
 */
@Component
@RequiredArgsConstructor
public class StreamGroupInitializer {

	private final StreamReader reader;
	private final IngestionFlow flow;

	public void ensureAll() {
		for (StepType stepType : flow.stepTypes()) {
			reader.ensureGroup(IngestionQueues.commandOf(stepType), IngestionQueues.WORKERS);
		}
		reader.ensureGroup(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR);
		reader.ensureGroup(IngestionQueues.DEAD_LETTERS, IngestionQueues.DEAD_LETTER_KEEPER);
	}
}
