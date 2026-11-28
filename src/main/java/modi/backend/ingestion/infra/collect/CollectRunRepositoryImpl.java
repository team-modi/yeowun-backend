package modi.backend.ingestion.infra.collect;

import java.time.LocalDate;
import java.util.Optional;

import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.domain.collect.CollectRun;
import modi.backend.ingestion.domain.collect.CollectRunRepository;

@Repository
@RequiredArgsConstructor
public class CollectRunRepositoryImpl implements CollectRunRepository {

	private final CollectRunJpaRepository jpaRepository;

	@Override
	public void openIfAbsent(LocalDate runDate) {
		if (!jpaRepository.existsById(runDate)) {
			jpaRepository.insertIfAbsent(runDate);
		}
	}

	@Override
	public Optional<CollectRun> findForUpdate(LocalDate runDate) {
		return jpaRepository.findForUpdate(runDate);
	}
}
