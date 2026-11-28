package modi.backend.ingestion.application;

import java.time.LocalDateTime;
import java.util.List;

import modi.backend.ingestion.domain.deadletter.DeadLetter;

/** 수집 유스케이스 출력 모음. */
public final class IngestionResult {

	private IngestionResult() {
	}

	/** 보관한 처리 불가 메시지 한 건. */
	public record DeadLetterItem(long id, String kind, String sourceQueue, String externalId, String stepType,
			String reason, String payload, String status, LocalDateTime createdAt, LocalDateTime reprocessedAt) {

		public static DeadLetterItem from(DeadLetter deadLetter) {
			return new DeadLetterItem(deadLetter.getId(), deadLetter.getKind().name(), deadLetter.getSourceQueue(),
					deadLetter.getExternalId(), deadLetter.getStepType(), deadLetter.getReason(),
					deadLetter.getPayload(), deadLetter.getStatus().name(), deadLetter.getCreatedAt(),
					deadLetter.getReprocessedAt());
		}
	}

	/** 목록 수집 한 번의 결과. fetched는 목록 건수, created는 새로 수집을 시작한 전시 수, rejected는 저장할 수 없어 건너뛴 전시. */
	public record Collected(int fetched, int created, List<String> rejected) {

		/** 저장하지 못한 전시가 있으면 그 목록, 없으면 null. */
		public String note() {
			return rejected.isEmpty() ? null : "REJECTED " + rejected.size() + ": " + String.join(", ", rejected);
		}
	}
}
