package modi.backend.ingestion.domain.orchestration;

import java.time.Duration;
import java.util.SplittableRandom;

/**
 * 재시도 대기 시간. base × 2^(attempts-1), 상한 max, 지터 ±jitterRatio.
 * 지터는 seed로 정해져 같은 전시, 같은 시도면 같은 값이다(테스트가 재현 가능하게).
 *
 * @param hold 보류(회로 열림)한 단계를 다시 지시하기까지. 회로의 열림 시간과 같게 둔다. 보류가 없는 곳(목록 수집)은 0
 */
public record RetryBackoff(Duration base, Duration max, double jitterRatio, Duration hold) {

	public RetryBackoff {
		if (jitterRatio < 0 || jitterRatio >= 1) {
			throw new IllegalArgumentException("jitterRatio must be in [0, 1)");
		}
		if (hold == null || hold.isNegative()) {
			throw new IllegalArgumentException("hold must not be negative");
		}
	}

	/** 보류가 없는 곳의 백오프. */
	public RetryBackoff(Duration base, Duration max, double jitterRatio) {
		this(base, max, jitterRatio, Duration.ZERO);
	}

	public Duration delay(int attempts, long seed) {
		int exponent = Math.max(0, Math.min(attempts - 1, 30));
		long millis = Math.min(max.toMillis(), base.toMillis() * (1L << exponent));
		if (jitterRatio == 0) {
			return Duration.ofMillis(millis);
		}
		double factor = 1 + (new SplittableRandom(seed * 31 + attempts).nextDouble() * 2 - 1) * jitterRatio;
		return Duration.ofMillis(Math.round(millis * factor));
	}
}
