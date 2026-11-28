package modi.backend.ingestion.infra.external;

import static modi.backend.ingestion.support.IngestionFixtures.listed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalBiFunction;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.observation.ObservationRegistry;
import modi.backend.application.audit.ExternalApiCallLogRecorder;
import modi.backend.domain.exhibition.catalog.ExhibitionErrorCode;
import modi.backend.domain.exhibition.genre.GenreClassification;
import modi.backend.domain.exhibition.genre.GenreClassificationRequest;
import modi.backend.domain.exhibition.genre.GenreInstruction;
import modi.backend.domain.exhibition.genre.GenreKeyword;
import modi.backend.domain.exhibition.genre.GenreProvider;
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.config.AiModelConfig;
import modi.backend.ingestion.config.KoreaCultureInformationClientConfig;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.infra.ai.GeminiClient;
import modi.backend.ingestion.infra.ai.OpenAiClient;
import modi.backend.ingestion.infra.culture.CultureApiErrorHandler;
import modi.backend.ingestion.infra.culture.CultureExhibitionClient;
import modi.backend.ingestion.infra.culture.CultureVendorException;
import modi.backend.ingestion.properties.GeminiProperties;
import modi.backend.ingestion.properties.GenreOpenAiProperties;
import modi.backend.ingestion.properties.PublicDataProperties;
import modi.backend.ingestion.support.IngestionDriver;
import modi.backend.ingestion.support.IngestionFixtures;
import modi.backend.ingestion.support.IngestionIntegrationTest;
import modi.backend.support.error.CoreException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

/**
 * 워커의 외부 API 호출 보호(글 11, 12번)를 설정 파일의 값 그대로 본다. 회로는 레지스트리의 인스턴스(application.yaml)를 쓰고,
 * 재시도는 같은 설정에서 대기만 10ms로 줄인다(간격의 모양과 대기 값은 WorkerRetryConfigTest가 본다). 외부 API는 목 서버를 여운의
 * 클라이언트로 부른다(문화정보원은 응답 시간 초과 1초, AI는 2초).
 */
class ExternalApiGuardTest extends IngestionIntegrationTest {

	private static final GenreClassificationRequest GENRE_REQUEST = new GenreClassificationRequest(
			GenreInstruction.STANDARD, GenreKeyword.all(),
			new GenreClassification("모네에서 세잔까지", "PAINTING", "인상주의 특별전", "예술의전당", null, "전시").toPromptText());

	@Autowired
	CircuitBreakerRegistry breakers;

	@Autowired
	RetryRegistry retries;

	@Autowired
	CollectFacade collect;

	@Autowired
	IngestionDriver driver;

	private MockWebServer culture;
	private MockWebServer gemini;
	private MockWebServer openAi;
	private CultureDetailAdapter detail;
	private GuardedGenreClassifier genre;

	@BeforeEach
	void startVendorsAndResetCircuits() throws IOException {
		breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
		culture = new MockWebServer();
		gemini = new MockWebServer();
		openAi = new MockWebServer();
		culture.start();
		gemini.start();
		openAi.start();
		ExternalApiCallLogRecorder recorder = mock(ExternalApiCallLogRecorder.class);
		detail = detailAdapter(culture.url("/").toString(), recorder, fastRetry(ExternalApiGuard.DETAIL_API),
				breakers.circuitBreaker(ExternalApiGuard.DETAIL_API));
		GeminiProperties geminiProperties = new GeminiProperties(gemini.url("/").toString(), "key", "gemini-2.5-flash", 2L);
		GenreOpenAiProperties openAiProperties = new GenreOpenAiProperties(openAi.url("/v1").toString(), "key",
				"gpt-5.4-nano", 2L);
		AiModelConfig connections = new AiModelConfig();
		genre = new GuardedGenreClassifier(
				new GeminiClient(connections.genreGeminiChatModel(geminiProperties, ObservationRegistry.NOOP),
						geminiProperties), "gemini-2.5-flash",
				new OpenAiClient(connections.genreOpenAiChatModel(openAiProperties, ObservationRegistry.NOOP),
						openAiProperties), "gpt-5.4-nano", recorder, clock,
				ExternalApiGuard.withFallback(fastRetry(ExternalApiGuard.GENRE_AI),
						breakers.circuitBreaker(ExternalApiGuard.GENRE_AI_RATE_LIMIT),
						breakers.circuitBreaker(ExternalApiGuard.GENRE_AI)));
	}

	@AfterEach
	void stopVendors() throws IOException {
		culture.shutdown();
		gemini.shutdown();
		openAi.shutdown();
		breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
	}

	@Test
	void orchestrationGuards_followTheArticle() {
		for (String name : new String[] {ExternalApiGuard.DETAIL_API, ExternalApiGuard.GENRE_AI}) {
			assertThat(retries.retry(name).getRetryConfig().getMaxAttempts()).as(name).isEqualTo(3);
			CircuitBreakerConfig breaker = breakers.circuitBreaker(name).getCircuitBreakerConfig();
			assertThat(breaker.getSlidingWindowType()).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
			assertThat(breaker.getSlidingWindowSize()).isEqualTo(10);
			assertThat(breaker.getMinimumNumberOfCalls()).isEqualTo(10);
			assertThat(breaker.getFailureRateThreshold()).isEqualTo(50f);
			assertThat(breaker.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(8));
			assertThat(breaker.getSlowCallRateThreshold()).isEqualTo(50f);
			assertThat(breaker.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(60_000L);
			assertThat(breaker.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
			assertThat(breaker.getMaxWaitDurationInHalfOpenState()).isEqualTo(Duration.ZERO);
			assertThat(breaker.isAutomaticTransitionFromOpenToHalfOpenEnabled()).isFalse();
			// 재시도와 집계 대상은 연결 실패, 타임아웃, 5xx, 본문 읽기 중 IOException이다. 여운 클라이언트가 감싼 모양으로도 같다
			for (RuntimeException serverFailure : new RuntimeException[] {serverError(), wrapped(serverError()),
					wrapped(new ResourceAccessException("refused", new ConnectException())),
					new RestClientException("cut", new HttpMessageNotReadableException("read", new IOException("reset"),
							(HttpInputMessage) null))}) {
				assertThat(retries.retry(name).getRetryConfig().getExceptionPredicate().test(serverFailure))
						.as(serverFailure.toString()).isTrue();
				assertThat(breaker.getRecordExceptionPredicate().test(serverFailure)).isTrue();
			}
			// 429, 한도 초과 결과코드(22), 그 밖의 4xx, 해석 실패, 회로 거절은 다시 부르지도 세지도 않는다
			for (RuntimeException notServerFailure : new RuntimeException[] {clientError(HttpStatus.TOO_MANY_REQUESTS),
					vendorError("22"), vendorError("30"), wrapped(clientError(HttpStatus.NOT_FOUND)),
					new RestClientException("xml", new HttpMessageNotReadableException("bad", (HttpInputMessage) null)),
					CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("x"))}) {
				assertThat(retries.retry(name).getRetryConfig().getExceptionPredicate().test(notServerFailure))
						.as(notServerFailure.toString()).isFalse();
				assertThat(breaker.getIgnoreExceptionPredicate().test(notServerFailure)).isTrue();
			}
		}
	}

	@Test
	void rateLimitBreaker_followsTheArticle() {
		CircuitBreakerConfig breaker = breakers.circuitBreaker(ExternalApiGuard.GENRE_AI_RATE_LIMIT)
				.getCircuitBreakerConfig();

		assertThat(breaker.getSlidingWindowType()).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
		assertThat(breaker.getSlidingWindowSize()).isEqualTo(1);
		assertThat(breaker.getMinimumNumberOfCalls()).isEqualTo(1);
		assertThat(breaker.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(60_000L);
		assertThat(breaker.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(1);
		assertThat(breaker.isAutomaticTransitionFromOpenToHalfOpenEnabled()).isFalse();
		// 429만 세고, 서버 장애는 Breaker B가 센다
		assertThat(breaker.getRecordExceptionPredicate().test(clientError(HttpStatus.TOO_MANY_REQUESTS))).isTrue();
		assertThat(breaker.getIgnoreExceptionPredicate().test(clientError(HttpStatus.TOO_MANY_REQUESTS))).isFalse();
		assertThat(breaker.getIgnoreExceptionPredicate().test(serverError())).isTrue();
		assertThat(breaker.getIgnoreExceptionPredicate().test(clientError(HttpStatus.NOT_FOUND))).isTrue();
	}

	@Test
	void one429_opensTheRateLimitBreaker_andTheNextCallGoesStraightToOpenAi() {
		gemini.enqueue(geminiAnswer("사진"));
		gemini.enqueue(geminiRateLimited());
		openAi.enqueue(openAiAnswer("사진"));
		openAi.enqueue(openAiAnswer("사진"));

		assertThat(genre.classify(GENRE_REQUEST).provider()).isEqualTo(GenreProvider.GEMINI);
		assertThat(genre.classify(GENRE_REQUEST).provider()).as("429는 다시 부르지 않고 OpenAI로").isEqualTo(GenreProvider.OPENAI);
		assertThat(breakers.circuitBreaker(ExternalApiGuard.GENRE_AI_RATE_LIMIT).getState())
				.isEqualTo(CircuitBreaker.State.OPEN);
		assertThat(genre.classify(GENRE_REQUEST).provider()).isEqualTo(GenreProvider.OPENAI);

		assertThat(gemini.getRequestCount()).as("열린 뒤에는 Gemini를 부르지 않는다").isEqualTo(2);
		assertThat(openAi.getRequestCount()).isEqualTo(2);
		assertThat(breakers.circuitBreaker(ExternalApiGuard.GENRE_AI).getMetrics().getNumberOfBufferedCalls())
				.as("429는 Breaker B가 세지 않는다").isEqualTo(1);
	}

	@Test
	void serverFailureBreakerOpen_fallsBackToOpenAi() {
		breakers.circuitBreaker(ExternalApiGuard.GENRE_AI).transitionToOpenState();
		openAi.enqueue(openAiAnswer("사진"));

		assertThat(genre.classify(GENRE_REQUEST).provider()).isEqualTo(GenreProvider.OPENAI);

		assertThat(gemini.getRequestCount()).isZero();
	}

	@Test
	void openAiFailure_isReportedByItsOwnKind() {
		breakers.circuitBreaker(ExternalApiGuard.GENRE_AI).transitionToOpenState();
		openAi.enqueue(new MockResponse().setResponseCode(500).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"message\":\"down\",\"type\":\"server_error\"}}"));

		ExternalApiException failed = failure(() -> genre.classify(GENRE_REQUEST));

		assertThat(failed.retryable()).isTrue();
		assertThat(failed.held()).as("장르는 fallback이 있어 보류하지 않는다").isFalse();
		assertThat(failed.getMessage()).startsWith("openai ");
	}

	@Test
	void genreServerError_isTriedThreeTimes_withoutFallback() {
		for (int i = 0; i < 3; i++) {
			gemini.enqueue(new MockResponse().setResponseCode(503).setHeader("Content-Type", "application/json")
					.setBody("{\"error\":{\"code\":503,\"message\":\"overloaded\",\"status\":\"UNAVAILABLE\"}}"));
		}

		assertThat(failure(() -> genre.classify(GENRE_REQUEST)).retryable()).isTrue();

		assertThat(gemini.getRequestCount()).isEqualTo(3);
		assertThat(openAi.getRequestCount()).isZero();
	}

	@Test
	void detailServerError_isTriedThreeTimes_thenReportedRetryable() {
		for (int i = 0; i < 3; i++) {
			culture.enqueue(new MockResponse().setResponseCode(503));
		}

		assertThat(failure(() -> detail.fetch("7")).retryable()).isTrue();

		assertThat(culture.getRequestCount()).isEqualTo(3);
	}

	@Test
	void detailConnectionFailure_isTriedThreeTimes() throws IOException {
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			closedPort = socket.getLocalPort();
		}
		Retry retry = fastRetry(ExternalApiGuard.DETAIL_API);
		AtomicInteger retried = new AtomicInteger();
		retry.getEventPublisher().onRetry(event -> retried.incrementAndGet());
		CircuitBreaker breaker = CircuitBreaker.of("probe",
				breakers.circuitBreaker(ExternalApiGuard.DETAIL_API).getCircuitBreakerConfig());
		CultureDetailAdapter unreachable = detailAdapter("http://127.0.0.1:" + closedPort,
				mock(ExternalApiCallLogRecorder.class), retry, breaker);

		assertThat(failure(() -> unreachable.fetch("7")).retryable()).isTrue();

		assertThat(retried).as("처음 1번과 재시도 2번").hasValue(2);
	}

	@Test
	void notRetryableFailures_areCalledOnce_andNotCountedByTheBreaker() {
		culture.enqueue(new MockResponse().setResponseCode(404));
		culture.enqueue(xml("<response><header><resultCode>00</resultCode></header><body><items><item><seq>1"));
		culture.enqueue(xml(vendorXml("22")));
		culture.enqueue(xml(vendorXml("30")));

		for (String id : new String[] {"1", "2", "3", "4"}) {
			failure(() -> detail.fetch(id));
		}

		assertThat(culture.getRequestCount()).as("404, 해석 실패, 한도 초과, 키 오류는 다시 부르지 않는다").isEqualTo(4);
		assertThat(breakers.circuitBreaker(ExternalApiGuard.DETAIL_API).getMetrics().getNumberOfBufferedCalls()).isZero();
	}

	@Test
	void serverFailureBreaker_opensWhenHalfOfTheLastTenCallsFail() {
		CircuitBreaker breaker = breakers.circuitBreaker(ExternalApiGuard.DETAIL_API);
		for (int id = 1; id <= 5; id++) {
			culture.enqueue(xml(detailXml()));
			detail.fetch(Integer.toString(id));
		}
		for (int i = 0; i < 10; i++) {
			culture.enqueue(new MockResponse().setResponseCode(503));
		}

		failure(() -> detail.fetch("6"));
		assertThat(breaker.getState()).as("8건은 최소 호출 수 10건 전이라 판단하지 않는다").isEqualTo(CircuitBreaker.State.CLOSED);
		ExternalApiException rejectedMidRetry = failure(() -> detail.fetch("7"));

		assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
		assertThat(breaker.getMetrics().getFailureRate()).isEqualTo(50f);
		assertThat(culture.getRequestCount()).as("성공 5, 실패 3, 실패 2에서 열려 마지막 재시도는 거절").isEqualTo(10);
		// 앞 시도 2번이 외부 API까지 가서 실패했으니 마지막 재시도의 거절은 보류가 아니라 그 실패다(시도 횟수를 쓴다)
		assertThat(rejectedMidRetry.held()).as("재시도 중간의 거절은 보류가 아니다").isFalse();
		assertThat(rejectedMidRetry.retryable()).isTrue();

		assertThat(failure(() -> detail.fetch("8")).held()).as("한 번도 닿지 못한 호출은 보류").isTrue();
		assertThat(culture.getRequestCount()).as("열린 동안은 부르지 않는다").isEqualTo(10);
	}

	@Test
	void failedTrialCalls_areAnOrdinaryFailure() {
		// 확인 호출(HALF_OPEN)의 실패는 보통 실패라 시도 횟수를 쓴다. 확인 호출 3건을 Retry 3번이 다 써서 거절은 생기지 않는다
		CircuitBreaker breaker = breakers.circuitBreaker(ExternalApiGuard.DETAIL_API);
		breaker.transitionToOpenState();
		breaker.transitionToHalfOpenState();
		for (int i = 0; i < 3; i++) {
			culture.enqueue(new MockResponse().setResponseCode(503));
		}

		ExternalApiException trialsFailed = failure(() -> detail.fetch("7"));

		assertThat(culture.getRequestCount()).as("확인 호출 3건").isEqualTo(3);
		assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
		assertThat(trialsFailed.held()).isFalse();
		assertThat(trialsFailed.retryable()).isTrue();
	}

	@Test
	void detailCircuitOpen_holdsTheStepWithoutUsingAttempts_andRedispatchesAfterTheOpenDuration() {
		// 상세 포트 목이 실제 보호(재시도, Breaker B)를 거친 어댑터를 부르게 한다
		when(detailClient.fetch(anyString())).thenAnswer(invocation -> detail.fetch(invocation.getArgument(0)));
		CircuitBreaker breaker = breakers.circuitBreaker(ExternalApiGuard.DETAIL_API);
		breaker.transitionToOpenState();
		collect.register(listed("7"));

		driver.runUntilQuiet();
		assertThat(detailStep()).containsEntry("status", "RETRY_WAITING").containsEntry("attempt_count", 0)
				.containsEntry("attempt_no", 1);
		assertThat(culture.getRequestCount()).isZero();

		clock.advance(Duration.ofSeconds(59));
		driver.runUntilQuiet();
		assertThat(detailStep()).containsEntry("attempt_no", 1);

		clock.advance(Duration.ofSeconds(1));
		driver.runUntilQuiet();
		assertThat(detailStep()).as("열림 시간 뒤에 다시 지시하고, 아직 열려 있어 다시 보류")
				.containsEntry("status", "RETRY_WAITING").containsEntry("attempt_count", 0).containsEntry("attempt_no", 2);

		// 회로의 열림 시간(실제 시계)이 지나 확인 상태가 됐고 외부 API도 회복됐다
		breaker.transitionToHalfOpenState();
		culture.enqueue(xml(detailXml()));
		clock.advance(Duration.ofSeconds(60));
		driver.runUntilQuiet();

		assertThat(detailStep()).containsEntry("status", "COMPLETED").containsEntry("attempt_count", 1)
				.containsEntry("attempt_no", 3);
		assertThat(culture.getRequestCount()).isEqualTo(1);
		assertThat(jdbc.queryForObject("select count(*) from dead_letter where step_type = 'DETAIL_COLLECTION'",
				Integer.class)).isZero();
	}

	/** 레지스트리 인스턴스의 설정 그대로에서 대기만 10ms로 줄인 재시도. */
	private Retry fastRetry(String name) {
		return Retry.of(name + "-fast", RetryConfig.from(retries.retry(name).getRetryConfig())
				.intervalBiFunction(IntervalBiFunction.ofIntervalFunction(IntervalFunction.of(Duration.ofMillis(10))))
				.build());
	}

	private static CultureDetailAdapter detailAdapter(String baseUrl, ExternalApiCallLogRecorder recorder, Retry retry,
			CircuitBreaker breaker) {
		PublicDataProperties properties = new PublicDataProperties(baseUrl, "test-key", 1L);
		CultureExhibitionClient client = new CultureExhibitionClient(
				new KoreaCultureInformationClientConfig().koreaCultureInformationClient(properties),
				new CultureApiErrorHandler(), properties);
		return new CultureDetailAdapter(client, recorder, modi.backend.support.time.AppTime.clock(),
				ExternalApiGuard.of(retry, breaker));
	}

	private Map<String, Object> detailStep() {
		return IngestionFixtures.step(jdbc, "7", StepType.DETAIL_COLLECTION);
	}

	private static HttpServerErrorException serverError() {
		return HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "", null, null, null);
	}

	private static HttpClientErrorException clientError(HttpStatus status) {
		return HttpClientErrorException.create(status, "", null, null, null);
	}

	/** 문화정보원 클라이언트가 HTTP 실패를 감싸는 모양. */
	private static CoreException wrapped(RuntimeException cause) {
		return new CoreException(ExhibitionErrorCode.EXTERNAL_API_UNAVAILABLE, "외부 전시 API 호출 실패", cause);
	}

	private static CultureVendorException vendorError(String resultCode) {
		return new CultureVendorException(CultureVendorException.Reason.RESULT_CODE, resultCode, "외부 전시 API 비정상");
	}

	private static ExternalApiException failure(ThrowingCallable call) {
		ExternalApiException[] caught = new ExternalApiException[1];
		assertThatThrownBy(call).isInstanceOfSatisfying(ExternalApiException.class, failure -> caught[0] = failure);
		return caught[0];
	}

	private static MockResponse xml(String body) {
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/xml;charset=UTF-8")
				.setBody(body);
	}

	private static String detailXml() {
		return "<response><header><resultCode>00</resultCode></header><body><items><item><seq>7</seq>"
				+ "<title>전시 7</title><price>무료</price><contents1>설명</contents1><placeAddr>서울</placeAddr></item>"
				+ "</items></body></response>";
	}

	private static String vendorXml(String resultCode) {
		return "<response><header><resultCode>" + resultCode + "</resultCode></header><body/></response>";
	}

	private static MockResponse geminiAnswer(String genreText) {
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("""
				{"candidates": [{"content": {"role": "model", "parts": [{"text": "%s"}]}, "finishReason": "STOP",
				 "index": 0}], "modelVersion": "gemini-2.5-flash"}
				""".formatted(genreText));
	}

	private static MockResponse geminiRateLimited() {
		return new MockResponse().setResponseCode(429).setHeader("Content-Type", "application/json")
				.setBody("{\"error\":{\"code\":429,\"message\":\"quota\",\"status\":\"RESOURCE_EXHAUSTED\"}}");
	}

	private static MockResponse openAiAnswer(String genreText) {
		return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("""
				{"id": "chatcmpl-test", "object": "chat.completion", "created": 1770000000, "model": "gpt-5.4-nano",
				 "choices": [{"index": 0, "message": {"role": "assistant", "content": "{\\"genre\\":\\"%s\\"}"},
				 "finish_reason": "stop"}], "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}
				""".formatted(genreText));
	}
}
