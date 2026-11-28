package modi.backend.ingestion.application;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.IngestionStepRepository;
import modi.backend.ingestion.domain.orchestration.StepHistoryRepository;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.StepTransitioned;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;
import modi.backend.support.error.CoreException;
import modi.backend.support.error.ErrorType;

/** 관리 화면용 조회. 단계 행으로 멈춘 건과 시도 횟수를, 이력으로 상태가 언제 왜 바뀌었는지를 본다. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class IngestionQueryFacade {

	private final IngestionStepRepository stepRepository;
	private final StepHistoryRepository history;

	public List<IngestionStep> stepsOf(String externalId) {
		List<IngestionStep> steps = stepRepository.findByExternalId(externalId);
		if (steps.isEmpty()) {
			throw new CoreException(ErrorType.NOT_FOUND, "no ingestion for exhibition " + externalId);
		}
		return steps;
	}

	/** 단계의 상태가 언제 왜 바뀌었는지. 오래된 순. */
	public List<StepTransitioned> historyOf(String externalId) {
		return history.findByExternalId(externalId);
	}

	public List<IngestionStep> stepsIn(StepStatus status, int limit) {
		return stepRepository.findByStatus(status, Math.min(Math.max(limit, 1), 500));
	}

	public List<IngestionStepRepository.StepCount> summary() {
		return stepRepository.countByStepAndStatus();
	}
}
