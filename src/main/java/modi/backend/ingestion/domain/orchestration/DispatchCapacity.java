package modi.backend.ingestion.domain.orchestration;

import java.util.Map;

import modi.backend.ingestion.domain.step.StepType;

/**
 * 단계별 남은 지시 자리(불변). 다른 전시들의 단계를 세는 값이라 애그리거트 밖에서 세어 넘긴다.
 *
 * <ul>
 *   <li>한 번의 호출에서 한 전시의 같은 단계는 많아야 한 번 지시되므로 깎지 않는다</li>
 *   <li>서버 두 대가 같은 순간에 세면 상한을 조금 넘을 수 있는 느슨한 상한이다</li>
 * </ul>
 */
public record DispatchCapacity(Map<StepType, Long> remaining) {

	public DispatchCapacity {
		remaining = Map.copyOf(remaining);
	}

	public boolean hasRoomFor(StepType stepType) {
		return remaining.getOrDefault(stepType, 0L) > 0;
	}
}
