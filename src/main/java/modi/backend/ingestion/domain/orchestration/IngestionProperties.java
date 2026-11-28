package modi.backend.ingestion.domain.orchestration;

import java.time.Duration;
import java.time.LocalTime;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

import modi.backend.ingestion.domain.step.StepType;

/**
 * 수집 설정: 단계 정책(타임아웃, 시도 상한, 동시 지시 상한), 재시도 백오프, 재지시 주기,
 * 단계별 워커 수와 결과 컨슈머 수. 메시징 설정은 app.ingestion.messaging에 있다.
 */
@ConfigurationProperties(prefix = "app.ingestion")
public record IngestionProperties(
		Map<StepType, StepConfig> steps,
		Backoff backoff,
		Redispatch redispatch,
		Consumers consumers,
		Collect collect) {

	public record StepConfig(int workers, Duration timeout, Duration callTimeout, int maxAttempts, int maxInFlight) {
	}

	/** @param hold 보류(회로 열림)한 단계를 다시 지시하기까지. 회로의 열림 시간과 같게 둔다(비우면 기동 때 실패) */
	public record Backoff(Duration base, Duration max, double jitterRatio, Duration hold) {
	}

	public record Redispatch(Duration interval, int batchSize) {
	}

	public record Consumers(int results) {
	}

	/** 하루 한 번의 목록 수집. */
	public record Collect(LocalTime startAt, Duration lease, int maxAttempts, Backoff backoff) {
	}

	public IngestionProperties {
		if (steps == null) {
			steps = Map.of();
		}
		if (backoff == null) {
			backoff = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.2, Duration.ofSeconds(60));
		}
		if (redispatch == null) {
			redispatch = new Redispatch(Duration.ofSeconds(1), 100);
		}
		if (consumers == null) {
			consumers = new Consumers(2);
		}
		if (collect == null) {
			collect = new Collect(LocalTime.of(1, 0), Duration.ofMinutes(5), 8,
					new Backoff(Duration.ofMinutes(1), Duration.ofMinutes(30), 0.2, null));
		}
	}
}
