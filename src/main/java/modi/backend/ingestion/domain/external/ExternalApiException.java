package modi.backend.ingestion.domain.external;

/** 외부 API 호출 실패. retryable이면 오케스트레이터가 백오프 후 다시 지시한다. */
public class ExternalApiException extends RuntimeException {

	private final boolean retryable;

	public ExternalApiException(String message, boolean retryable) {
		super(message);
		this.retryable = retryable;
	}

	public boolean retryable() {
		return retryable;
	}
}
