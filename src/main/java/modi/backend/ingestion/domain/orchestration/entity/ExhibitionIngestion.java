package modi.backend.ingestion.domain.orchestration.entity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import modi.backend.ingestion.domain.orchestration.DispatchCapacity;
import modi.backend.ingestion.domain.orchestration.ExpiryOutcome;
import modi.backend.ingestion.domain.orchestration.FailureOutcome;
import modi.backend.ingestion.domain.orchestration.HaltedStep;
import modi.backend.ingestion.domain.orchestration.IngestionDecision;
import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.StepTransitioned;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.event.ExhibitionRegistered;

/**
 * 전시 한 건의 수집. 애그리거트 루트로 단계 행들을 소유하고, 다음 단계를 정하는 규칙이 모두 여기 있다.
 *
 * <p>불변식
 * <ul>
 *   <li>의존이 모두 끝난 단계만 지시하고, 같은 단계는 한 시도에 한 번만 지시한다</li>
 *   <li>시도 번호는 줄지 않는다. 늦게 온 실패는 그 번호로 가려 버린다</li>
 *   <li>완료는 되돌리지 않는다. 마지막 단계가 완료되는 순간에만 {@link ExhibitionRegistered}를 낸다</li>
 * </ul>
 *
 * <p>이 불변식은 한 트랜잭션이 이 애그리거트를 혼자 쥐었을 때 성립한다. 혼자 쥐는 것은 저장소의
 * {@code findForUpdate}(전시 행 잠금 후 단계 행 잠금 조회)가 보장하므로, 바꾸려고 얻는 길은 그것 하나다.
 *
 * <p>다른 전시들에 걸친 값(동시 지시 상한의 남은 자리)은 묻지 않고 {@link DispatchCapacity}으로 받는다.
 * 그래서 DB 없이 규칙만 단위 테스트할 수 있다.
 */
@Entity
@Table(name = "exhibition_ingestion")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ExhibitionIngestion {

	@Id
	@Column(name = "external_id", length = 100)
	private String externalId;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	/** 저장소가 잠금 조회로 읽어 붙인다. 새 전시는 생성 때 순서대로 만든다. */
	@Transient
	@Getter(AccessLevel.NONE)
	private final List<IngestionStep> steps = new ArrayList<>();

	/** 새 전시의 수집. 단계를 순서대로 만들되 아직 아무것도 지시하지 않는다. */
	public static ExhibitionIngestion create(String externalId, IngestionFlow flow, LocalDateTime now) {
		ExhibitionIngestion ingestion = new ExhibitionIngestion();
		ingestion.externalId = externalId;
		ingestion.createdAt = now;
		for (StepType stepType : flow.stepTypes()) {
			ingestion.steps.add(IngestionStep.pending(externalId, stepType, now));
		}
		return ingestion;
	}

	/** 저장소 전용: 잠금 조회로 읽은 단계 행을 붙인다. 한 번만 붙일 수 있다. */
	public void restoreSteps(List<IngestionStep> loaded) {
		if (!steps.isEmpty()) {
			throw new IllegalStateException("steps already restored for " + externalId);
		}
		steps.addAll(loaded);
	}

	/** 저장과 화면용 읽기 전용 보기. */
	public List<IngestionStep> steps() {
		return Collections.unmodifiableList(steps);
	}

	/** 첫 단계들을 지시한다. */
	public IngestionDecision dispatchFirstSteps(IngestionPolicy policy, DispatchCapacity capacity, LocalDateTime now) {
		return decide(dispatchNextSteps(policy, capacity, now), List.of(), List.of());
	}

	/** 결과 보고를 받는다. 성공은 완료만 아니면 받고, 실패는 지금 시도의 것만 받는다. */
	public IngestionDecision receive(StepResult result, IngestionPolicy policy, DispatchCapacity capacity, LocalDateTime now) {
		IngestionStep target = stepOf(result.stepType());
		if (target == null) {
			return IngestionDecision.NONE;
		}
		List<ExhibitionRegistered> events = new ArrayList<>();
		List<HaltedStep> haltedSteps = new ArrayList<>();
		if (result.isSuccess()) {
			if (!target.complete(now)) {
				return IngestionDecision.NONE;
			}
			if (target.getStepType() == policy.flow().lastStep()) {
				events.add(new ExhibitionRegistered(externalId));
			}
		} else {
			FailureOutcome outcome = target.fail(result.attemptNo(), result.failure(), now,
					policy.policyOf(target.getStepType()), policy.backoff());
			if (outcome == FailureOutcome.IGNORED) {
				return IngestionDecision.NONE;
			}
			if (outcome == FailureOutcome.HALTED) {
				haltedSteps.add(target.toHaltedStep());
			}
		}
		return decide(dispatchNextSteps(policy, capacity, now), events, haltedSteps);
	}

	/** 주기 실행: 응답 기한이 지난 단계는 다시 지시하거나 중단하고, 재시도 시각이 된 단계와 자리를 기다리던 단계는 자리가 있으면 지시한다. */
	public IngestionDecision redispatchOverdueSteps(IngestionPolicy policy, DispatchCapacity capacity, LocalDateTime now) {
		List<StepCommand> commands = new ArrayList<>();
		List<HaltedStep> haltedSteps = new ArrayList<>();
		for (IngestionStep step : steps) {
			if (step.getStatus() != StepStatus.DISPATCHED || !step.isOverdue(now)) {
				continue;
			}
			StepPolicy stepPolicy = policy.policyOf(step.getStepType());
			if (step.expire(now, stepPolicy) == ExpiryOutcome.REDISPATCH) {
				commands.add(step.dispatch(now, stepPolicy));
			} else {
				haltedSteps.add(step.toHaltedStep());
			}
		}
		for (IngestionStep step : steps) {
			if (step.getStatus() == StepStatus.RETRY_WAITING && step.isOverdue(now) && capacity.hasRoomFor(step.getStepType())) {
				commands.add(step.dispatch(now, policy.policyOf(step.getStepType())));
			}
		}
		commands.addAll(dispatchNextSteps(policy, capacity, now));
		return decide(commands, List.of(), haltedSteps);
	}

	/** 이 단계가 중단돼 재처리를 기다리는지. */
	public boolean isHalted(StepType stepType) {
		IngestionStep step = stepOf(stepType);
		return step != null && step.getStatus() == StepStatus.HALTED;
	}

	/** 재처리: 중단된 단계만 되살린다(시도 횟수는 처음으로, 시도 번호는 그대로). */
	public IngestionDecision resumeFrom(StepType stepType, IngestionPolicy policy, DispatchCapacity capacity, LocalDateTime now) {
		IngestionStep target = stepOf(stepType);
		if (target == null) {
			throw new IllegalArgumentException("no step %s for %s".formatted(stepType, externalId));
		}
		target.resume(now);
		return decide(dispatchNextSteps(policy, capacity, now), List.of(), List.of());
	}

	/** 의존이 끝난 단계를 자리 안에서 지시하고, 자리가 없으면 자리를 기다리게 한다. */
	private List<StepCommand> dispatchNextSteps(IngestionPolicy policy, DispatchCapacity capacity, LocalDateTime now) {
		Map<StepType, StepStatus> statuses = new EnumMap<>(StepType.class);
		steps.forEach(step -> statuses.put(step.getStepType(), step.getStatus()));
		List<StepCommand> commands = new ArrayList<>();
		for (StepType ready : policy.flow().dispatchableSteps(statuses)) {
			IngestionStep step = stepOf(ready);
			if (capacity.hasRoomFor(ready)) {
				commands.add(step.dispatch(now, policy.policyOf(ready)));
			} else {
				step.awaitCapacity(now);
			}
		}
		return commands;
	}

	/** 이번 변화의 결정. 단계들이 쌓은 상태 변화를 함께 꺼낸다. */
	private IngestionDecision decide(List<StepCommand> commands, List<ExhibitionRegistered> events,
			List<HaltedStep> haltedSteps) {
		List<StepTransitioned> transitions = steps.stream().flatMap(step -> step.drainTransitions().stream()).toList();
		return new IngestionDecision(commands, events, haltedSteps, transitions);
	}

	private IngestionStep stepOf(StepType stepType) {
		return steps.stream().filter(step -> step.getStepType() == stepType).findFirst().orElse(null);
	}
}
