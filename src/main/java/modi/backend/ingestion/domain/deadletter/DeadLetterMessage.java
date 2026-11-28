package modi.backend.ingestion.domain.deadletter;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import modi.backend.ingestion.domain.step.IngestionQueues;
import modi.backend.ingestion.domain.step.StepType;
import modi.backend.ingestion.messaging.StreamMessage;

/**
 * DLQ로 보내는 메시지. 원래 큐, 전시, 단계, 실패 사유를 담는다. 단계는 이 서버가 모르는 값일 수 있어 문자열이다.
 *
 * @param payload 격리한 메시지의 원문. 중단된 단계는 상태 테이블에 다 있어 비우고, 목록 수집은 실행 날짜다
 */
public record DeadLetterMessage(DeadLetterKind kind, String sourceQueue, String externalId, String stepType,
		String reason, String payload) {

	private static final int REASON_LENGTH = 500;
	private static final int STEP_TYPE_LENGTH = 30;

	public DeadLetterMessage {
		reason = truncate(reason == null || reason.isBlank() ? "UNKNOWN" : reason, REASON_LENGTH);
		stepType = truncate(stepType, STEP_TYPE_LENGTH);
	}

	public static DeadLetterMessage ofStep(String externalId, StepType stepType, String reason) {
		return new DeadLetterMessage(DeadLetterKind.STEP, IngestionQueues.commandOf(stepType).key(), externalId,
				stepType.name(), reason, null);
	}

	public static DeadLetterMessage ofMessage(StreamMessage message, String reason) {
		return new DeadLetterMessage(DeadLetterKind.MESSAGE, message.stream().key(), message.aggregateId(),
				message.fields().get("stepType"), reason, message.rawPayload());
	}

	/** 목록 수집은 큐의 메시지가 아니라서 원래 큐 자리에 수집 이름을, 원문 자리에 실행 날짜를 담는다. */
	public static DeadLetterMessage ofCollectRun(LocalDate runDate, String reason) {
		return new DeadLetterMessage(DeadLetterKind.COLLECT_RUN, "collect.run", null, null, reason, runDate.toString());
	}

	public Map<String, String> toFields() {
		Map<String, String> fields = new HashMap<>();
		fields.put("kind", kind.name());
		fields.put("sourceQueue", sourceQueue);
		putIfPresent(fields, "externalId", externalId);
		putIfPresent(fields, "stepType", stepType);
		fields.put("reason", reason);
		putIfPresent(fields, "payload", payload);
		return fields;
	}

	public static DeadLetterMessage from(Map<String, String> fields) {
		return new DeadLetterMessage(DeadLetterKind.valueOf(fields.get("kind")), fields.get("sourceQueue"),
				fields.get("externalId"), fields.get("stepType"), fields.get("reason"), fields.get("payload"));
	}

	private static void putIfPresent(Map<String, String> fields, String key, String value) {
		if (value != null) {
			fields.put(key, value);
		}
	}

	private static String truncate(String value, int maxLength) {
		return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
	}
}
