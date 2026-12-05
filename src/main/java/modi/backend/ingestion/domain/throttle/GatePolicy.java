package modi.backend.ingestion.domain.throttle;

import java.time.Duration;
import java.time.LocalTime;

import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;

/**
 * (큐, 그룹) 하나의 허가 정책(불변).
 *
 * @param stream 커맨드 큐
 * @param group 그 큐를 읽는 컨슈머 그룹
 * @param ratePerMinute 서버 전체에서 1분에 내주는 허가 수
 * @param primaryUntil 이 시각(KST) 전에는 허가가 올 때까지 기다리고, 이 시각부터는 기다리지 않는다(하루 단위, 00:00부터 다시 기다린다)
 * @param waitChunk 한 번에 기다리는 시간의 상한. Redis 명령 대기 한도(spring.data.redis.timeout, 5초)보다 짧아야 한다
 */
public record GatePolicy(StreamName stream, StreamGroup group, int ratePerMinute, LocalTime primaryUntil,
		Duration waitChunk) {

	public GatePolicy {
		if (stream == null || group == null || primaryUntil == null) {
			throw new IllegalArgumentException("stream, group and primaryUntil are required");
		}
		if (ratePerMinute < 1) {
			throw new IllegalArgumentException("ratePerMinute must be at least 1");
		}
		if (waitChunk == null || waitChunk.isNegative() || waitChunk.isZero()) {
			throw new IllegalArgumentException("waitChunk must be positive");
		}
	}

	/** 허가 한 장의 간격. 1분 8장이면 7.5초. */
	public Duration permitInterval() {
		return Duration.ofMillis(60_000L / ratePerMinute);
	}

	/** 마감까지 남은 시간. 마감이 지났으면 0이다. */
	public Duration untilCutoff(LocalTime now) {
		return now.isBefore(primaryUntil) ? Duration.between(now, primaryUntil) : Duration.ZERO;
	}

	/** 지금 허가를 기다리는지(마감 전인지). */
	public boolean waitsAt(LocalTime now) {
		return !untilCutoff(now).isZero();
	}

	/** 이번 한 번 기다릴 시간: waitChunk와 마감까지 남은 시간 중 짧은 쪽. 0이면 기다리지 않는다. */
	public Duration waitBudget(LocalTime now) {
		Duration until = untilCutoff(now);
		return until.compareTo(waitChunk) < 0 ? until : waitChunk;
	}

	/**
	 * 서버 한 대만 남았을 때 마지막 커맨드가 끝나기까지의 최악 시간: 동시 지시한 커맨드 수만큼 허가를 받는 시간에 워커들이 나눠 부르는 시간
	 * ({@link StepPolicy#worstWait()})을 더한다. 허가를 기다리는 동안에도 다른 워커는 부르고 있으므로 넉넉한 상한이다.
	 */
	public Duration worstWait(StepPolicy step) {
		return permitInterval().multipliedBy(step.maxInFlight()).plus(step.worstWait());
	}
}
