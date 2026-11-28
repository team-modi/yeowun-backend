package modi.backend.ingestion.domain.orchestration;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import modi.backend.ingestion.domain.step.StepType;

/**
 * 수집의 전체 순서. 흐름이 모이는 유일한 자리로, 단계 추가나 순서 변경은 여기만 고친다.
 *
 * <ul>
 *   <li>단계는 수집을 시작할 때 이 순서대로 만든다. 순서 변경은 새로 수집된 전시부터 적용된다</li>
 *   <li>행이 없는 의존은 충족으로 본다. 순서가 바뀌기 전 전시가 없는 단계를 영원히 기다리지 않게 한다</li>
 * </ul>
 */
public final class IngestionFlow {

	public record Step(StepType type, Set<StepType> dependsOn) {

		public Step {
			dependsOn = dependsOn.isEmpty() ? EnumSet.noneOf(StepType.class) : EnumSet.copyOf(dependsOn);
		}
	}

	public static final IngestionFlow STANDARD = new IngestionFlow(List.of(
			new Step(StepType.DETAIL_COLLECTION, Set.of()),
			new Step(StepType.GENRE_CLASSIFICATION, Set.of(StepType.DETAIL_COLLECTION)),
			new Step(StepType.HOURS_COLLECTION, Set.of(StepType.DETAIL_COLLECTION)),
			new Step(StepType.NORMALIZATION, Set.of(StepType.GENRE_CLASSIFICATION, StepType.HOURS_COLLECTION))));

	private final List<Step> steps;
	private final Map<StepType, Set<StepType>> dependencies = new EnumMap<>(StepType.class);

	public IngestionFlow(List<Step> steps) {
		this.steps = List.copyOf(steps);
		for (Step step : steps) {
			if (dependencies.put(step.type(), step.dependsOn()) != null) {
				throw new IllegalArgumentException("duplicate step " + step.type());
			}
		}
		for (Step step : steps) {
			for (StepType dependency : step.dependsOn()) {
				if (!dependencies.containsKey(dependency)) {
					throw new IllegalArgumentException(step.type() + " depends on unknown step " + dependency);
				}
			}
		}
		for (Step step : steps) {
			rejectCycle(step.type(), new HashSet<>());
		}
	}

	public List<StepType> stepTypes() {
		return steps.stream().map(Step::type).toList();
	}

	public Set<StepType> dependenciesOf(StepType stepType) {
		Set<StepType> found = dependencies.get(stepType);
		if (found == null) {
			throw new IllegalArgumentException("unknown step " + stepType);
		}
		return found;
	}

	public List<StepType> firstSteps() {
		return steps.stream().filter(step -> step.dependsOn().isEmpty()).map(Step::type).toList();
	}

	/** 아무도 의존하지 않는 마지막 단계. 이 단계가 완료되면 전시의 수집이 끝난 것이다. */
	public StepType lastStep() {
		List<StepType> sinks = new ArrayList<>(stepTypes());
		steps.forEach(step -> sinks.removeAll(step.dependsOn()));
		if (sinks.size() != 1) {
			throw new IllegalStateException("flow must end in exactly one step: " + sinks);
		}
		return sinks.getFirst();
	}

	/** 대기 중이면서 (행이 있는) 의존이 모두 완료된 단계. 순서대로 돌려준다. */
	public List<StepType> dispatchableSteps(Map<StepType, StepStatus> statuses) {
		List<StepType> dispatchable = new ArrayList<>();
		for (Step step : steps) {
			if (statuses.get(step.type()) != StepStatus.PENDING) {
				continue;
			}
			boolean satisfied = step.dependsOn().stream()
					.allMatch(dependency -> !statuses.containsKey(dependency)
							|| statuses.get(dependency) == StepStatus.COMPLETED);
			if (satisfied) {
				dispatchable.add(step.type());
			}
		}
		return dispatchable;
	}

	private void rejectCycle(StepType current, Set<StepType> path) {
		if (!path.add(current)) {
			throw new IllegalArgumentException("cycle through " + current);
		}
		for (StepType dependency : dependencies.get(current)) {
			rejectCycle(dependency, new HashSet<>(path));
		}
	}
}
