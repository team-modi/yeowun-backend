package modi.backend.ingestion.interfaces.delivery;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.StreamReader;

/** 기동 때 수집 모듈의 큐와 컨슈머 그룹을 만든다. 커맨드 큐는 순서에 있는 단계만큼 만든다. */
@Component
@Order(0)
@RequiredArgsConstructor
public class StreamGroupInitializer implements ApplicationRunner {

	private final StreamReader reader;
	private final IngestionFlow flow;

	@Override
	public void run(ApplicationArguments args) {
		ensureAll();
	}

	public void ensureAll() {
		for (StepType stepType : flow.stepTypes()) {
			reader.ensureGroup(IngestionQueues.commandOf(stepType), IngestionQueues.WORKERS);
		}
		reader.ensureGroup(IngestionQueues.RESULTS, IngestionQueues.ORCHESTRATOR);
		reader.ensureGroup(IngestionQueues.DEAD_LETTERS, IngestionQueues.DEAD_LETTER_KEEPER);
	}
}
