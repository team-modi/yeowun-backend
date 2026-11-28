package modi.backend.ingestion.domain.orchestration.entity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import modi.backend.ingestion.domain.orchestration.ExpiryOutcome;
import modi.backend.ingestion.domain.orchestration.FailureOutcome;
import modi.backend.ingestion.domain.orchestration.HaltedStep;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.StepTransitioned;
import modi.backend.ingestion.domain.step.StepCommand;
import modi.backend.ingestion.domain.step.StepFailure;
import modi.backend.ingestion.domain.step.StepType;

/**
 * 전시 한 건의 단계 하나. 애그리거트 {@link ExhibitionIngestion}의 자식 엔티티라 상태 전이 메서드는 패키지 안에서만 보인다.
 * 바꾸는 길은 루트를 거치는 것 하나다.
 *
 * <ul>
 *   <li>attempts는 재시도 예산이라 관리자 retry가 0으로 되돌린다. 회로가 열려 보류한 지시는 예산에서 빼 준다</li>
 *   <li>dispatch_no는 되돌리지 않는다. 늦게 온 실패가 지금 지시의 것인지 이 번호로만 가린다</li>
 *   <li>성공은 완료만 아니면 받는다. 늦은 성공도 스냅샷에 이미 쓰인 유효한 데이터다</li>
 * </ul>
 */
@Entity
@Table(name = "ingestion_step")
@IdClass(IngestionStepId.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class IngestionStep {

	private static final int ERROR_LENGTH = 500;
	private static final String TIMEOUT = "TIMEOUT";
	private static final Set<StepStatus> DUE_STATUSES =
			EnumSet.of(StepStatus.PENDING, StepStatus.DISPATCHED, StepStatus.RETRY_WAITING);

	@Id
	@Column(name = "external_id", length = 100)
	private String externalId;

	@Id
	@Enumerated(EnumType.STRING)
	@Column(name = "step_type", length = 30)
	private StepType stepType;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private StepStatus status;

	@Column(name = "attempt_count", nullable = false)
	private int attemptCount;

	@Column(name = "attempt_no", nullable = false)
	private int attemptNo;

	@Column(name = "next_check_at")
	private LocalDateTime nextCheckAt;

	@Column(name = "last_error", length = ERROR_LENGTH)
	private String lastError;

	@Column(name = "updated_at", nullable = false)
	private LocalDateTime updatedAt;

	/** 이번 트랜잭션에서 바뀐 상태. 테이블에 저장하지 않는다. */
	@Transient
	@Getter(AccessLevel.NONE)
	private final List<StepTransitioned> transitions = new ArrayList<>();

	static IngestionStep pending(String externalId, StepType stepType, LocalDateTime now) {
		IngestionStep row = new IngestionStep();
		row.externalId = externalId;
		row.stepType = stepType;
		row.status = StepStatus.PENDING;
		row.updatedAt = now;
		return row;
	}

	/** 지시한다. 재지시도 이 메서드를 쓴다. */
	StepCommand dispatch(LocalDateTime now, StepPolicy policy) {
		if (status == StepStatus.COMPLETED || status == StepStatus.HALTED) {
			throw new IllegalStateException("cannot dispatch %s %s in %s".formatted(externalId, stepType, status));
		}
		attemptCount++;
		attemptNo++;
		nextCheckAt = now.plus(policy.timeout());
		moveTo(StepStatus.DISPATCHED, status == StepStatus.DISPATCHED ? TIMEOUT : null, now);
		return new StepCommand(externalId, stepType, attemptNo, nextCheckAt);
	}

	/** 의존이 끝났지만 동시 지시 상한에 걸려 자리를 기다린다. 주기 실행이 자리가 날 때 지시한다. */
	void awaitCapacity(LocalDateTime now) {
		if (status != StepStatus.PENDING) {
			throw new IllegalStateException("only pending step can await capacity: " + status);
		}
		if (nextCheckAt == null) {
			nextCheckAt = now;
			updatedAt = now;
		}
	}

	boolean isAwaitingCapacity() {
		return status == StepStatus.PENDING && nextCheckAt != null;
	}

	/** 성공 보고를 받는다. 이미 완료면 false(중복). */
	boolean complete(LocalDateTime now) {
		if (status == StepStatus.COMPLETED) {
			return false;
		}
		nextCheckAt = null;
		lastError = null;
		moveTo(StepStatus.COMPLETED, null, now);
		return true;
	}

	/** 실패 보고를 받는다. 이전 시도의 실패면 버린다. */
	FailureOutcome fail(int reportedAttemptNo, StepFailure failure, LocalDateTime now, StepPolicy policy,
			RetryBackoff backoff) {
		if (status != StepStatus.DISPATCHED || reportedAttemptNo != attemptNo) {
			return FailureOutcome.IGNORED;
		}
		lastError = truncate(failure.reason());
		if (failure.isHeld()) {
			// 회로가 열려 외부 API를 부르지 못한 지시는 시도 횟수에 넣지 않는다. 지시할 때 올린 것을 돌려주고, 회로가 확인 상태로
			// 바뀔 시각(열림 시간 뒤)에 다시 지시한다. 시도 번호는 지시 때마다 그대로 올라간다
			attemptCount--;
			moveTo(StepStatus.RETRY_WAITING, lastError, now);
			nextCheckAt = now.plus(backoff.hold());
			return FailureOutcome.RETRY_SCHEDULED;
		}
		if (failure.isRetryable() && attemptCount < policy.maxAttempts()) {
			moveTo(StepStatus.RETRY_WAITING, lastError, now);
			nextCheckAt = now.plus(backoff.delay(attemptCount, jitterSeed()));
			return FailureOutcome.RETRY_SCHEDULED;
		}
		nextCheckAt = null;
		moveTo(StepStatus.HALTED, lastError, now);
		return FailureOutcome.HALTED;
	}

	/** 재지시 대상인지. 의존 대기 중인 PENDING(next_check_at 없음)은 아니다. */
	boolean isOverdue(LocalDateTime now) {
		return DUE_STATUSES.contains(status) && nextCheckAt != null && !nextCheckAt.isAfter(now);
	}

	/** 응답 기한이 지난 지시의 판정. REDISPATCH면 호출자가 dispatch를 부른다. */
	ExpiryOutcome expire(LocalDateTime now, StepPolicy policy) {
		if (status != StepStatus.DISPATCHED || !isOverdue(now)) {
			throw new IllegalStateException("not expired: %s %s %s".formatted(externalId, stepType, status));
		}
		if (attemptCount < policy.maxAttempts()) {
			return ExpiryOutcome.REDISPATCH;
		}
		nextCheckAt = null;
		lastError = TIMEOUT;
		moveTo(StepStatus.HALTED, lastError, now);
		return ExpiryOutcome.HALTED;
	}

	/** 재처리: 중단된 단계만 대기로 되살리고 시도 횟수를 처음으로 돌린다. 시도 번호는 그대로 둔다. */
	void resume(LocalDateTime now) {
		if (status != StepStatus.HALTED) {
			throw new IllegalStateException("only halted step can be resumed: " + status);
		}
		attemptCount = 0;
		nextCheckAt = null;
		moveTo(StepStatus.PENDING, "REPROCESS", now);
	}

	/** 쌓인 상태 변화를 꺼내고 비운다. 루트가 결정에 담아 이력으로 남긴다. */
	List<StepTransitioned> drainTransitions() {
		List<StepTransitioned> drained = List.copyOf(transitions);
		transitions.clear();
		return drained;
	}

	private void moveTo(StepStatus to, String reason, LocalDateTime now) {
		transitions.add(new StepTransitioned(externalId, stepType, attemptNo, status, to, reason, now));
		status = to;
		updatedAt = now;
	}

	HaltedStep toHaltedStep() {
		return new HaltedStep(stepType, lastError);
	}

	private long jitterSeed() {
		return externalId.hashCode() * 31L + stepType.ordinal();
	}

	private static String truncate(String error) {
		if (error == null || error.length() <= ERROR_LENGTH) {
			return error;
		}
		return error.substring(0, ERROR_LENGTH);
	}
}
