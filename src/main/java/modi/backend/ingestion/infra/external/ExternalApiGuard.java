package modi.backend.ingestion.infra.external;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;

/**
 * 워커의 외부 API 호출 하나를 Retry와 회로로 감싼다(글 11, 12번). 설정 값은 application.yaml의 resilience4j 인스턴스에 있다.
 *
 * <ul>
 *   <li>Retry가 바깥, 회로가 안쪽이라 재시도 한 번 한 번이 회로에 집계된다. 회로가 여럿이면 앞의 것이 바깥이다</li>
 *   <li>회로가 거절하면(CallNotPermittedException) Retry는 다시 부르지 않는다</li>
 *   <li>fallback이 없는 호출({@link #of}): 이번 호출에서 외부 API까지 간 실패가 있은 뒤에 거절되면 그 실패를 내보낸다. 확인
 *       호출(HALF_OPEN)이나 앞 시도의 실패는 보통 실패라 시도 횟수를 쓴다. 거절만 내보내는 것은 한 번도 외부 API에 닿지 못한 호출이다</li>
 *   <li>fallback이 있는 호출({@link #withFallback}): 거절되면 언제나 거절을 내보낸다. 회로가 열린 순간부터 fallback을 부른다</li>
 * </ul>
 * 인스턴스 설정(재시도 수, 대기, 회로 값)은 application.yaml의 resilience4j.retry, resilience4j.circuitbreaker에 있다.
 */
final class ExternalApiGuard {

	/** 상세 API의 Retry와 Breaker B. */
	static final String DETAIL_API = "detailApi";
	/** 장르 AI(Gemini)의 Retry와 Breaker B(서버 장애). 글의 이름이다. */
	static final String GENRE_AI = "genreAi";
	/** 장르 AI(Gemini)의 Breaker A(호출 제한). */
	static final String GENRE_AI_RATE_LIMIT = "genreAiRateLimit";

	private final Retry retry;
	private final List<CircuitBreaker> breakers;
	private final boolean hasFallback;

	private ExternalApiGuard(Retry retry, List<CircuitBreaker> breakers, boolean hasFallback) {
		this.retry = retry;
		this.breakers = breakers;
		this.hasFallback = hasFallback;
	}

	/** fallback이 없는 호출. */
	static ExternalApiGuard of(Retry retry, CircuitBreaker... breakers) {
		return new ExternalApiGuard(retry, List.of(breakers), false);
	}

	/** 거절되면 호출한 쪽이 fallback을 부르는 호출. */
	static ExternalApiGuard withFallback(Retry retry, CircuitBreaker... breakers) {
		return new ExternalApiGuard(retry, List.of(breakers), true);
	}

	<T> T call(Supplier<T> call) {
		AtomicReference<RuntimeException> reached = new AtomicReference<>();
		Supplier<T> attempt = () -> {
			try {
				return call.get();
			} catch (RuntimeException failure) {
				reached.set(failure);
				throw failure;
			}
		};
		for (int i = breakers.size() - 1; i >= 0; i--) {
			attempt = CircuitBreaker.decorateSupplier(breakers.get(i), attempt);
		}
		try {
			return Retry.decorateSupplier(retry, attempt).get();
		} catch (CallNotPermittedException rejected) {
			RuntimeException earlier = reached.get();
			throw hasFallback || earlier == null ? rejected : earlier;
		}
	}
}
