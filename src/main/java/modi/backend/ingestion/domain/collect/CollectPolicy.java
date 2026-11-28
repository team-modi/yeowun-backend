package modi.backend.ingestion.domain.collect;

import java.time.Duration;
import java.time.LocalTime;

import modi.backend.ingestion.domain.orchestration.RetryBackoff;

/**
 * 목록 수집의 정책.
 *
 * @param startAt 하루의 수집을 시작할 수 있는 시각. 이 시각을 지나서 켜져도 그날 안에 수집한다
 * @param lease 맡은 서버가 끝내지 못했다고 보기까지의 시간
 * @param maxAttempts 시도 상한
 */
public record CollectPolicy(LocalTime startAt, Duration lease, int maxAttempts, RetryBackoff backoff) {
}
