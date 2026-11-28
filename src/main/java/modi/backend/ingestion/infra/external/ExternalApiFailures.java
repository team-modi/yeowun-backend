package modi.backend.ingestion.infra.external;

import java.util.function.Predicate;

/**
 * Resilience4j 설정(application.yaml)이 이름으로 만드는 실패 판정. 판정은 {@link ExternalApiErrors#classify} 하나에서 한다.
 * Resilience4j가 리플렉션으로 만들어서 공개 클래스와 인자 없는 생성자여야 한다.
 */
public final class ExternalApiFailures {

	private ExternalApiFailures() {
	}

	/** 서버 장애(연결 실패, 타임아웃, 5xx, 본문 읽기 중 통신 오류): @Retry가 다시 부르고 Breaker B가 실패로 센다. */
	public static final class ServerFailure implements Predicate<Throwable> {

		@Override
		public boolean test(Throwable failure) {
			return ExternalApiErrors.classify(failure) == ExternalApiErrors.Failure.SERVER;
		}
	}

	/** 서버 장애가 아닌 실패(호출 제한, 일시 실패, 그 밖의 4xx, 해석 실패, 회로 거절): Breaker B가 세지 않는다. */
	public static final class NotServerFailure implements Predicate<Throwable> {

		@Override
		public boolean test(Throwable failure) {
			return ExternalApiErrors.classify(failure) != ExternalApiErrors.Failure.SERVER;
		}
	}

	/** 호출 제한(429): Breaker A가 실패로 센다. 한 번만 받아도 연다. */
	public static final class RateLimited implements Predicate<Throwable> {

		@Override
		public boolean test(Throwable failure) {
			return ExternalApiErrors.classify(failure) == ExternalApiErrors.Failure.RATE_LIMITED;
		}
	}

	/** 호출 제한이 아닌 실패: Breaker A가 세지 않는다(서버 장애는 Breaker B가 센다). */
	public static final class NotRateLimited implements Predicate<Throwable> {

		@Override
		public boolean test(Throwable failure) {
			return ExternalApiErrors.classify(failure) != ExternalApiErrors.Failure.RATE_LIMITED;
		}
	}
}
