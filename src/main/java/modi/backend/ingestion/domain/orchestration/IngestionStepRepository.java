package modi.backend.ingestion.domain.orchestration;

import java.time.LocalDateTime;
import java.util.List;

import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;
import modi.backend.ingestion.domain.step.StepType;

/** 단계 행 조회 포트(애그리거트 밖에서 보는 읽기: 동시 지시 수, 재지시 후보, 관리 화면). */
public interface IngestionStepRepository {

	List<IngestionStep> findByExternalId(String externalId);

	/** 단계의 DISPATCHED 수(잠금 없음, 동시 지시 상한용 느슨한 값). */
	long countDispatched(StepType stepType);

	/** 상태가 status이고 next_check_at이 지난 행의 전시 id(오래된 순). */
	List<String> findOverdueExternalIds(StepStatus status, LocalDateTime now, int limit);

	/** 지시 자리를 기다리는 단계의 전시 id(오래된 순). */
	List<String> findAwaitingCapacityExternalIds(StepType stepType, LocalDateTime now, int limit);

	/** 상태별 단계 행(갱신이 오래된 순). page는 0부터. */
	List<IngestionStep> findByStatus(StepStatus status, int page, int size);

	/** 단계 × 상태별 행 수(진행 현황). */
	List<StepCount> countByStepAndStatus();

	record StepCount(StepType stepType, StepStatus status, long count) {
	}
}
