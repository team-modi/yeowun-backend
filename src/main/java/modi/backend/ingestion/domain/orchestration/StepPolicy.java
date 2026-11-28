package modi.backend.ingestion.domain.orchestration;

import java.time.Duration;

/**
 * 단계별 정책값. 값은 설정이 진실이라 상태 전이 메서드가 인자로 받는다.
 *
 * @param workers 서버 한 대가 이 단계에 쓰는 워커 수
 * @param timeout 응답 기한. 지나면 오케스트레이터가 다시 지시한다
 * @param callTimeout 워커 호출 한 번의 진짜 상한. 시도마다 연결 시간 초과와 응답 시간 초과를 다 쓰고, 그 사이 재시도 대기 최대와
 *        fallback까지 더한 값
 * @param maxAttempts 시도 상한
 * @param maxInFlight 동시에 지시해 두는 전시 수의 상한(서버 전체)
 */
public record StepPolicy(int workers, Duration timeout, Duration callTimeout, int maxAttempts, int maxInFlight) {

	public StepPolicy {
		if (isNotPositive(timeout) || isNotPositive(callTimeout)) {
			throw new IllegalArgumentException("timeout and callTimeout must be positive");
		}
		if (workers < 1 || maxAttempts < 1 || maxInFlight < 1) {
			throw new IllegalArgumentException("workers, maxAttempts and maxInFlight must be at least 1");
		}
	}

	/** 서버 한 대만 남았을 때 마지막 커맨드가 끝나기까지의 최악 시간. 워커들이 동시 지시 건을 나눠 차례로 처리한다. */
	public Duration worstWait() {
		int rounds = Math.ceilDiv(maxInFlight, workers);
		return callTimeout.multipliedBy(rounds);
	}

	/** 장애가 없는데도 응답 기한을 넘길 수 있는지. */
	public boolean canTimeOutWithoutFailure() {
		return worstWait().compareTo(timeout) >= 0;
	}

	private static boolean isNotPositive(Duration duration) {
		return duration == null || duration.isNegative() || duration.isZero();
	}
}
