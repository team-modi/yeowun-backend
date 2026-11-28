package modi.backend.ingestion.domain.step;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/** 커맨드와 결과 보고를 메시지 필드(문자열 맵)로 바꾼다. 오케스트레이터와 워커 사이의 유선 계약이다. */
public final class StepMessageMapper {

	private StepMessageMapper() {
	}

	public static Map<String, String> commandFields(StepCommand command) {
		return Map.of(
				"externalId", command.externalId(),
				"stepType", command.stepType().name(),
				"attemptNo", Integer.toString(command.attemptNo()),
				"expiresAt", command.expiresAt().toString());
	}

	public static StepCommand command(Map<String, String> fields) {
		return new StepCommand(fields.get("externalId"), StepType.valueOf(fields.get("stepType")),
				Integer.parseInt(fields.get("attemptNo")), LocalDateTime.parse(fields.get("expiresAt")));
	}

	public static Map<String, String> resultFields(StepResult result) {
		Map<String, String> fields = new HashMap<>();
		fields.put("externalId", result.externalId());
		fields.put("stepType", result.stepType().name());
		fields.put("attemptNo", Integer.toString(result.attemptNo()));
		fields.put("success", Boolean.toString(result.isSuccess()));
		if (!result.isSuccess()) {
			fields.put("retryable", Boolean.toString(result.failure().isRetryable() || result.failure().isHeld()));
			fields.put("error", result.failure().reason());
			if (result.failure().isHeld()) {
				// held를 모르는 서버(순차 배포 중)는 retryable로 읽는다
				fields.put("held", "true");
			}
		}
		return fields;
	}

	public static StepResult result(Map<String, String> fields) {
		StepType stepType = StepType.valueOf(fields.get("stepType"));
		int attemptNo = Integer.parseInt(fields.get("attemptNo"));
		if (Boolean.parseBoolean(fields.get("success"))) {
			return new StepResult(fields.get("externalId"), stepType, attemptNo, null);
		}
		String error = fields.get("error");
		StepFailure failure = Boolean.parseBoolean(fields.get("held")) ? StepFailure.held(error)
				: Boolean.parseBoolean(fields.get("retryable")) ? StepFailure.retryable(error)
						: StepFailure.permanent(error);
		return new StepResult(fields.get("externalId"), stepType, attemptNo, failure);
	}
}
