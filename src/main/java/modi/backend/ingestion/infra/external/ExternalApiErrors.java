package modi.backend.ingestion.infra.external;

import java.io.IOException;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;

import com.google.genai.errors.ApiException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import com.google.genai.errors.GenAiIOException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;

import modi.backend.domain.exhibition.genre.GenreClassificationException;
import modi.backend.ingestion.domain.external.ExternalApiException;
import modi.backend.ingestion.infra.culture.CultureVendorException;

/**
 * 외부 API 호출의 실패를 나누고 수집의 말(다시 하면 나을 수 있는지)로 바꾼다.
 *
 * <p>여운의 클라이언트들은 실패를 감싸서 던진다(문화정보원은 {@code CoreException}, AI는 {@code GenreClassificationException},
 * 구글은 감싸지 않음). 그래서 원인 사슬을 바깥부터 따라가 처음 판정되는 것으로 나눈다.
 *
 * <ul>
 *   <li>서버 장애: 연결 실패, 타임아웃, 5xx, 본문을 읽다 끊긴 통신 오류</li>
 *   <li>호출 제한: 429, 문화정보원 결과코드 22(요청제한횟수 초과). 다시 하면 나을 수 있다</li>
 *   <li>일시 실패: 문화정보원의 제공기관 오류 결과코드나 읽지 못한 결과코드, AI가 허용 밖 답을 준 경우처럼 HTTP 상태가 없는 실패.
 *       다시 하면 나을 수 있다</li>
 *   <li>거절: 429를 뺀 4xx, 키와 요청 오류 결과코드, 상세 항목이 없는 응답(원천에서 사라진 전시). 다시 해도 같다</li>
 *   <li>해석 실패: 응답 본문이 없거나 형식이 바뀌어 읽지 못함. 다시 해도 같다</li>
 *   <li>회로 열림: 회로가 호출을 거절함. fallback이 없는 호출(상세)은 보류로 보고한다</li>
 * </ul>
 * 재시도(@Retry 대상), 회로 집계, 보고가 모두 이 분류 하나를 쓴다({@link ExternalApiFailures}). 서버 장애만 다시 부르고 Breaker B가
 * 세며, 호출 제한은 Breaker A(장르)만 센다. 일시 실패는 다시 부르지도 세지도 않고 오케스트레이터가 백오프 뒤 다시 지시한다.
 *
 * <p>Spring 7과 Jackson 3에서는 본문을 읽다 난 IOException도 HttpMessageNotReadableException 안에 들어온다
 * (RestClientException ← HttpMessageNotReadableException ← JacksonIOException ← SocketTimeoutException). 그래서 원인 사슬에
 * IOException이 하나라도 있으면 통신 오류로 보고, 없을 때만 해석 실패로 본다.
 */
public final class ExternalApiErrors {

	static final String UNREADABLE = "UNREADABLE_RESPONSE";
	static final String CIRCUIT_OPEN = "CIRCUIT_OPEN";

	/** 다시 해도 같은 결과코드: 데이터 없음, 요청 파라미터 오류, 서비스 없음, 접근 거부, 키 미등록, 키 기한 만료, 미등록 IP, 서명 없음. */
	private static final Set<String> PERMANENT_RESULT_CODES = Set.of("03", "10", "11", "12", "20", "30", "31", "32",
			"33");
	private static final String QUOTA_EXCEEDED = "22";

	enum Failure {
		SERVER,
		RATE_LIMITED,
		TEMPORARY,
		REJECTED,
		UNREADABLE,
		/** 회로가 호출을 거절함. fallback이 없는 호출(상세)은 보류로 보고해 시도 횟수를 쓰지 않는다. */
		CIRCUIT_OPEN,
		/** 외부 API 호출에서 난 실패가 아니다. 분류하지 않고 그대로 둔다. */
		UNKNOWN
	}

	private ExternalApiErrors() {
	}

	static <T> T translate(String api, Supplier<T> call) {
		try {
			return call.get();
		} catch (RuntimeException failure) {
			throw toException(api, failure);
		}
	}

	static RuntimeException toException(String api, RuntimeException failure) {
		return switch (classify(failure)) {
			case RATE_LIMITED -> new ExternalApiException(api + " 429: " + failure.getMessage(), true);
			case TEMPORARY, SERVER -> new ExternalApiException(api + " " + detail(failure), true);
			case REJECTED -> new ExternalApiException(api + " " + detail(failure), false);
			case UNREADABLE -> new ExternalApiException(api + " " + UNREADABLE + ": " + detail(failure), false);
			case CIRCUIT_OPEN -> ExternalApiException.held(api + " " + CIRCUIT_OPEN + ": " + failure.getMessage());
			case UNKNOWN -> failure;
		};
	}

	/** 장르의 fallback(OpenAI) 대상: Gemini가 호출 제한(429)이었거나 회로(A 또는 B)가 거절했다. */
	static boolean needsFallback(Throwable failure) {
		Failure kind = classify(failure);
		return kind == Failure.RATE_LIMITED || kind == Failure.CIRCUIT_OPEN;
	}

	static Failure classify(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
			Failure decided = decide(t);
			if (decided != null) {
				return decided;
			}
		}
		// AI 분류기가 원인 없이 낸 실패(허용 밖 답, 빈 응답, 키 없음)는 HTTP 상태가 없는 일시 실패로 본다.
		return failure instanceof GenreClassificationException ? Failure.TEMPORARY : Failure.UNKNOWN;
	}

	/** 이 예외 하나로 판정되면 그 분류, 아니면 null(원인을 더 본다). */
	private static Failure decide(Throwable t) {
		if (t instanceof CallNotPermittedException) {
			return Failure.CIRCUIT_OPEN;
		}
		if (t instanceof CultureVendorException vendor) {
			return switch (vendor.reason()) {
				case NO_RESPONSE -> Failure.UNREADABLE;
				case ITEM_MISSING -> Failure.REJECTED;
				case RESULT_CODE -> ofResultCode(vendor.resultCode());
			};
		}
		if (t instanceof HttpClientErrorException.TooManyRequests) {
			return Failure.RATE_LIMITED;
		}
		if (t instanceof HttpClientErrorException) {
			return Failure.REJECTED;
		}
		if (t instanceof HttpServerErrorException) {
			return Failure.SERVER;
		}
		if (t instanceof RestClientException) {
			return hasIoCause(t) ? Failure.SERVER : Failure.UNREADABLE;
		}
		if (t instanceof ApiException gemini) {
			return ofStatus(gemini.code());
		}
		if (t instanceof OpenAIServiceException openAi) {
			return ofStatus(openAi.statusCode());
		}
		if (t instanceof GenAiIOException || t instanceof OpenAIIoException || t instanceof IOException) {
			return Failure.SERVER;
		}
		if (t instanceof NullPointerException) {
			// 응답을 값으로 옮기다 난 null은 응답에 있어야 할 값(본문, 필수 필드)이 없다는 뜻이다.
			return Failure.UNREADABLE;
		}
		return null;
	}

	private static Failure ofStatus(int status) {
		if (status == 429) {
			return Failure.RATE_LIMITED;
		}
		if (status >= 500) {
			return Failure.SERVER;
		}
		if (status >= 400) {
			return Failure.REJECTED;
		}
		return Failure.TEMPORARY;
	}

	/**
	 * 결과코드가 없으면(본문에 우리 응답 형식의 header가 없음) 일시 실패로 본다. data.go.kr 게이트웨이는 호출 한도 초과와 키 오류를
	 * 다른 XML({@code OpenAPI_ServiceResponse})로 주는데, 우리 응답 형식으로는 그 코드를 읽지 못해 둘을 가를 수 없다. 한도 초과를
	 * 첫 실패에 DLQ로 보내지 않으려고 재시도 쪽으로 두고, 키 오류라면 시도 상한을 다 쓴 뒤 DLQ로 간다.
	 */
	private static Failure ofResultCode(String resultCode) {
		String code = resultCode == null ? null : resultCode.trim();
		if (QUOTA_EXCEEDED.equals(code)) {
			return Failure.RATE_LIMITED;
		}
		return code != null && PERMANENT_RESULT_CODES.contains(code) ? Failure.REJECTED : Failure.TEMPORARY;
	}

	private static boolean hasIoCause(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
			if (t instanceof IOException) {
				return true;
			}
		}
		return false;
	}

	private static String detail(RuntimeException failure) {
		Throwable deepest = failure;
		while (deepest.getCause() != null && deepest.getCause() != deepest) {
			deepest = deepest.getCause();
		}
		String outer = String.valueOf(failure.getMessage());
		if (deepest == failure) {
			return outer;
		}
		return outer + " (" + deepest.getClass().getSimpleName() + ": " + deepest.getMessage() + ")";
	}
}
