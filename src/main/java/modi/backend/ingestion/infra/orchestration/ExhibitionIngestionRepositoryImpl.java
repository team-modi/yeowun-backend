package modi.backend.ingestion.infra.orchestration;

import java.util.Optional;

import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.orchestration.ExhibitionIngestionRepository;
import modi.backend.ingestion.domain.orchestration.entity.ExhibitionIngestion;

/**
 * 애그리거트 저장소 구현. 루트와 단계 행을 두 문장으로 잠가 읽는다.
 * JPA 연관 매핑(지연 로딩)으로 단계를 읽지 않는 이유: 잠금 뒤 첫 일반 조회라 지금은 맞더라도, 그 앞에 조회가
 * 하나 끼면 오래된 스냅샷을 본다. 단계도 잠금 조회로 읽어야 순서와 상관없이 최신 커밋을 본다.
 */
@Repository
@RequiredArgsConstructor
public class ExhibitionIngestionRepositoryImpl implements ExhibitionIngestionRepository {

	private final ExhibitionIngestionJpaRepository ingestionJpaRepository;
	private final IngestionStepJpaRepository stepJpaRepository;

	@Override
	public ExhibitionIngestion save(ExhibitionIngestion ingestion) {
		ExhibitionIngestion saved = ingestionJpaRepository.save(ingestion);
		stepJpaRepository.saveAll(ingestion.steps());
		return saved;
	}

	@Override
	public boolean existsById(String externalId) {
		return ingestionJpaRepository.existsById(externalId);
	}

	@Override
	public Optional<ExhibitionIngestion> findForUpdate(String externalId) {
		if (ingestionJpaRepository.lock(externalId).isEmpty()) {
			return Optional.empty();
		}
		ExhibitionIngestion ingestion = ingestionJpaRepository.findById(externalId).orElseThrow();
		ingestion.restoreSteps(stepJpaRepository.findByExternalIdForUpdate(externalId));
		return Optional.of(ingestion);
	}

	@Override
	public boolean tryLock(String externalId) {
		return ingestionJpaRepository.tryLock(externalId).isPresent();
	}
}
