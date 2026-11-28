package modi.backend.ingestion.domain.execution;

import modi.backend.ingestion.domain.step.StepCommand;

/** 수행을 마친 단계 한 건. 저장할 때 같은 워커에게 얻은 값을 돌려준다(형이 맞는 것을 컴파일러가 보장). */
public record PerformedStep<T>(StepCommand command, StepWorker<T> worker, T value) {

	void save() {
		worker.saveSnapshot(command, value);
	}
}
