package modi.backend.ingestion.infra.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import modi.backend.ingestion.domain.orchestration.IngestionFlow;
import modi.backend.ingestion.domain.orchestration.IngestionPolicy;
import modi.backend.ingestion.domain.orchestration.RetryBackoff;
import modi.backend.ingestion.domain.orchestration.StepPolicy;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.messaging.StreamGroup;
import modi.backend.ingestion.messaging.StreamName;
import modi.backend.ingestion.messaging.StreamReader;
import modi.backend.ingestion.support.IngestionIntegrationTest;

/** 허가 스트림 게이트와 발급기(실제 Redis), 게이트 정책, 기동 검사. */
class PermitGateTest extends IngestionIntegrationTest {

	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final StreamName GENRE = new StreamName("collect.cmd.genre");
	private static final StreamGroup WORKERS = new StreamGroup("workers");
	private static final Duration REDIS_TIMEOUT = Duration.ofSeconds(5);
	/** 지금은 10:00이다. */
	private static final Clock TEN = Clock.fixed(LocalDate.of(2026, 12, 5).atTime(10, 0).atZone(SEOUL).toInstant(), SEOUL);

	@Autowired
	StreamReader reader;

	@Test
	void stream_oneSlotIsIssuedOnce_evenFromTwoServers_andHoldsAtMostOne() {
		GatePolicy policy = policy(LocalTime.of(11, 0));
		PermitIssuer app1 = new PermitIssuer(List.of(policy), redis, TEN);
		PermitIssuer app2 = new PermitIssuer(List.of(policy), redis, TEN);

		assertThat(app1.issue(policy, 7_500)).isTrue();
		assertThat(app2.issue(policy, 7_500)).as("같은 칸은 먼저 올린 한 대만").isFalse();
		assertThat(app2.issue(policy, 15_000)).isTrue();
		assertThat(app1.issue(policy, 22_500)).isTrue();

		assertThat(redis.opsForStream().size("collect.permit.genre")).as("MAXLEN 1이라 쌓이지 않는다").isEqualTo(1);
	}

	@Test
	void stream_workerWaitsWithBlock_thenTakesThePermit_beforeCutoff() {
		GatePolicy policy = policy(LocalTime.of(11, 0));
		RedisStreamGate gate = new RedisStreamGate(policy, redis, reader, TEN);
		PermitIssuer issuer = new PermitIssuer(List.of(policy), redis, TEN);

		long started = System.nanoTime();
		assertThat(gate.acquire("app-1-genre-0")).as("허가가 없으면 BLOCK으로 기다리다 빈손").isEmpty();
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(150));

		issuer.issue(policy, 7_500);
		assertThat(gate.acquire("app-1-genre-0")).contains(Lane.PRIMARY);
		assertThat(gate.acquire("app-2-genre-0")).as("한 장은 한 워커만").isEmpty();
		assertThat(reader.pendingCount(RedisStreamGate.permitStreamOf(policy), WORKERS)).as("NOACK라 미확인 목록이 없다")
				.isZero();
	}

	@Test
	void stream_afterCutoff_readsOnceWithoutBlock_andOverflowsWhenNoPermit() {
		GatePolicy policy = policy(LocalTime.of(9, 0));
		RedisStreamGate gate = new RedisStreamGate(policy, redis, reader, TEN);
		PermitIssuer issuer = new PermitIssuer(List.of(policy), redis, TEN);

		long started = System.nanoTime();
		assertThat(gate.acquire("w")).contains(Lane.OVERFLOW);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).as("BLOCK 없이 바로").isLessThan(Duration.ofMillis(150));

		issuer.issue(policy, 7_500);
		assertThat(gate.acquire("w")).as("마감 뒤라도 허가가 있으면 Gemini").contains(Lane.PRIMARY);
	}

	@Test
	void reclaimedCommand_waitsForAPermitAtMostTheLimit_thenGoesPrimaryWithoutOne() {
		// 넘겨받은 커맨드는 이미 미확인 목록에 있다. 허가를 오래 기다리면 reclaim-idle이 지나 다른 컨슈머가 또 넘겨받아 외부 API를
		// 두 번 부르므로, 상한(reclaim-idle − call-timeout)까지만 기다리고 허가 없이 주 공급자로 간다(429면 회로가 OpenAI로 넘긴다)
		RedisStreamGate gate = new RedisStreamGate(new GatePolicy(GENRE, WORKERS, 8, LocalTime.of(11, 0),
				Duration.ofMillis(400)), redis, reader, TEN);

		long started = System.nanoTime();
		Lane lane = assertTimeoutPreemptively(Duration.ofSeconds(3), () -> gate.acquireWithin("w", Duration.ofMillis(500),
				() -> true));
		Duration took = Duration.ofNanos(System.nanoTime() - started);

		assertThat(lane).isEqualTo(Lane.PRIMARY);
		assertThat(took).as("한 번에 400ms씩 기다려도 상한 500ms를 넘기지 않는다(넘기면 800ms)")
				.isBetween(Duration.ofMillis(450), Duration.ofMillis(700));
	}

	@Test
	void reclaimedCommand_takesThePermit_whenOneComesWithinTheLimit_andStopsWhenShuttingDown() {
		GatePolicy policy = policy(LocalTime.of(11, 0));
		RedisStreamGate gate = new RedisStreamGate(policy, redis, reader, TEN);
		new PermitIssuer(List.of(policy), redis, TEN).issue(policy, 7_500);

		assertThat(gate.acquireWithin("w", Duration.ofSeconds(25), () -> true)).isEqualTo(Lane.PRIMARY);
		assertThat(gate.acquire("w2")).as("한 장은 한 번만").isEmpty();
		assertThatThrownBy(() -> gate.acquireWithin("w", Duration.ofSeconds(25), () -> false))
				.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void validate_rejectsWaitLongerThanRedisTimeout_andStepThatCanTimeOutWhileWaiting() {
		GatePolicy genre = new GatePolicy(GENRE, WORKERS, 8, LocalTime.of(11, 0), Duration.ofMillis(1500));

		assertThatThrownBy(() -> ThrottleConfig.validate(new GatePolicy(GENRE, WORKERS, 8, LocalTime.of(11, 0),
				REDIS_TIMEOUT), ingestion(3), REDIS_TIMEOUT))
				.hasMessageContaining("wait-chunk");
		// 장르 6건: 6 × 7.5초 + ceil(6 ÷ 2) × 45초 = 180초 ≥ 140초
		assertThatThrownBy(() -> ThrottleConfig.validate(genre, ingestion(6), REDIS_TIMEOUT))
				.hasMessageContaining("can time out while waiting");
		// 장르 3건: 3 × 7.5초 + ceil(3 ÷ 2) × 45초 = 112.5초 < 140초
		assertThatCode(() -> ThrottleConfig.validate(genre, ingestion(3), REDIS_TIMEOUT)).doesNotThrowAnyException();
	}

	@Test
	void policy_waitBudget_isShorterOfChunkAndTimeUntilCutoff() {
		GatePolicy policy = new GatePolicy(GENRE, WORKERS, 8, LocalTime.of(11, 0), Duration.ofMillis(1500));

		assertThat(policy.permitInterval()).isEqualTo(Duration.ofMillis(7500));
		assertThat(policy.waitBudget(LocalTime.of(10, 0))).isEqualTo(Duration.ofMillis(1500));
		assertThat(policy.waitBudget(LocalTime.of(10, 59, 59, 500_000_000))).isEqualTo(Duration.ofMillis(500));
		assertThat(policy.waitBudget(LocalTime.of(11, 0))).isZero();
		assertThat(Optional.of(policy.waitsAt(LocalTime.of(23, 0)))).contains(false);
	}

	private static GatePolicy policy(LocalTime primaryUntil) {
		return new GatePolicy(GENRE, WORKERS, 8, primaryUntil, Duration.ofMillis(200));
	}

	/** 장르 단계만 여운 값(workers 2, timeout 140초, call-timeout 45초)에 동시 지시 상한을 바꾼 정책. */
	private static IngestionPolicy ingestion(int genreMaxInFlight) {
		Map<StepType, StepPolicy> policies = new EnumMap<>(StepType.class);
		for (StepType step : StepType.values()) {
			policies.put(step, new StepPolicy(2, Duration.ofSeconds(30), Duration.ofSeconds(1), 4, 1));
		}
		policies.put(StepType.GENRE_CLASSIFICATION,
				new StepPolicy(2, Duration.ofSeconds(140), Duration.ofSeconds(45), 4, genreMaxInFlight));
		return new IngestionPolicy(IngestionFlow.STANDARD, policies,
				new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(1), 0.0, Duration.ofSeconds(60)));
	}
}
