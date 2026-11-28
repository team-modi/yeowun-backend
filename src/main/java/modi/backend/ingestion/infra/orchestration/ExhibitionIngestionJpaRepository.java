package modi.backend.ingestion.infra.orchestration;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import modi.backend.ingestion.domain.orchestration.entity.ExhibitionIngestion;

public interface ExhibitionIngestionJpaRepository extends JpaRepository<ExhibitionIngestion, String> {

	@Query(value = "select external_id from exhibition_ingestion where external_id = :externalId for update", nativeQuery = true)
	Optional<String> lock(@Param("externalId") String externalId);

	@Query(value = "select external_id from exhibition_ingestion where external_id = :externalId for update skip locked",
			nativeQuery = true)
	Optional<String> tryLock(@Param("externalId") String externalId);
}
