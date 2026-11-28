package modi.backend.ingestion.application;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.collect.CollectService;
import modi.backend.ingestion.domain.deadletter.DeadLetter;
import modi.backend.ingestion.domain.deadletter.DeadLetterKind;
import modi.backend.ingestion.domain.deadletter.DeadLetterMessage;
import modi.backend.ingestion.domain.deadletter.DeadLetterService;
import modi.backend.ingestion.domain.deadletter.DeadLetterStatus;
import modi.backend.ingestion.domain.orchestration.IngestionOrchestrator;
import modi.backend.ingestion.event.DeadLetterOpened;
import modi.backend.support.error.CoreException;
import modi.backend.support.error.ErrorType;
import modi.backend.ingestion.messaging.StreamMessage;

/**
 * 처리 불가 메시지 흐름: DLQ로 옮기기, 온 것을 보관하기, 수동 재처리.
 * 재처리는 원래 큐에 다시 넣지 않고 오케스트레이터가 단계를 대기로 되돌려 지시한다. 닫기와 지시가 한 트랜잭션이라
 * 상태 테이블, 큐, DLQ가 어긋나지 않는다.
 */
@Service
@RequiredArgsConstructor
public class DeadLetterFacade {

	public enum ReprocessOutcome {
		/** 중단된 단계부터 다시 지시했다. */
		RESUMED,
		/** 더 할 일이 없어 닫기만 했다(늦은 성공으로 이미 완료됐거나, 되살릴 단계가 없는 메시지). */
		CLOSED,
		/** 다른 요청이 먼저 재처리했다. */
		ALREADY_REPROCESSED
	}

	private final DeadLetterService deadLetterService;
	private final IngestionOrchestrator orchestrator;
	private final CollectService collectService;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	@Transactional
	public void moveToDeadLetter(StreamMessage message, String reason) {
		deadLetterService.send(DeadLetterMessage.ofMessage(message, reason));
	}

	/** DLQ에서 온 메시지를 보관하고, 새로 보관했을 때만 알린다. */
	@Transactional
	public void keep(String eventId, DeadLetterMessage message) {
		if (deadLetterService.keep(eventId, message, LocalDateTime.now(clock))) {
			events.publishEvent(new DeadLetterOpened(message.sourceQueue(), message.externalId(), message.stepType(),
					message.reason()));
		}
	}

	/** 수동 재처리. 중단된 단계가 있으면 그 단계부터 다시 진행한다. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public ReprocessOutcome reprocess(long id) {
		LocalDateTime now = LocalDateTime.now(clock);
		DeadLetter deadLetter = deadLetterService.find(id)
				.orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND, "no dead letter " + id));
		if (!deadLetterService.close(id, now)) {
			return ReprocessOutcome.ALREADY_REPROCESSED;
		}
		return resume(deadLetter, now) ? ReprocessOutcome.RESUMED : ReprocessOutcome.CLOSED;
	}

	@Transactional(readOnly = true)
	public long count(DeadLetterStatus status) {
		return deadLetterService.count(status);
	}

	private boolean resume(DeadLetter deadLetter, LocalDateTime now) {
		if (deadLetter.getKind() == DeadLetterKind.COLLECT_RUN) {
			return collectService.reopen(LocalDate.parse(deadLetter.getPayload()));
		}
		return deadLetter.knownStepType()
				.map(stepType -> orchestrator.resume(deadLetter.getExternalId(), stepType, now))
				.orElse(false);
	}

	@Transactional(readOnly = true)
	public List<IngestionResult.DeadLetterItem> deadLettersIn(DeadLetterStatus status, int page, int size) {
		return deadLetterService.findByStatus(status, Math.max(page, 0), Math.min(Math.max(size, 1), 500)).stream()
				.map(IngestionResult.DeadLetterItem::from).toList();
	}
}
