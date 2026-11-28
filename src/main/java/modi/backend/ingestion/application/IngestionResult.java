package modi.backend.ingestion.application;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import modi.backend.ingestion.domain.collect.CollectRun;
import modi.backend.ingestion.domain.deadletter.DeadLetter;
import modi.backend.ingestion.domain.orchestration.IngestionStepRepository;
import modi.backend.ingestion.domain.orchestration.StepTransitioned;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;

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

	/** 진행 현황: 단계 × 상태별 행 수와 열려 있는 처리 불가 메시지 수. */
	public record Summary(List<StepCount> steps, long openDeadLetters) {
	}

	public record StepCount(String stepType, String status, long count) {

		public static StepCount from(IngestionStepRepository.StepCount count) {
			return new StepCount(count.stepType().name(), count.status().name(), count.count());
		}
	}

	/** 단계 행 하나의 지금 상태. */
	public record Step(String externalId, String stepType, String status, int attemptCount, int attemptNo,
			LocalDateTime nextCheckAt, String lastError, LocalDateTime updatedAt) {

		public static Step from(IngestionStep step) {
			return new Step(step.getExternalId(), step.getStepType().name(), step.getStatus().name(),
					step.getAttemptCount(), step.getAttemptNo(), step.getNextCheckAt(), step.getLastError(),
					step.getUpdatedAt());
		}
	}

	/** 단계의 상태가 바뀐 한 번. */
	public record Transition(String stepType, int attemptNo, String fromStatus, String toStatus, String reason,
			LocalDateTime occurredAt) {

		public static Transition from(StepTransitioned transition) {
			return new Transition(transition.stepType().name(), transition.attemptNo(), transition.from().name(),
					transition.to().name(), transition.reason(), transition.occurredAt());
		}
	}

	/** 전시 한 건의 단계별 지금 상태와 상태가 바뀐 이력(오래된 순). */
	public record ExhibitionSteps(List<Step> steps, List<Transition> history) {
	}

	/** 하루 한 번의 목록 수집 실행. lastError는 실패 사유이거나 완료했어도 남긴 사유(등록하지 못한 전시). */
	public record Run(LocalDate runDate, String status, int attemptCount, int fetched, int created, String lastError,
			LocalDateTime startedAt, LocalDateTime finishedAt) {

		public static Run from(CollectRun run) {
			return new Run(run.getRunDate(), run.getStatus().name(), run.getAttemptCount(), run.getFetched(),
					run.getCreated(), run.getLastError(), run.getStartedAt(), run.getFinishedAt());
		}
	}
}
