package modi.backend.ingestion.infra.deadletter;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import modi.backend.ingestion.domain.deadletter.DeadLetter;
import modi.backend.ingestion.domain.deadletter.DeadLetterStatus;

public interface DeadLetterJpaRepository extends JpaRepository<DeadLetter, Long> {

	List<DeadLetter> findByStatusOrderById(DeadLetterStatus status, Pageable pageable);

	@Modifying
	@Query(value = "insert into dead_letter (event_id, kind, source_queue, external_id, step_type, reason, payload, "
			+ "status, created_at) values (:#{#d.eventId}, :#{#d.kind.name()}, :#{#d.sourceQueue}, :#{#d.externalId}, "
			+ ":#{#d.stepType}, :#{#d.reason}, :#{#d.payload}, :#{#d.status.name()}, :#{#d.createdAt}) "
			+ "on duplicate key update dead_letter.event_id = dead_letter.event_id", nativeQuery = true)
	int insertIfNew(@Param("d") DeadLetter deadLetter);

	long countByStatus(DeadLetterStatus status);

	boolean existsByEventId(String eventId);

	@Modifying
	@Query(value = "update dead_letter set status = 'REPROCESSED', reprocessed_at = :now "
			+ "where id = :id and status = 'OPEN'", nativeQuery = true)
	int close(@Param("id") long id, @Param("now") LocalDateTime now);
}
