package modi.backend.ingestion.domain.external;

/**
 * 외부 API 호출 실패. retryable이면 오케스트레이터가 백오프 후 다시 지시한다. held면 회로가 열려 부르지 못한 것이라
 * 시도 횟수를 쓰지 않고 열림 시간 뒤에 다시 지시한다.
 */
public class ExternalApiException extends RuntimeException {

	private final boolean retryable;
	private final boolean held;

	public ExternalApiException(String message, boolean retryable) {
		this(message, retryable, false);
	}

	private ExternalApiException(String message, boolean retryable, boolean held) {
		super(message);
		this.retryable = retryable;
		this.held = held;
	}

	/** 회로가 열려 외부 API를 부르지 못함. */
	public static ExternalApiException held(String message) {
		return new ExternalApiException(message, true, true);
	}

	public boolean held() {
		return held;
	}

	public boolean retryable() {
		return retryable;
	}
}
