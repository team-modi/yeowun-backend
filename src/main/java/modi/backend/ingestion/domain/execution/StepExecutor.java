package modi.backend.ingestion.domain.execution;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepMessageMapper;
import modi.backend.ingestion.domain.step.StepResult;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.messaging.OutboxAppender;

/**
 * 단계 실행기. 커맨드를 맡을 워커를 골라 일을 시키고 결과를 보고한다. 단계 상태 테이블은 모른다.
 *
 * <ul>
 *   <li>{@link #isProcessed}: 사전 체크. 트랜잭션 밖 짧은 조회로, 이미 처리한 메시지면 외부 API를 다시 부르지 않는다</li>
 *   <li>{@link #perform}: 트랜잭션 밖. 보고할 실패는 {@link StepFailedException} 하나로 바꿔 던진다. 예상 못 한 예외는
 *       그대로 두어 커맨드를 확인하지 않는다(넘겨받기가 다시 전달하고, 그래도 안 되면 DLQ)</li>
 *   <li>{@link #complete}, {@link #reportFailure}: 파사드의 트랜잭션 안. 처리 이력(사후 체크), 저장, 보고가 함께 커밋된다.
 *       처리 이력이 첫 쓰기라 UNIQUE에 걸리면 쓴 것 없이 false로 끝난다</li>
 * </ul>
 *
 * <p>메시지 ID는 오케스트레이터가 커맨드를 발행할 때마다 생긴다. 재지시는 새 메시지라 외부 API를 다시 부르고, 결과는
 * 오케스트레이터가 같은 단계에 한 번만 반영한다.
 */
@Service
@RequiredArgsConstructor
public class StepExecutor {

	private static final int MYSQL_DUPLICATE_ENTRY = 1062;

	private final StepWorkers workers;
	private final ProcessedMessageRepository processedMessages;
	private final ExternalApiCallRepository externalApiCalls;
	private final OutboxAppender outbox;
	private final Clock clock;

	/** 기한과 같은 시각이면 만료다. 오케스트레이터가 그 시각에 다시 지시하므로(next_check_at <= now) 두 쪽의 경계를 맞춘다. */
	public boolean isExpired(StepCommand command, LocalDateTime now) {
		return !now.isBefore(command.expiresAt());
	}

	/** 이 메시지를 이미 처리했는지(성공이든 실패든 보고까지 커밋했는지). */
	public boolean isProcessed(String messageId) {
		return processedMessages.exists(messageId);
	}

	public PerformedStep<?> perform(String messageId, StepCommand command) {
		return perform(messageId, command, Lane.PRIMARY);
	}

	/** lane은 허가 게이트가 정한 차선이다. 워커가 외부 API를 고를 때 쓴다. */
	public PerformedStep<?> perform(String messageId, StepCommand command, Lane lane) {
		StepWorker<?> worker = workerOf(command);
		try {
			return performWith(worker, command,
					new ExternalApiCalls(externalApiCalls, clock, messageId, command, lane));
		} catch (ExternalApiException failure) {
			throw new StepFailedException(failure.held() ? StepFailure.held(failure.getMessage())
					: failure.retryable() ? StepFailure.retryable(failure.getMessage())
							: StepFailure.permanent(failure.getMessage()));
		} catch (StepRejectedException rejected) {
			throw new StepFailedException(StepFailure.permanent(rejected.getMessage()));
		}
	}

	/** 처리 이력, 스냅샷, 성공 보고. 다른 워커가 같은 메시지를 먼저 처리했으면 false. */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean complete(String messageId, PerformedStep<?> performed) {
		if (!record(messageId, performed.command())) {
			return false;
		}
		performed.save();
		report(StepResult.success(performed.command()));
		return true;
	}

	/** 처리 이력과 실패 보고. 다른 워커가 같은 메시지를 먼저 처리했으면 false. */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean reportFailure(String messageId, StepCommand command, StepFailure failure) {
		if (!record(messageId, command)) {
			return false;
		}
		report(StepResult.failure(command, failure));
		return true;
	}

	/**
	 * 받은 값을 저장할 수 없음(열 길이 초과 등). 스냅샷 저장은 있으면 시도 번호로 고르는 upsert라 중복으로는 나지 않는 오류이고, 다시 받아도 같다.
	 * 보고하지 않으면 재전달과 재지시마다 외부 API를 다시 부르고 사유가 TIMEOUT으로 남는다.
	 *
	 * <p>예외: UNIQUE 충돌은 정규화의 코어 등록에서만 난다(같은 새 전시장을 두 전시가 동시에 만들 때. 코어의 resolve-or-create는
	 * 먼저 찾고 없으면 만든다). 다음 시도에서는 이미 있는 행을 찾으므로 다시 하면 나을 수 있는 실패로 보고한다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean reportUnsavable(String messageId, StepCommand command, DataIntegrityViolationException unsavable) {
		String cause = unsavable.getMostSpecificCause().getMessage();
		return reportFailure(messageId, command, isUniqueConflict(unsavable)
				? StepFailure.retryable("REGISTRATION_CONFLICT: " + cause)
				: StepFailure.permanent("SNAPSHOT_UNSAVABLE: " + cause));
	}

	/** MySQL 중복 키(1062)인지. */
	private static boolean isUniqueConflict(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
			if (t instanceof java.sql.SQLException sql && sql.getErrorCode() == MYSQL_DUPLICATE_ENTRY) {
				return true;
			}
		}
		return false;
	}

	private StepWorker<?> workerOf(StepCommand command) {
		return workers.workerOf(command.stepType())
				.orElseThrow(() -> new IllegalStateException("no worker for " + command.stepType()));
	}

	private static <T> PerformedStep<T> performWith(StepWorker<T> worker, StepCommand command, ExternalApiCalls calls) {
		return new PerformedStep<>(command, worker, worker.perform(command, calls));
	}

	private boolean record(String messageId, StepCommand command) {
		return processedMessages.record(messageId, command, LocalDateTime.now(clock));
	}

	private void report(StepResult result) {
		outbox.append(IngestionQueues.RESULTS, result.externalId(), StepMessageMapper.resultFields(result));
	}
}
