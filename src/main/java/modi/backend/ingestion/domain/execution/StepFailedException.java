package modi.backend.ingestion.domain.execution;

import modi.backend.ingestion.domain.step.StepFailure;

/** 보고할 실패. 외부 API 예외와 우리 쪽 판단을 {@link StepFailure} 하나로 모은다. */
public class StepFailedException extends RuntimeException {

	private final transient StepFailure failure;

	public StepFailedException(StepFailure failure) {
		super(failure.reason());
		this.failure = failure;
	}

	public StepFailure failure() {
		return failure;
	}
}
