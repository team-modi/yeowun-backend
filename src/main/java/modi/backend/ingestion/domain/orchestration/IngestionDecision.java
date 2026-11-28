package modi.backend.ingestion.domain.orchestration;

import java.util.List;

import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.event.ExhibitionRegistered;

/**
 * 애그리거트가 한 번의 변화로 내린 결정: 지시할 커맨드, 일어난 도메인 이벤트, 중단된 단계, 바뀐 상태. 서로 섞지 않는다.
 * 내보내는 일(outbox 쓰기)은 오케스트레이터가 같은 트랜잭션에서 한다.
 */
public record IngestionDecision(List<StepCommand> commands, List<ExhibitionRegistered> events,
		List<HaltedStep> haltedSteps, List<StepTransitioned> transitions) {

	public static final IngestionDecision NONE = new IngestionDecision(List.of(), List.of(), List.of(), List.of());

	public IngestionDecision {
		commands = List.copyOf(commands);
		events = List.copyOf(events);
		haltedSteps = List.copyOf(haltedSteps);
		transitions = List.copyOf(transitions);
	}

	public boolean completed() {
		return !events.isEmpty();
	}
}
