package modi.backend.ingestion.infra.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.time.Clock;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.observation.ObservationRegistry;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.audit.ExternalApi;
import modi.backend.domain.audit.ExternalApiOutcome;
import modi.backend.domain.exhibition.genre.GenreClassification;
import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreInstruction;
import modi.backend.domain.exhibition.genre.GenreKeyword;
import modi.backend.domain.exhibition.genre.GenreProvider;
import modi.backend.domain.exhibition.genre.GenreResult;
import modi.backend.ingestion.config.AiModelConfig;
import modi.backend.ingestion.config.KoreaCultureInformationClientConfig;
import modi.backend.ingestion.domain.data.CultureDetailPayload;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.throttle.Lane;
import modi.backend.ingestion.infra.ai.GeminiClient;
import modi.backend.ingestion.infra.ai.OpenAiClient;
import modi.backend.ingestion.infra.culture.CultureApiErrorHandler;
import modi.backend.ingestion.infra.culture.CultureExhibitionClient;
import modi.backend.ingestion.properties.GeminiProperties;
import modi.backend.ingestion.properties.GenreOpenAiProperties;
import modi.backend.ingestion.properties.PublicDataProperties;
import modi.backend.support.time.AppTime;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;

/**
 * 새 경로의 외부 API 어댑터가 실제 HTTP 실패를 수집의 말(다시 하면 나을 수 있는지)로 바꾸는지 본다. 여운의 클라이언트(문화정보원,
 * Gemini, OpenAI)를 운영과 같은 조립으로 목 서버에 붙인다.
 *
 * <ul>
 *   <li>문화정보원은 실패를 HTTP 200과 본문 결과코드로도 준다. 결과코드 판별(CultureApiErrorHandler)을 먼저 거쳐, 요청제한횟수
 *       초과(22)와 제공기관 오류는 다시 하면 나을 수 있는 실패, 키와 요청 오류는 다시 해도 같은 실패로 나눈다</li>
 *   <li>장르는 Gemini가 호출 제한(429)일 때만 OpenAI로 넘긴다. 그 밖의 Gemini 실패는 넘기지 않고 보고한다</li>
 * </ul>
 */
class HttpExternalApiTest {

	private static final GenreClassificationRequest GENRE_REQUEST = new GenreClassificationRequest(
			GenreInstruction.STANDARD, GenreKeyword.all(),
			new GenreClassification("모네에서 세잔까지", "PAINTING", "인상주의 특별전", "예술의전당", null, "전시").toPromptText());

	/** 분류만 보려고 보호(재시도, 회로) 없이 부른다. 재시도와 회로는 ExternalApiGuardTest가 설정 파일의 값으로 본다. */
	private static final ExternalApiGuard UNGUARDED = ExternalApiGuard.of(
			Retry.of("once", RetryConfig.custom().maxAttempts(1).build()));
	private static final ExternalApiGuard UNGUARDED_WITH_FALLBACK = ExternalApiGuard.withFallback(
			Retry.of("once", RetryConfig.custom().maxAttempts(1).build()));

	private MockWebServer culture;
	private MockWebServer gemini;
	private MockWebServer openAi;
	private ExternalApiCallLogRecorder recorder;
	private CultureDetailAdapter detail;
	private GuardedGenreClassifier genre;

	@BeforeEach
	void setUp() throws IOException {
		culture = new MockWebServer();
		gemini = new MockWebServer();
		openAi = new MockWebServer();
		culture.start();
		gemini.start();
		openAi.start();
		recorder = mock(ExternalApiCallLogRecorder.class);
		Clock clock = AppTime.clock();

		PublicDataProperties cultureProperties = new PublicDataProperties(culture.url("/").toString(), "test-key", 1L);
		CultureExhibitionClient cultureClient = new CultureExhibitionClient(
				new KoreaCultureInformationClientConfig().koreaCultureInformationClient(cultureProperties),
				new CultureApiErrorHandler(), cultureProperties);
		detail = new CultureDetailAdapter(cultureClient, recorder, clock, UNGUARDED);

		GeminiProperties geminiProperties = new GeminiProperties(gemini.url("/").toString(), "key", "gemini-2.5-flash", 2L);
		GenreOpenAiProperties openAiProperties = new GenreOpenAiProperties(openAi.url("/v1").toString(), "key",
				"gpt-5.4-nano", 2L);
		AiModelConfig connections = new AiModelConfig();
		genre = new GuardedGenreClassifier(
				new GeminiClient(connections.genreGeminiChatModel(geminiProperties, ObservationRegistry.NOOP),
						geminiProperties), "gemini-2.5-flash",
				new OpenAiClient(connections.genreOpenAiChatModel(openAiProperties, ObservationRegistry.NOOP),
						openAiProperties), "gpt-5.4-nano", recorder, clock, UNGUARDED_WITH_FALLBACK);
	}

	@AfterEach
	void tearDown() throws IOException {
		culture.shutdown();
		gemini.shutdown();
		openAi.shutdown();
	}

	@Test
	void detail_returnsVendorPayload_andAuditsTheCall() {
		culture.enqueue(xml(detailXml("00", true)));

		CultureDetailPayload payload = detail.fetch("319005");

		assertThat(payload.placeAddr()).isEqualTo("부산광역시 사하구 낙동남로 1191");
		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.CULTURE_DETAIL
				&& log.getOutcome() == ExternalApiOutcome.SUCCESS));
	}

	@Test
	void vendorQuotaExceeded_withHttp200_isRetryable() {
		culture.enqueue(xml(detailXml("22", false)));

		assertThat(failure(() -> detail.fetch("319005"))).satisfies(failure -> {
			assertThat(failure.retryable()).isTrue();
			assertThat(failure.getMessage()).contains("429");
		});
	}

	@Test
	void vendorProviderError_withHttp200_isRetryable() {
		culture.enqueue(xml(detailXml("01", false)));

		assertThat(failure(() -> detail.fetch("319005")).retryable()).isTrue();
	}

	@Test
	void vendorKeyAndRequestErrors_withHttp200_arePermanent() {
		for (String code : new String[] {"30", "31", "10", "20"}) {
			culture.enqueue(xml(detailXml(code, false)));

			assertThat(failure(() -> detail.fetch("319005")).retryable()).as(code).isFalse();
		}
	}

	@Test
	void detailWithoutItem_isPermanent() {
		// 결과코드는 정상인데 항목이 없다: 목록 이후 원천에서 사라진 전시라 다시 불러도 같다.
		culture.enqueue(xml("<response><header><resultCode>00</resultCode></header><body><items/></body></response>"));

		assertThat(failure(() -> detail.fetch("319005")).retryable()).isFalse();
	}

	@Test
	void serverErrorAndReadTimeout_areRetryable() {
		culture.enqueue(new MockResponse().setResponseCode(503));
		assertThat(failure(() -> detail.fetch("319005")).retryable()).isTrue();

		culture.enqueue(xml(detailXml("00", true)).setBodyDelay(3, TimeUnit.SECONDS));
		assertThat(failure(() -> detail.fetch("319005")).retryable()).as("응답 시간 초과(1초)").isTrue();

		verify(recorder, times(2)).record(argThat(log -> log.getOutcome() == ExternalApiOutcome.FAILED));
	}

	@Test
	void connectionDroppedMidBody_isRetryable() {
		culture.enqueue(xml(detailXml("00", true)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));

		assertThat(failure(() -> detail.fetch("319005")).retryable()).isTrue();
	}

	@Test
	void clientErrorAndChangedFormat_arePermanent() {
		culture.enqueue(new MockResponse().setResponseCode(404));
		assertThat(failure(() -> detail.fetch("319005")).retryable()).isFalse();

		culture.enqueue(xml("<response><header><resultCode>00</resultCode></header><body><items><item><seq>1"));
		assertThat(failure(() -> detail.fetch("319005")).retryable()).as("읽을 수 없는 본문").isFalse();
	}

	@Test
	void gatewayErrorInAnotherFormat_isRetryable() {
		// data.go.kr 게이트웨이는 한도 초과와 키 오류를 다른 XML로 준다. 결과코드를 읽지 못해 둘을 가를 수 없으니 한도 초과가 첫 실패에
		// DLQ로 가지 않게 재시도 쪽으로 둔다(키 오류면 시도 상한 뒤 DLQ).
		culture.enqueue(xml("<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg>"
				+ "<returnAuthMsg>LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR</returnAuthMsg>"
				+ "<returnReasonCode>22</returnReasonCode></cmmMsgHeader></OpenAPI_ServiceResponse>"));

		assertThat(failure(() -> detail.fetch("319005")).retryable()).isTrue();
	}

	@Test
	void genre_usesGemini_whenItAnswers() {
		gemini.enqueue(geminiAnswer("사진"));

		GenreResult result = genre.classify(GENRE_REQUEST);

		assertThat(result.genreKeyword()).isEqualTo("사진");
		assertThat(result.provider()).isEqualTo(GenreProvider.GEMINI);
		assertThat(openAi.getRequestCount()).isZero();
		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.GEMINI
				&& log.getOutcome() == ExternalApiOutcome.SUCCESS));
	}

	@Test
	void geminiRateLimited_fallsBackToOpenAi() {
		gemini.enqueue(new MockResponse().setResponseCode(429).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"code\":429,\"message\":\"quota\",\"status\":\"RESOURCE_EXHAUSTED\"}}"));
		openAi.enqueue(openAiAnswer("회화·드로잉"));

		GenreResult result = genre.classify(GENRE_REQUEST);

		assertThat(result.provider()).isEqualTo(GenreProvider.OPENAI);
		assertThat(result.genreKeyword()).isEqualTo("회화·드로잉");
		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.GEMINI
				&& log.getOutcome() == ExternalApiOutcome.FAILED));
		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.OPENAI
				&& log.getOutcome() == ExternalApiOutcome.SUCCESS));
	}

	@Test
	void overflowLane_callsOpenAiOnly_andAuditsIt() {
		// 마감이 지나 허가 없이 온 실행은 Gemini를 부르지 않고 OpenAI로 바로 분류한다
		openAi.enqueue(openAiAnswer("사진"));

		GenreResult result = genre.classify(GENRE_REQUEST, Lane.OVERFLOW);

		assertThat(result.provider()).isEqualTo(GenreProvider.OPENAI);
		assertThat(result.genreKeyword()).isEqualTo("사진");
		assertThat(gemini.getRequestCount()).isZero();
		verify(recorder).record(argThat(log -> log.getApi() == ExternalApi.OPENAI
				&& log.getOutcome() == ExternalApiOutcome.SUCCESS));
		verify(recorder, times(1)).record(any());
	}

	@Test
	void geminiServerError_isRetryable_withoutOpenAi() {
		gemini.enqueue(new MockResponse().setResponseCode(503).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"code\":503,\"message\":\"overloaded\",\"status\":\"UNAVAILABLE\"}}"));

		assertThat(failure(() -> genre.classify(GENRE_REQUEST)).retryable()).isTrue();
		assertThat(openAi.getRequestCount()).isZero();
	}

	@Test
	void geminiBadRequest_isPermanent() {
		gemini.enqueue(new MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"code\":400,\"message\":\"bad\",\"status\":\"INVALID_ARGUMENT\"}}"));

		assertThat(failure(() -> genre.classify(GENRE_REQUEST)).retryable()).isFalse();
		assertThat(openAi.getRequestCount()).isZero();
	}

	@Test
	void geminiAnswerOutsideTheAllowedSet_isRetryable() {
		// AI 답의 내용이 틀린 것이지 응답 형식이 바뀐 것이 아니다.
		gemini.enqueue(geminiAnswer("K-POP 콘서트"));

		assertThat(failure(() -> genre.classify(GENRE_REQUEST)).retryable()).isTrue();
	}

	@Test
	void openAiFailureAfterFallback_isReportedByItsOwnKind() {
		gemini.enqueue(new MockResponse().setResponseCode(429).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"code\":429,\"message\":\"quota\",\"status\":\"RESOURCE_EXHAUSTED\"}}"));
		openAi.enqueue(new MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"message\":\"bad key\",\"type\":\"invalid_request_error\"}}"));

		assertThat(failure(() -> genre.classify(GENRE_REQUEST))).satisfies(failure -> {
			assertThat(failure.retryable()).isFalse();
			assertThat(failure.getMessage()).startsWith("openai");
		});
	}

	private static ExternalApiException failure(Runnable call) {
		try {
			call.run();
		} catch (ExternalApiException failure) {
			return failure;
		}
		throw new AssertionError("ExternalApiException expected");
	}

	private static MockResponse xml(String body) {
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/xml;charset=UTF-8")
				.setBody(body);
	}

	private static String detailXml(String resultCode, boolean withItem) {
		String item = withItem
				? "<items><item><seq>319005</seq><title>패트릭 블랑</title><price>무료</price>"
						+ "<contents1>설명입니다.</contents1><placeAddr>부산광역시 사하구 낙동남로 1191</placeAddr></item></items>"
				: "";
		return "<response><header><resultCode>" + resultCode + "</resultCode><resultMsg>m</resultMsg></header>"
				+ "<body>" + item + "</body></response>";
	}

	private static MockResponse geminiAnswer(String genreText) {
		String json = """
				{"candidates": [{"content": {"role": "model", "parts": [{"text": "%s"}]}, "finishReason": "STOP",
				 "index": 0}], "modelVersion": "gemini-2.5-flash"}
				""".formatted(genreText);
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(json);
	}

	private static MockResponse openAiAnswer(String genreText) {
		String json = """
				{"id": "chatcmpl-test", "object": "chat.completion", "created": 1770000000, "model": "gpt-5.4-nano",
				 "choices": [{"index": 0, "message": {"role": "assistant", "content": "{\\"genre\\":\\"%s\\"}"},
				 "finish_reason": "stop"}], "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}
				""".formatted(genreText);
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(json);
	}
}
