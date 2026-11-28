package modi.backend.ingestion.interfaces.admin.dto;

import java.time.LocalDateTime;

import modi.backend.ingestion.application.IngestionResult;

/** 처리 불가 메시지 관리 API 응답 DTO 모음. */
public final class DeadLetterDto {

	private DeadLetterDto() {
	}

	public record Response(long id, String kind, String sourceQueue, String externalId, String stepType, String reason,
			String payload, String status, LocalDateTime createdAt, LocalDateTime reprocessedAt) {

		public static Response from(IngestionResult.DeadLetterItem item) {
			return new Response(item.id(), item.kind(), item.sourceQueue(), item.externalId(), item.stepType(),
					item.reason(), item.payload(), item.status(), item.createdAt(), item.reprocessedAt());
		}
	}

	/** outcome: RESUMED(다시 지시함), CLOSED(할 일이 없어 닫음), ALREADY_REPROCESSED(이미 재처리됨). */
	public record ReprocessResponse(String outcome) {
	}
}
