package modi.backend.ingestion.domain.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import modi.backend.ingestion.domain.step.StepType;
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
		// 시도 상한은 모든 단계가 처음 1번과 재시도 3번이다. 한 건의 최악은 호출마다 연결과 응답 시간 초과를 더한 값이다:
		// 상세는 문화정보원 연결 3초 + 응답 15초, 장르는 Gemini 10초 + OpenAI 10초(SDK 시간 초과가 호출 전체), 영업시간은 구글 3초 + 10초.
		assertThat(policy.policyOf(StepType.DETAIL_COLLECTION)).isEqualTo(policy(2, 95, 18, 10, 1 + 3));
		assertThat(policy.policyOf(StepType.GENRE_CLASSIFICATION)).isEqualTo(policy(2, 90, 20, 6, 1 + 3));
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
		// 이 커밋에서는 아직 운영에서 끈다(환경 변수가 없으면 false).
		assertThat(binder.bind("app.ingestion.messaging.auto-delivery", Boolean.class).get()).isFalse();
	}

	private static Binder applicationYaml() throws IOException {
		StandardEnvironment environment = new StandardEnvironment();
		new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))
				.forEach(environment.getPropertySources()::addLast);
		return Binder.get(environment);
	}

	private static IngestionPolicy ingestionPolicy(Map<StepType, StepPolicy> policies) {
		return new IngestionPolicy(IngestionFlow.STANDARD, policies,
				new RetryBackoff(Duration.ofSeconds(5), Duration.ofMinutes(1), 0.0));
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
