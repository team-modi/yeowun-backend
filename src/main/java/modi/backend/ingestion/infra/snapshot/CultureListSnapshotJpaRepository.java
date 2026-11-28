package modi.backend.ingestion.infra.snapshot;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import modi.backend.ingestion.domain.snapshot.CultureListSnapshot;

public interface CultureListSnapshotJpaRepository extends JpaRepository<CultureListSnapshot, Long> {

	Optional<CultureListSnapshot> findByExternalId(String externalId);
}
