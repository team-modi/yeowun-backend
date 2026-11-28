package modi.backend.ingestion.infra.external;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.Supplier;

import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ApiCallSource;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiCallLog;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreClassifier;
import modi.backend.domain.exhibition.genre.GenreResult;

/**
 * 새 수집 경로의 장르 분류(Gemini, 호출 제한이면 OpenAI). 사용자 전시가 쓰는 v1 폴백 체인({@code FailoverGenreClassifier})과
 * 규칙이 달라 따로 둔다: v1은 어떤 실패든 OpenAI로 넘기지만, 여기서는 호출 제한(429)일 때만 넘긴다. 그 밖의 Gemini 실패는
 * 넘기지 않고 실패로 보고해 오케스트레이터가 다시 지시한다. OpenAI의 실패는 보통 분류대로 보고한다.
 *
 * <p>두 클라이언트는 이 경로 전용 연결(응답 시간 초과 app.ingestion.genre.timeout)로 만든 인스턴스다. 호출마다 감사 한 행을
 * 남긴다(GEMINI, OPENAI). 실패는 {@link ExternalApiErrors}가 수집의 말로 바꾼다.
 */
public class GuardedGenreClassifier implements GenreClassifier {

	private final GenreClassifier gemini;
	private final GenreClassifier openAi;
	private final String geminiModel;
	private final String openAiModel;
	private final ExternalApiCallLogRecorder callLogRecorder;
	private final Clock clock;

	public GuardedGenreClassifier(GenreClassifier gemini, String geminiModel, GenreClassifier openAi, String openAiModel,
			ExternalApiCallLogRecorder callLogRecorder, Clock clock) {
		this.gemini = gemini;
		this.geminiModel = geminiModel;
		this.openAi = openAi;
		this.openAiModel = openAiModel;
		this.callLogRecorder = callLogRecorder;
		this.clock = clock;
	}

	@Override
	public GenreResult classify(GenreClassificationRequest request) {
		try {
			return audited(ExternalApi.GEMINI, geminiModel, request, () -> gemini.classify(request));
		} catch (RuntimeException failure) {
			if (ExternalApiErrors.classify(failure) != ExternalApiErrors.Failure.RATE_LIMITED) {
				throw ExternalApiErrors.toException("genre", failure);
			}
		}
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
