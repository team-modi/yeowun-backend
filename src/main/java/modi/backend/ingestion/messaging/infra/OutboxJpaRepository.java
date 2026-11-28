package modi.backend.ingestion.messaging.infra;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import modi.backend.ingestion.messaging.OutboxMessage;

public interface OutboxJpaRepository extends JpaRepository<OutboxMessage, Long> {

	@Query(value = "select * from outbox where status = 'PENDING' order by id limit :limit for update skip locked",
			nativeQuery = true)
	List<OutboxMessage> claimPending(@Param("limit") int limit);

	@Modifying
	@Query(value = "delete from outbox where status = 'SENT' and sent_at < :cutoff limit :limit", nativeQuery = true)
	int deleteSentBefore(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
