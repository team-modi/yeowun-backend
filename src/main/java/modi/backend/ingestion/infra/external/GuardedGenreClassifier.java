package modi.backend.ingestion.infra.external;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.Supplier;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ApiCallSource;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiCallLog;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreClassifier;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.domain.external.IngestionGenreClassifier;
import modi.backend.ingestion.domain.throttle.Lane;

/**
 * 새 수집 경로의 장르 분류(Gemini, 호출 제한이나 회로 거절이면 OpenAI, 글 12번). 사용자 전시가 쓰는 v1 폴백 체인
 * ({@code FailoverGenreClassifier})과 규칙이 달라 따로 둔다: v1은 어떤 실패든 OpenAI로 넘긴다.
 *
 * <ul>
 *   <li>Gemini는 짧은 재시도와 Breaker A(호출 제한, genreAiRateLimit), Breaker B(서버 장애, genreAi)를 거친다. A가 바깥이라
 *       호출 제한에 걸린 동안은 B까지 가지 않는다</li>
 *   <li>Gemini가 429를 주거나 회로(A 또는 B)가 거절하면 OpenAI로 분류한다</li>
 *   <li>그 밖의 Gemini 실패(재시도를 다 쓴 5xx, 시간 초과, 4xx)는 넘기지 않고 실패로 보고해 오케스트레이터가 다시 지시한다</li>
 *   <li>OpenAI에는 재시도와 회로를 걸지 않고, 실패는 보통 분류대로 보고한다</li>
 *   <li>허가 게이트가 OVERFLOW로 보낸 실행(마감이 지나 허가 없이 온 것)은 Gemini를 부르지 않고 OpenAI로 바로 분류한다</li>
 * </ul>
 *
 * <p>두 클라이언트는 이 경로 전용 연결(응답 시간 초과 app.ingestion.genre.timeout)로 만든 인스턴스다. 호출마다 감사 한 행을
 * 남긴다(GEMINI, OPENAI). 실패는 {@link ExternalApiErrors}가 수집의 말로 바꾼다.
 */
public class GuardedGenreClassifier implements IngestionGenreClassifier {

	private final GenreClassifier gemini;
	private final GenreClassifier openAi;
	private final String geminiModel;
	private final String openAiModel;
	private final ExternalApiCallLogRecorder callLogRecorder;
	private final Clock clock;
	private final ExternalApiGuard geminiGuard;

	public GuardedGenreClassifier(GenreClassifier gemini, String geminiModel, GenreClassifier openAi, String openAiModel,
			ExternalApiCallLogRecorder callLogRecorder, Clock clock, RetryRegistry retries,
			CircuitBreakerRegistry breakers) {
		this(gemini, geminiModel, openAi, openAiModel, callLogRecorder, clock, ExternalApiGuard.withFallback(
				retries.retry(ExternalApiGuard.GENRE_AI), breakers.circuitBreaker(ExternalApiGuard.GENRE_AI_RATE_LIMIT),
				breakers.circuitBreaker(ExternalApiGuard.GENRE_AI)));
	}

	GuardedGenreClassifier(GenreClassifier gemini, String geminiModel, GenreClassifier openAi, String openAiModel,
			ExternalApiCallLogRecorder callLogRecorder, Clock clock, ExternalApiGuard geminiGuard) {
		this.gemini = gemini;
		this.geminiModel = geminiModel;
		this.openAi = openAi;
		this.openAiModel = openAiModel;
		this.callLogRecorder = callLogRecorder;
		this.clock = clock;
		this.geminiGuard = geminiGuard;
	}

	@Override
	public GenreResult classify(GenreClassificationRequest request) {
		try {
			return geminiGuard.call(() -> audited(ExternalApi.GEMINI, geminiModel, request, () -> gemini.classify(request)));
		} catch (RuntimeException failure) {
			if (!ExternalApiErrors.needsFallback(failure)) {
				throw ExternalApiErrors.toException("genre", failure);
			}
		}
		return openAi(request);
	}

	/** 마감이 지나 허가 없이 온 실행(OVERFLOW)은 Gemini와 그 보호(재시도, 회로)를 건너뛰고 OpenAI로 바로 분류한다. */
	@Override
	public GenreResult classify(GenreClassificationRequest request, Lane lane) {
		return lane == Lane.OVERFLOW ? openAi(request) : classify(request);
	}

	private GenreResult openAi(GenreClassificationRequest request) {
		return ExternalApiErrors.translate("openai",
				() -> audited(ExternalApi.OPENAI, openAiModel, request, () -> openAi.classify(request)));
	}

	private GenreResult audited(ExternalApi api, String requestedModel, GenreClassificationRequest request,
			Supplier<GenreResult> call) {
		LocalDateTime calledAt = LocalDateTime.now(clock);
		try {
			GenreResult result = call.get();
			record(api, result.model() == null ? requestedModel : result.model(), ExternalApiOutcome.SUCCESS, calledAt);
			return result;
		} catch (RuntimeException failure) {
			record(api, requestedModel, ExternalApiOutcome.FAILED, calledAt);
			throw failure;
		}
	}

	private void record(ExternalApi api, String model, ExternalApiOutcome outcome, LocalDateTime calledAt) {
		callLogRecorder.record(ExternalApiCallLog.ai(ApiCallSource.INGESTION, api, model, null, outcome, calledAt));
	}
}
