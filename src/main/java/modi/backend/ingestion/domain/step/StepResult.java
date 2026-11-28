package modi.backend.ingestion.domain.step;

/** 워커가 보내는 결과 보고. failure가 없으면 성공이다. */
public record StepResult(String externalId, StepType stepType, int attemptNo, StepFailure failure) {

	public static StepResult success(StepCommand command) {
		return new StepResult(command.externalId(), command.stepType(), command.attemptNo(), null);
	}

	public static StepResult failure(StepCommand command, StepFailure failure) {
		return new StepResult(command.externalId(), command.stepType(), command.attemptNo(), failure);
	}

	public boolean isSuccess() {
		return failure == null;
	}
}
