package modi.backend.ingestion.infra.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.ARRAY;

import java.util.LongSummaryStatistics;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.resilience4j.core.functions.Either;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.springboot.retry.autoconfigure.RetryAutoConfiguration;

/**
 * 워커 Retry(detailApi, genreAi)의 값 전체를 Resilience4j가 application.yaml로 만든 레지스트리에서 본다(글 11번).
 * Resilience4j 2.4.0의 Retry는 이름 있는 설정(workerCall)을 base-config로 줘도 그 밑에 configs.default를 깔아 물려받는다.
 * 여운에는 configs.default를 두지 않는다. 누가 default를 더하면 워커 재시도에 소리 없이 섞이므로 여기서 깨지게 한다.
 * ExternalApiGuardTest는 재시도 대기를 10ms로 줄여 쓰므로 대기 값은 여기서 본다.
 */
class WorkerRetryConfigTest {

	private static final int SAMPLES = 1_000;

	private final ApplicationContextRunner context = new ApplicationContextRunner()
			.withInitializer(new ConfigDataApplicationContextInitializer())
			.withConfiguration(AutoConfigurations.of(RetryAutoConfiguration.class));

	@Test
	void workerRetries_followTheArticle_andInheritNothing() {
		context.run(app -> {
			RetryRegistry retries = app.getBean(RetryRegistry.class);
			for (String name : new String[] {ExternalApiGuard.DETAIL_API, ExternalApiGuard.GENRE_AI}) {
				RetryConfig config = retries.retry(name).getRetryConfig();

				// 처음 1번과 재시도 2번, 다 쓰면 마지막 실패를 그대로 던진다
				assertThat(config.getMaxAttempts()).as(name).isEqualTo(3);
				assertThat(config.isFailAfterMaxAttempts()).as(name).isFalse();
				assertThat(config.isWritableStackTraceEnabled()).as(name).isTrue();
				// 재시도 판정은 ServerFailure 하나이고 retry-exceptions, ignore-exceptions는 없다
				assertThat(config).as(name).extracting("retryOnExceptionPredicate")
						.isInstanceOf(ExternalApiFailures.ServerFailure.class);
				assertThat(config).as(name).extracting("retryExceptions").asInstanceOf(ARRAY).isEmpty();
				assertThat(config).as(name).extracting("ignoreExceptions").asInstanceOf(ARRAY).isEmpty();
				// 결과 값으로는 다시 부르지 않는다
				assertThat(config.<Object>getResultPredicate()).as(name).isNull();
				assertThat(config.<Object>getConsumeResultBeforeRetryAttempt()).as(name).isNull();

				// 대기는 1초부터 두 배, 무작위 ±50%: 첫 대기 0.5~1.5초, 둘째 대기 1~3초
				assertSpread(waits(config, 1), 500, 1_500, name + " 첫 대기");
				assertSpread(waits(config, 2), 1_000, 3_000, name + " 둘째 대기");
			}
		});
	}

	private static LongSummaryStatistics waits(RetryConfig config, int attempt) {
		Either<Throwable, Object> failed = Either.left(new IllegalStateException("503"));
		return IntStream.range(0, SAMPLES)
				.mapToLong(i -> config.getIntervalBiFunction().apply(attempt, failed))
				.summaryStatistics();
	}

	/** 범위 안에만 있고 양 끝 10% 근처까지 퍼진다(무작위 폭이 ±50%보다 좁거나 넓으면 깨진다). */
	private static void assertSpread(LongSummaryStatistics waits, long min, long max, String what) {
		long tenth = (max - min) / 10;
		assertThat(waits.getMin()).as(what).isBetween(min, min + tenth);
		assertThat(waits.getMax()).as(what).isBetween(max - tenth, max);
	}
}
