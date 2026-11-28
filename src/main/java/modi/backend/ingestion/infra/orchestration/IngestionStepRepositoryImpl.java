package modi.backend.ingestion.infra.orchestration;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.IngestionStepRepository;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;
import modi.backend.ingestion.domain.step.StepType;

@Repository
@RequiredArgsConstructor
public class IngestionStepRepositoryImpl implements IngestionStepRepository {

	private final IngestionStepJpaRepository jpaRepository;

	@Override
	public List<IngestionStep> findByExternalId(String externalId) {
		return jpaRepository.findByExternalId(externalId);
	}

	@Override
	public long countDispatched(StepType stepType) {
		return jpaRepository.countDispatched(stepType);
	}

	@Override
	public List<String> findOverdueExternalIds(StepStatus status, LocalDateTime now, int limit) {
		return jpaRepository.findOverdueExternalIds(status.name(), now, limit);
	}

	@Override
	public List<String> findAwaitingCapacityExternalIds(StepType stepType, LocalDateTime now, int limit) {
		return jpaRepository.findAwaitingCapacityExternalIds(stepType.name(), now, limit);
	}

	@Override
	public List<IngestionStep> findByStatus(StepStatus status, int page, int size) {
		return jpaRepository.findByStatusOrderByUpdatedAtAscExternalIdAscStepTypeAsc(status, PageRequest.of(page, size));
	}

	@Override
	public List<StepCount> countByStepAndStatus() {
		return jpaRepository.countByStepAndStatus().stream()
				.map(row -> new StepCount((StepType) row[0], (StepStatus) row[1], ((Number) row[2]).longValue()))
				.toList();
	}
}
