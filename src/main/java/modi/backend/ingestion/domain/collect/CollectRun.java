package modi.backend.ingestion.domain.collect;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 하루 한 번의 목록 수집 실행. 어느 서버가 맡았고 몇 번째 시도인지, 왜 실패했는지를 남긴다.
 *
 * <ul>
 *   <li>맡은 서버가 종료되면 선점이 끝난 뒤 다른 서버가 이어서 한다(등록이 멱등이라 처음부터 다시 받는다)</li>
 *   <li>결과는 지금 시도의 것만 받는다. 선점을 잃은 느린 실행이 뒤늦게 끝나도 새 실행을 되돌리지 않는다</li>
 * </ul>
 */
@Entity
@Table(name = "collect_run")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CollectRun {

	private static final int ERROR_LENGTH = 500;
	private static final String LEASE_EXPIRED = "LEASE_EXPIRED";

	@Id
	@Column(name = "run_date")
	private LocalDate runDate;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private CollectRunStatus status;

	@Column(name = "attempt_count", nullable = false)
	private int attemptCount;

	@Column(name = "next_check_at")
	private LocalDateTime nextCheckAt;

	@Column(name = "last_error", length = ERROR_LENGTH)
	private String lastError;

	@Column(name = "fetched", nullable = false)
	private int fetched;

	@Column(name = "created", nullable = false)
	private int created;

	@Column(name = "started_at")
	private LocalDateTime startedAt;

	@Column(name = "finished_at")
	private LocalDateTime finishedAt;

	/** 맡을 수 있으면 맡는다. 맡은 서버가 상한만큼 끝내지 못했으면 중단한다. */
	CollectClaim.Outcome claim(LocalDateTime now, CollectPolicy policy) {
		if (status == CollectRunStatus.COMPLETED || status == CollectRunStatus.HALTED) {
			return CollectClaim.Outcome.NOT_DUE;
		}
		if (nextCheckAt != null && nextCheckAt.isAfter(now)) {
			return CollectClaim.Outcome.NOT_DUE;
		}
		if (attemptCount >= policy.maxAttempts()) {
			halt(LEASE_EXPIRED, now);
			return CollectClaim.Outcome.HALTED;
		}
		status = CollectRunStatus.RUNNING;
		attemptCount++;
		nextCheckAt = now.plus(policy.lease());
		if (startedAt == null) {
			startedAt = now;
		}
		return CollectClaim.Outcome.CLAIMED;
	}

	/** 완료로 바꾼다. 지금 시도가 아니면 무시한다. note는 등록하지 못한 전시처럼 완료했어도 남길 사유. */
	void complete(int attemptNo, int fetchedCount, int createdCount, String note, LocalDateTime now) {
		if (!isCurrent(attemptNo)) {
			return;
		}
		status = CollectRunStatus.COMPLETED;
		fetched = fetchedCount;
		created = createdCount;
		lastError = truncate(note);
		nextCheckAt = null;
		finishedAt = now;
	}

	/** 실패를 남기고 재시도를 예약하거나 중단한다. 중단했으면 true, 지금 시도가 아니면 무시하고 false. */
	boolean fail(int attemptNo, String reason, LocalDateTime now, CollectPolicy policy) {
		if (!isCurrent(attemptNo)) {
			return false;
		}
		if (attemptCount >= policy.maxAttempts()) {
			halt(reason, now);
			return true;
		}
		status = CollectRunStatus.RETRY_WAITING;
		lastError = truncate(reason);
		nextCheckAt = now.plus(policy.backoff().delay(attemptCount, runDate.toEpochDay()));
		return false;
	}

	/** 재처리: 중단된 실행을 대기로 되돌린다. 중단된 것이 아니면 false. */
	boolean reopen() {
		if (status != CollectRunStatus.HALTED) {
			return false;
		}
		status = CollectRunStatus.PENDING;
		attemptCount = 0;
		nextCheckAt = null;
		finishedAt = null;
		return true;
	}

	private void halt(String reason, LocalDateTime now) {
		status = CollectRunStatus.HALTED;
		lastError = truncate(reason);
		nextCheckAt = null;
		finishedAt = now;
	}

	private boolean isCurrent(int attemptNo) {
		return status == CollectRunStatus.RUNNING && attemptCount == attemptNo;
	}

	private static String truncate(String value) {
		return value == null || value.length() <= ERROR_LENGTH ? value : value.substring(0, ERROR_LENGTH);
	}
}
