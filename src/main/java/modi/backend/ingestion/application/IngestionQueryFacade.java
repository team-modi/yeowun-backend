package modi.backend.ingestion.application;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.collect.CollectRunRepository;
import modi.backend.ingestion.domain.deadletter.DeadLetterRepository;
import modi.backend.ingestion.domain.deadletter.DeadLetterStatus;
import modi.backend.ingestion.domain.orchestration.IngestionStepRepository;
import modi.backend.ingestion.domain.orchestration.StepHistoryRepository;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;
import modi.backend.support.error.CoreException;
import modi.backend.support.error.ErrorType;

/**
 * 관리 화면용 조회. 단계 행으로 멈춘 건과 시도 횟수를, 이력으로 상태가 언제 왜 바뀌었는지를, 실행 기록으로 하루 한 번의
 * 목록 수집이 어떻게 끝났는지를 본다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class IngestionQueryFacade {

	private static final int MAX_PAGE_SIZE = 500;

	private final IngestionStepRepository stepRepository;
	private final StepHistoryRepository history;
	private final CollectRunRepository runRepository;
	private final DeadLetterRepository deadLetterRepository;

	/** 전시 한 건의 단계와 이력. 수집하지 않은 전시면 NOT_FOUND. */
	public IngestionResult.ExhibitionSteps exhibition(String externalId) {
		List<IngestionStep> steps = stepRepository.findByExternalId(externalId);
		if (steps.isEmpty()) {
			throw new CoreException(ErrorType.NOT_FOUND, "no ingestion for exhibition " + externalId);
		}
		return new IngestionResult.ExhibitionSteps(steps.stream().map(IngestionResult.Step::from).toList(),
				history.findByExternalId(externalId).stream().map(IngestionResult.Transition::from).toList());
	}

	public List<IngestionResult.Step> stepsIn(StepStatus status, int page, int size) {
		return stepRepository.findByStatus(status, page(page), size(size)).stream()
				.map(IngestionResult.Step::from).toList();
	}

	public IngestionResult.Summary summary() {
		return new IngestionResult.Summary(
				stepRepository.countByStepAndStatus().stream().map(IngestionResult.StepCount::from).toList(),
				deadLetterRepository.count(DeadLetterStatus.OPEN));
	}

	/** 목록 수집 실행 기록. 최근 날짜부터. */
	public List<IngestionResult.Run> runs(int page, int size) {
		return runRepository.findRecent(page(page), size(size)).stream().map(IngestionResult.Run::from).toList();
	}

	private static int page(int page) {
		return Math.max(page, 0);
	}

	private static int size(int size) {
		return Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
	}
}
