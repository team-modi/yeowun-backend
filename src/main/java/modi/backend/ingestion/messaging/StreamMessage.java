package modi.backend.ingestion.messaging;

import java.util.Map;

/**
 * 스트림에서 읽은 레코드 하나.
 *
 * @param fields payload를 푼 값. 풀지 못했으면 비어 있고 이유는 decodeError에 있다
 * @param rawPayload 풀기 전 원문
 * @param decodeError payload를 풀지 못한 이유. 풀었으면 null
 * @param deliveryCount 지금까지 컨슈머에게 전달된 횟수(이번 포함)
 */
public record StreamMessage(StreamName stream, String recordId, String eventId, String aggregateId,
		Map<String, String> fields, String rawPayload, String decodeError, long deliveryCount) {

	public boolean isDecoded() {
		return decodeError == null;
	}

	public boolean deliveredMoreThan(int maxDeliveries) {
		return deliveryCount > maxDeliveries;
	}
}
