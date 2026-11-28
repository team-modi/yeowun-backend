package modi.backend.ingestion.infra.orchestration;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStep;
import modi.backend.ingestion.domain.orchestration.entity.IngestionStepId;
import modi.backend.ingestion.domain.step.StepType;

public interface IngestionStepJpaRepository extends JpaRepository<IngestionStep, IngestionStepId> {

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select s from IngestionStep s where s.externalId = :externalId")
	List<IngestionStep> findByExternalIdForUpdate(@Param("externalId") String externalId);

	List<IngestionStep> findByExternalId(String externalId);

	@Query("select count(s) from IngestionStep s where s.stepType = :stepType and s.status = modi.backend.ingestion.domain.orchestration.StepStatus.DISPATCHED")
	long countDispatched(@Param("stepType") StepType stepType);

	@Query(value = "select external_id from ingestion_step where status = :status and next_check_at <= :now "
			+ "order by next_check_at limit :limit", nativeQuery = true)
	List<String> findOverdueExternalIds(@Param("status") String status, @Param("now") LocalDateTime now,
			@Param("limit") int limit);

	@Query(value = "select external_id from ingestion_step where status = 'PENDING' and step_type = :stepType "
			+ "and next_check_at <= :now order by next_check_at limit :limit", nativeQuery = true)
	List<String> findAwaitingCapacityExternalIds(@Param("stepType") String stepType, @Param("now") LocalDateTime now,
			@Param("limit") int limit);

	List<IngestionStep> findByStatusOrderByUpdatedAtAscExternalIdAscStepTypeAsc(StepStatus status, Pageable pageable);

	@Query("select s.stepType, s.status, count(s) from IngestionStep s group by s.stepType, s.status")
	List<Object[]> countByStepAndStatus();
}
