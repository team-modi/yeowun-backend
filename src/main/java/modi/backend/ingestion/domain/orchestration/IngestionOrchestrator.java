package modi.backend.ingestion.domain.orchestration;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import modi.backend.ingestion.domain.deadletter.DeadLetterMessage;
import modi.backend.ingestion.domain.orchestration.entity.ExhibitionIngestion;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.event.ExhibitionRegistered;
import modi.backend.ingestion.messaging.OutboxAppender;

/**
 * 전시 수집 오케스트레이터. 다음 단계를 정하는 규칙은 애그리거트({@link ExhibitionIngestion})에 있고,
 * 이 서비스는 애그리거트를 잠가 꺼내 결정을 받고 내보낸다.
 *
 * <ol>
 *   <li>애그리거트를 잠가 꺼낸다(트랜잭션의 첫 조회)</li>
 *   <li>다른 전시들에 걸친 값(단계별 남은 지시 자리)을 세어 값으로 넘긴다</li>
 *   <li>바뀐 상태를 이력에 남긴다</li>
 *   <li>결정에 담긴 커맨드는 단계 큐로, 중단된 단계는 DLQ로 보내려고 outbox에 쓴다. 유실되면 수집이 멈추는 것들이다</li>
 *   <li>등록 이벤트는 구독자를 몰라도 되는 후속 처리라 이벤트로 낸다. 받는 쪽이 커밋 이후에 처리한다</li>
 * </ol>
 * 트랜잭션은 열지 않는다(MANDATORY). 경계와 반복은 파사드가 정한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class IngestionOrchestrator {

	private final ExhibitionIngestionRepository ingestionRepository;
	private final IngestionStepRepository stepRepository;
	private final StepHistoryRepository history;
	private final IngestionPolicy policy;
	private final OutboxAppender outbox;
	private final ApplicationEventPublisher events;

	/** 새 전시의 수집을 시작하고 첫 단계를 지시한다. */
	public void startIngestion(String externalId, LocalDateTime now) {
		ExhibitionIngestion ingestion = ExhibitionIngestion.create(externalId, policy.flow(), now);
		IngestionDecision decision = ingestion.dispatchFirstSteps(policy, capacity(), now);
		ingestionRepository.save(ingestion);
		publish(externalId, decision);
	}

	/** 워커의 결과 보고를 반영하고 다음 단계를 지시한다. 모르는 전시면 false. */
	public boolean receiveResult(StepResult result, LocalDateTime now) {
		return ingestionRepository.findForUpdate(result.externalId())
				.map(ingestion -> {
					publish(result.externalId(), ingestion.receive(result, policy, capacity(), now));
					return true;
				})
				.orElseGet(() -> {
					log.warn("모르는 전시의 결과라 버립니다. externalId={}", result.externalId());
					return false;
				});
	}

	/** 한 전시의 기한이 지난 단계를 다시 지시한다. 다른 쪽이 잡고 있으면 건너뛰고 false. */
	public boolean redispatchOverdue(String externalId, LocalDateTime now) {
		if (!ingestionRepository.tryLock(externalId)) {
			return false;
		}
		ingestionRepository.findForUpdate(externalId).ifPresent(ingestion ->
				publish(externalId, ingestion.redispatchOverdueSteps(policy, capacity(), now)));
		return true;
	}

	/** 재처리: 중단된 단계를 대기로 되돌려 다시 지시한다. 없는 전시거나 중단된 단계가 아니면(늦은 성공 등) false. */
	public boolean resume(String externalId, StepType stepType, LocalDateTime now) {
		return ingestionRepository.findForUpdate(externalId)
				.filter(ingestion -> ingestion.isHalted(stepType))
				.map(ingestion -> {
					publish(externalId, ingestion.resumeFrom(stepType, policy, capacity(), now));
					return true;
				})
				.orElse(false);
	}

	/**
	 * 기한이 지난 단계가 있는 전시 후보(잠금 없이). 타임아웃과 재시도 시각이 된 전시를 먼저, 자리를 기다리는 단계는 남은
	 * 자리만큼만 고른다. 자리 없는 행이 앞을 막아 타임아웃 확인이 밀리지 않게 하려는 것이다.
	 */
	@Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
	public Set<String> overdueExternalIds(LocalDateTime now, int batchSize) {
		Set<String> candidates = new LinkedHashSet<>();
		candidates.addAll(stepRepository.findOverdueExternalIds(StepStatus.DISPATCHED, now, batchSize));
		candidates.addAll(stepRepository.findOverdueExternalIds(StepStatus.RETRY_WAITING, now, batchSize));
		for (StepType stepType : policy.flow().stepTypes()) {
			long remaining = remainingCapacity(stepType);
			if (remaining > 0) {
				candidates.addAll(stepRepository.findAwaitingCapacityExternalIds(stepType, now,
						(int) Math.min(remaining, batchSize)));
			}
		}
		return candidates;
	}

	/** 단계별 남은 지시 자리. 애그리거트를 잠가 꺼낸 뒤에 센다(잠금이 첫 조회라는 규칙). */
	private DispatchCapacity capacity() {
		Map<StepType, Long> remaining = new EnumMap<>(StepType.class);
		for (StepType stepType : policy.flow().stepTypes()) {
			remaining.put(stepType, remainingCapacity(stepType));
		}
		return new DispatchCapacity(remaining);
	}

	private long remainingCapacity(StepType stepType) {
		return policy.policyOf(stepType).maxInFlight() - stepRepository.countDispatched(stepType);
	}

	private void publish(String externalId, IngestionDecision decision) {
		history.saveAll(decision.transitions());
		for (StepCommand command : decision.commands()) {
			outbox.append(IngestionQueues.commandOf(command.stepType()), externalId,
					StepMessageMapper.commandFields(command));
		}
		for (HaltedStep halted : decision.haltedSteps()) {
			outbox.append(IngestionQueues.DEAD_LETTERS, externalId,
					DeadLetterMessage.ofStep(externalId, halted.stepType(), halted.reason()).toFields());
		}
		for (ExhibitionRegistered event : decision.events()) {
			events.publishEvent(event);
		}
	}
}
