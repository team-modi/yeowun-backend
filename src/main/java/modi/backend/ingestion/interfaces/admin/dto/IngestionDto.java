package modi.backend.ingestion.interfaces.admin.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import modi.backend.ingestion.application.IngestionResult;

/** 수집 관리 API 응답 DTO 모음. */
public final class IngestionDto {

	private IngestionDto() {
	}

	/** steps: 단계 × 상태별 행 수, openDeadLetters: 재처리를 기다리는 처리 불가 메시지 수. */
	public record SummaryResponse(List<CountResponse> steps, long openDeadLetters) {

		public static SummaryResponse from(IngestionResult.Summary summary) {
			return new SummaryResponse(summary.steps().stream().map(CountResponse::from).toList(),
					summary.openDeadLetters());
		}
	}

	public record CountResponse(String stepType, String status, long count) {

		public static CountResponse from(IngestionResult.StepCount count) {
			return new CountResponse(count.stepType(), count.status(), count.count());
		}
	}

	public record RunResponse(LocalDate runDate, String status, int attemptCount, int fetched, int created,
			String lastError, LocalDateTime startedAt, LocalDateTime finishedAt) {

		public static RunResponse from(IngestionResult.Run run) {
			return new RunResponse(run.runDate(), run.status(), run.attemptCount(), run.fetched(), run.created(),
					run.lastError(), run.startedAt(), run.finishedAt());
		}
	}

	public record StepResponse(String externalId, String stepType, String status, int attemptCount, int attemptNo,
			LocalDateTime nextCheckAt, String lastError, LocalDateTime updatedAt) {

		public static StepResponse from(IngestionResult.Step step) {
			return new StepResponse(step.externalId(), step.stepType(), step.status(), step.attemptCount(),
					step.attemptNo(), step.nextCheckAt(), step.lastError(), step.updatedAt());
		}
	}

	public record TransitionResponse(String stepType, int attemptNo, String fromStatus, String toStatus, String reason,
			LocalDateTime occurredAt) {

		public static TransitionResponse from(IngestionResult.Transition transition) {
			return new TransitionResponse(transition.stepType(), transition.attemptNo(), transition.fromStatus(),
					transition.toStatus(), transition.reason(), transition.occurredAt());
		}
	}

	/** 전시 한 건의 지금 상태와 이력. */
	public record ExhibitionResponse(List<StepResponse> steps, List<TransitionResponse> history) {

		public static ExhibitionResponse from(IngestionResult.ExhibitionSteps exhibition) {
			return new ExhibitionResponse(exhibition.steps().stream().map(StepResponse::from).toList(),
					exhibition.history().stream().map(TransitionResponse::from).toList());
		}
	}

	/** fetched: 목록 건수, created: 새로 수집을 시작한 전시 수, rejected: 저장할 수 없어 건너뛴 전시. */
	public record CollectResponse(int fetched, int created, List<String> rejected) {

		public static CollectResponse from(IngestionResult.Collected result) {
			return new CollectResponse(result.fetched(), result.created(), result.rejected());
		}
	}
}
