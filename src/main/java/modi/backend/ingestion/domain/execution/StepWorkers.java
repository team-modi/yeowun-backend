package modi.backend.ingestion.domain.execution;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import modi.backend.ingestion.domain.step.StepType;

/** 단계 종류로 워커를 찾는다. 한 종류에 워커가 둘이면 기동 때 실패한다. */
@Component
public class StepWorkers {

	private final Map<StepType, StepWorker<?>> workers = new EnumMap<>(StepType.class);

	public StepWorkers(List<StepWorker<?>> workers) {
		for (StepWorker<?> worker : workers) {
			StepWorker<?> previous = this.workers.put(worker.stepType(), worker);
			if (previous != null) {
				throw new IllegalStateException("two workers for step %s: %s, %s".formatted(worker.stepType(),
						previous.getClass().getSimpleName(), worker.getClass().getSimpleName()));
			}
		}
	}

	public Optional<StepWorker<?>> workerOf(StepType stepType) {
		return Optional.ofNullable(workers.get(stepType));
	}

	/** 주어진 단계 중 워커가 없는 단계(기동 검증용). */
	public List<StepType> missingFor(Collection<StepType> stepTypes) {
		return stepTypes.stream().filter(stepType -> !workers.containsKey(stepType)).toList();
	}
}
