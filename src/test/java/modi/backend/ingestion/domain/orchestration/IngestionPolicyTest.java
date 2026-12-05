package modi.backend.ingestion.domain.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import modi.backend.ingestion.config.GooglePlaceConfig;
import modi.backend.ingestion.config.KoreaCultureInformationClientConfig;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.domain.throttle.GatePolicy;
import modi.backend.ingestion.domain.throttle.ThrottleProperties;
import modi.backend.ingestion.messaging.MessagingProperties;

class IngestionPolicyTest {

	@Test
	void stepWithoutPolicy_failsAtConstruction() {
		Map<StepType, StepPolicy> onlyDetail = Map.of(StepType.DETAIL_COLLECTION, policy(2, 30, 3, 10));

		assertThatThrownBy(() -> ingestionPolicy(onlyDetail))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("GENRE_CLASSIFICATION");
	}

	@Test
	void rejectsPolicyThatTimesOutWithoutFailure() {
		// 서버 한 대만 남으면 커맨드 6건을 워커 2개가 3건씩 나눠 한다. 한 건에 30초면 마지막 건은 90초 뒤라 장애가 없어도 기한을 넘긴다.
		assertThatThrownBy(() -> ingestionPolicy(all(policy(2, 90, 30, 6))))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("DETAIL_COLLECTION");
		assertThatCode(() -> ingestionPolicy(all(policy(2, 91, 30, 6)))).doesNotThrowAnyException();
	}

	@Test
	void roundsUpWhenWorkersDoNotDivideInFlightEvenly() {
		// 7건 ÷ 2 = 4건씩(올림), 4 × 10초 = 40초
		assertThatThrownBy(() -> ingestionPolicy(all(policy(2, 40, 10, 7)))).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void reclaimIdle_mustBeLongerThanTheLongestCall() {
		IngestionPolicy policy = ingestionPolicy(all(policy(2, 91, 30, 6)));

		assertThatThrownBy(() -> policy.requireLongerThanLongestCall(Duration.ofSeconds(30)))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("reclaim-idle");
		assertThatCode(() -> policy.requireLongerThanLongestCall(Duration.ofSeconds(31))).doesNotThrowAnyException();
	}

	@Test
	void applicationYaml_satisfiesThePolicy_andReadsOneCommandAtATime() throws IOException {
		Binder binder = applicationYaml();

		IngestionPolicy policy = IngestionPolicy.from(IngestionFlow.STANDARD,
				binder.bind("app.ingestion", IngestionProperties.class).get());
		// 시도 상한은 모든 단계가 처음 1번과 재시도 3번이다. 장르 동시 지시 상한 3건은 허가 게이트의 기동 검사에 맞춘 값이다
		// (applicationYaml_throttle_passesTheStartupCheck_andKeepsTheGateList).
		// call-timeout의 계산은 callTimeout_coversTheWorkersRetryAndFallback이 본다.
		assertThat(policy.policyOf(StepType.DETAIL_COLLECTION)).isEqualTo(policy(2, 305, 60, 10, 1 + 3));
		assertThat(policy.policyOf(StepType.GENRE_CLASSIFICATION)).isEqualTo(policy(2, 140, 45, 3, 1 + 3));
		assertThat(policy.policyOf(StepType.HOURS_COLLECTION)).isEqualTo(policy(2, 90, 15, 10, 1 + 3));
		assertThat(policy.policyOf(StepType.NORMALIZATION)).isEqualTo(policy(1, 30, 1, 20, 1 + 3));

		// 워커가 여러 건을 한꺼번에 가져가면 뒤 건이 앞 건을 기다리는 동안 다른 워커는 논다.
		MessagingProperties messaging = binder.bind("app.ingestion.messaging", MessagingProperties.class).get();
		assertThat(messaging.consumer().commandReadCount()).isEqualTo(1);
		assertThat(messaging.consumer().resultReadCount()).isEqualTo(10);
		// 넘겨받기까지의 시간은 가장 긴 한 건보다 길어야 한다(기동 검사와 같은 조건).
		policy.requireLongerThanLongestCall(messaging.reclaimIdle());
		// 블로킹 읽기는 Redis 명령 응답 상한(spring.data.redis.timeout)보다 짧아야 유휴 폴링마다 시간 초과가 나지 않는다.
		assertThat(messaging.consumer().block()).isLessThan(binder.bind("spring.data.redis.timeout", Duration.class).get());
		// 운영은 켠다(환경 변수가 없으면 true). 테스트는 테스트 속성이 끈다.
		assertThat(binder.bind("app.ingestion.messaging.auto-delivery", Boolean.class).get()).isTrue();
	}

	@Test
	void applicationYaml_throttle_passesTheStartupCheck_andKeepsTheGateList() throws IOException {
		Binder binder = applicationYaml(Map.of());
		ThrottleProperties throttle = binder.bind("app.ingestion.throttle", ThrottleProperties.class).get();
		IngestionPolicy policy = IngestionPolicy.from(IngestionFlow.STANDARD,
				binder.bind("app.ingestion", IngestionProperties.class).get());
		StepPolicy genre = policy.policyOf(StepType.GENRE_CLASSIFICATION);
		Duration redisTimeout = binder.bind("spring.data.redis.timeout", Duration.class).get();
		Duration reclaimIdle = binder.bind("app.ingestion.messaging.reclaim-idle", Duration.class).get();

		// 운영, 로컬, 테스트 모두 게이트를 켠다(비상 정지는 INGESTION_THROTTLE_MODE=none)
		assertThat(throttle.mode()).isEqualTo(ThrottleProperties.Mode.STREAM);
		GatePolicy gate = genreGate(throttle);
		assertThat(gate.primaryUntil()).isEqualTo(LocalTime.of(6, 0));
		// 기동 검사와 같은 조건: 한 번 기다리는 시간 < Redis 명령 대기 한도, 허가 대기 + 호출 < 응답 기한(3 × 7.5초 + 2 × 45초 = 112.5초)
		assertThat(gate.waitChunk()).isLessThan(redisTimeout);
		assertThat(gate.worstWait(genre)).isEqualTo(Duration.ofMillis(112_500)).isLessThan(genre.timeout());
		// 넘겨받은 장르 커맨드의 허가 대기 상한(reclaim-idle − call-timeout)은 한 번 기다리는 시간보다 길다
		assertThat(reclaimIdle.minus(genre.callTimeout())).isEqualTo(Duration.ofSeconds(25)).isGreaterThan(gate.waitChunk());

		// 운영에서 바꾸는 두 값은 목록 밖 키(mode)와 원소 안 자리표시자(primary-until)라 목록이 yaml 그대로 남는다
		ThrottleProperties fromEnv = applicationYaml(Map.of("INGESTION_THROTTLE_MODE", "none",
				"INGESTION_GENRE_PRIMARY_UNTIL", "07:00")).bind("app.ingestion.throttle", ThrottleProperties.class).get();
		assertThat(fromEnv.mode()).isEqualTo(ThrottleProperties.Mode.NONE);
		assertThat(genreGate(fromEnv)).isEqualTo(new GatePolicy(gate.stream(), gate.group(), gate.ratePerMinute(),
				LocalTime.of(7, 0), gate.waitChunk()));

		// 함정: 목록 원소의 키 하나를 환경 변수로 직접 주면 목록 전체가 그 원소 하나로 바뀌어 stream, group이 빈다
		ThrottleProperties broken = applicationYaml(Map.of("APP_INGESTION_THROTTLE_GATES_0_PRIMARY_UNTIL", "07:00"))
				.bind("app.ingestion.throttle", ThrottleProperties.class).get();
		assertThatThrownBy(broken::policies).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void holdOfACircuitOpenStep_isTheCircuitsOpenDuration() throws IOException {
		// 상세는 회로가 열리면 대체할 API가 없어 보류한다. 회로가 확인 상태로 바뀔 시각에 다시 지시한다
		Binder binder = applicationYaml();
		IngestionPolicy policy = IngestionPolicy.from(IngestionFlow.STANDARD,
				binder.bind("app.ingestion", IngestionProperties.class).get());
		String config = binder.bind("resilience4j.circuitbreaker.instances.detailapi.base-config", String.class).get();

		assertThat(policy.backoff().hold()).isEqualTo(Duration.ofSeconds(60)).isEqualTo(binder.bind(
				"resilience4j.circuitbreaker.configs." + config.toLowerCase() + ".wait-duration-in-open-state",
				Duration.class).get());
	}

	@Test
	void missingHold_failsAtStartup() {
		// hold 키가 빠지면 0이 되어 보류한 단계를 재지시 주기(1초)마다 다시 지시한다. 기동 때 막는다
		IngestionProperties withoutHold = new IngestionProperties(Map.of(),
				new IngestionProperties.Backoff(Duration.ofSeconds(5), Duration.ofMinutes(10), 0.2, null), null, null, null);
		EnumMap<StepType, IngestionProperties.StepConfig> steps = new EnumMap<>(StepType.class);
		for (StepType stepType : StepType.values()) {
			steps.put(stepType, new IngestionProperties.StepConfig(2, Duration.ofSeconds(91), Duration.ofSeconds(30), 4, 6));
		}
		IngestionProperties properties = new IngestionProperties(steps, withoutHold.backoff(), null, null, null);

		assertThatThrownBy(() -> IngestionPolicy.from(IngestionFlow.STANDARD, properties))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("hold");
		assertThat(new IngestionProperties(null, null, null, null, null).backoff().hold())
				.as("backoff 블록이 통째로 없으면 회로 열림 시간과 같은 기본값").isEqualTo(Duration.ofSeconds(60));
	}

	@Test
	void callTimeout_coversTheWorkersRetryAndFallback() throws IOException {
		// call-timeout은 @Retry와 fallback을 포함한 워커 호출 한 번의 진짜 상한이다: 시도마다 연결 시간 초과 + 응답 시간 초과,
		// 그 사이 대기(무작위로 최대 1.5배). 연결 시간 초과는 클라이언트 설정의 상수, 응답 시간 초과는 설정 키다
		Binder binder = applicationYaml();
		IngestionPolicy policy = IngestionPolicy.from(IngestionFlow.STANDARD,
				binder.bind("app.ingestion", IngestionProperties.class).get());
		Duration cultureAttempt = KoreaCultureInformationClientConfig.CONNECT_TIMEOUT
				.plusSeconds(binder.bind("app.public-data.culture.timeout-seconds", Long.class).get());
		// Gemini와 OpenAI SDK의 시간 초과는 연결을 포함한 호출 전체(OkHttp callTimeout)다
		Duration genreAttempt = binder.bind("app.ingestion.genre.timeout", Duration.class).get();
		Duration googleAttempt = GooglePlaceConfig.CONNECT_TIMEOUT
				.plusSeconds(binder.bind("app.exhibition.place-hours.timeout-seconds", Long.class).get());

		Duration detailWorst = retried(binder, "detailApi", cultureAttempt);
		// 장르는 429나 회로 거절이면 OpenAI를 한 번 더 부른다
		Duration genreWorst = retried(binder, "genreAi", genreAttempt).plus(genreAttempt);

		assertThat(detailWorst).isEqualTo(Duration.ofMillis(3 * 18_000 + 1_500 + 3_000));
		assertThat(genreWorst).isEqualTo(Duration.ofMillis(3 * 10_000 + 1_500 + 3_000 + 10_000));
		assertThat(policy.policyOf(StepType.DETAIL_COLLECTION).callTimeout()).isGreaterThanOrEqualTo(detailWorst);
		assertThat(policy.policyOf(StepType.GENRE_CLASSIFICATION).callTimeout()).isGreaterThanOrEqualTo(genreWorst);
		assertThat(policy.policyOf(StepType.HOURS_COLLECTION).callTimeout()).as("재시도 없음")
				.isGreaterThanOrEqualTo(googleAttempt);
	}

	/** Retry 인스턴스 설정으로 본 최악 시간: 시도 수 × 시도 한 번의 상한 + 대기의 합(지수 증가, 무작위면 최대 1 + factor배). */
	private static Duration retried(Binder binder, String instance, Duration perAttempt) {
		// Binder는 이름을 소문자 표준형으로 받는다(detailApi → detailapi)
		String config = "resilience4j.retry.configs." + binder.bind("resilience4j.retry.instances."
				+ instance.toLowerCase() + ".base-config", String.class).get().toLowerCase() + ".";
		int attempts = binder.bind(config + "max-attempts", Integer.class).get();
		Duration wait = binder.bind(config + "wait-duration", Duration.class).get();
		double multiplier = binder.bind(config + "exponential-backoff-multiplier", Double.class).orElse(1.0);
		boolean randomized = binder.bind(config + "enable-randomized-wait", Boolean.class).orElse(false);
		// Resilience4j의 randomized-wait-factor 기본값은 0.5다
		double factor = randomized ? 1 + binder.bind(config + "randomized-wait-factor", Double.class).orElse(0.5) : 1;
		Duration worst = perAttempt.multipliedBy(attempts);
		for (int retry = 0; retry < attempts - 1; retry++) {
			worst = worst.plusMillis(Math.round(wait.toMillis() * Math.pow(multiplier, retry) * factor));
		}
		return worst;
	}

	private static Binder applicationYaml() throws IOException {
		StandardEnvironment environment = new StandardEnvironment();
		new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))
				.forEach(environment.getPropertySources()::addLast);
		return Binder.get(environment);
	}

	/** 환경 변수를 이 값들로만 둔 application.yaml(기계의 실제 환경 변수는 보지 않는다). */
	private static Binder applicationYaml(Map<String, Object> env) throws IOException {
		StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
				new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
		new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))
				.forEach(environment.getPropertySources()::addLast);
		return Binder.get(environment);
	}

	private static GatePolicy genreGate(ThrottleProperties throttle) {
		assertThat(throttle.policies()).hasSize(1);
		GatePolicy gate = throttle.policies().getFirst();
		assertThat(gate.stream().key()).isEqualTo("collect.cmd.genre");
		assertThat(gate.group().key()).isEqualTo("workers");
		assertThat(gate.ratePerMinute()).isEqualTo(8);
		assertThat(gate.waitChunk()).isEqualTo(Duration.ofMillis(1500));
		return gate;
	}

	private static IngestionPolicy ingestionPolicy(Map<StepType, StepPolicy> policies) {
		return new IngestionPolicy(IngestionFlow.STANDARD, policies,
				new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(1), 0.0, Duration.ofSeconds(60)));
	}

	private static Map<StepType, StepPolicy> all(StepPolicy policy) {
		Map<StepType, StepPolicy> policies = new EnumMap<>(StepType.class);
		for (StepType stepType : StepType.values()) {
			policies.put(stepType, policy);
		}
		return policies;
	}

	private static StepPolicy policy(int workers, int timeoutSeconds, int callTimeoutSeconds, int maxInFlight) {
		return policy(workers, timeoutSeconds, callTimeoutSeconds, maxInFlight, 3);
	}

	private static StepPolicy policy(int workers, int timeoutSeconds, int callTimeoutSeconds, int maxInFlight,
			int maxAttempts) {
		return new StepPolicy(workers, Duration.ofSeconds(timeoutSeconds), Duration.ofSeconds(callTimeoutSeconds),
				maxAttempts, maxInFlight);
	}
}
