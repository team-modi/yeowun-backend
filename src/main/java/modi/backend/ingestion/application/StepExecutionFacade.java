package modi.backend.ingestion.application;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.execution.PerformedStep;
import modi.backend.ingestion.domain.execution.StepExecutor;
import modi.backend.ingestion.domain.execution.StepFailedException;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.support.OutsideTransaction;

/**
 * 커맨드 메시지 하나의 실행 흐름(글 9번 의사 코드).
 *
 * <ol>
 *   <li>만료면 끝</li>
 *   <li>사전 체크: 처리 이력에 메시지 ID가 있으면 끝(외부 API도 보고도 다시 하지 않음). 트랜잭션 밖 짧은 조회다</li>
 *   <li>수행: 트랜잭션 밖에서 외부 API 호출. 호출마다 요청 기록을 먼저 커밋하고 결과를 받으면 갱신한다(글 10번)</li>
 *   <li>한 트랜잭션: 처리 이력 저장(사후 체크, UNIQUE에 걸리면 끝), 스냅샷 저장, 결과 보고 저장(outbox). 실패면 스냅샷 없이 같은 모양</li>
 *   <li>저장할 수 없는 값이면 그 트랜잭션을 되돌리고 처리 이력과 실패 보고를 새 트랜잭션으로</li>
 * </ol>
 * 판단(만료, 워커 고르기, 실패 분류)은 StepExecutor가 한다.
 */
@Service
@RequiredArgsConstructor
public class StepExecutionFacade {

	public enum Outcome {
		/** 성공을 보고함. */
		COMPLETED,
		/** 이미 처리한 메시지라 외부 API도 보고도 하지 않음(사전 체크), 또는 다른 워커가 먼저 반영해 보고하지 않음(사후 체크). */
		ALREADY_PROCESSED,
		/** 실패를 보고함. */
		FAILED,
		/** 만료라 실행하지 않음. */
		EXPIRED
	}

	private final StepExecutor executor;
	private final TransactionTemplate tx;
	private final Clock clock;

	/**
	 * 외부 API 호출이 트랜잭션 안에 들어가지 않게, 트랜잭션 안에서 부르면 거절한다.
	 *
	 * @param messageId 커맨드 메시지 ID(outbox event_id). 릴레이 재발행과 넘겨받기에서는 같고, 재지시에서는 새로 생긴다
	 */
	public Outcome execute(String messageId, StepCommand command) {
		return execute(messageId, command, Lane.PRIMARY);
	}

	/** lane은 허가 게이트가 정한 차선이다(게이트가 없는 큐는 PRIMARY). */
	public Outcome execute(String messageId, StepCommand command, Lane lane) {
		OutsideTransaction.require();
		if (executor.isExpired(command, LocalDateTime.now(clock))) {
			return Outcome.EXPIRED;
		}
		if (executor.isProcessed(messageId)) {
			return Outcome.ALREADY_PROCESSED;
		}
		PerformedStep<?> performed;
		try {
			performed = executor.perform(messageId, command, lane);
		} catch (StepFailedException failed) {
			return reported(tx.execute(status -> executor.reportFailure(messageId, command, failed.failure())),
					Outcome.FAILED);
		}
		try {
			return reported(tx.execute(status -> executor.complete(messageId, performed)), Outcome.COMPLETED);
		} catch (DataIntegrityViolationException unsavable) {
			return reported(tx.execute(status -> executor.reportUnsavable(messageId, command, unsavable)),
					Outcome.FAILED);
		}
	}

	private static Outcome reported(Boolean recorded, Outcome outcome) {
		return Boolean.TRUE.equals(recorded) ? outcome : Outcome.ALREADY_PROCESSED;
	}
}
