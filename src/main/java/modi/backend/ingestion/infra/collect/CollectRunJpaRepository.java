package modi.backend.ingestion.infra.collect;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import modi.backend.ingestion.domain.collect.CollectRun;

public interface CollectRunJpaRepository extends JpaRepository<CollectRun, LocalDate> {

	@Modifying
	@Query(value = "insert into collect_run (run_date, status) values (:runDate, 'PENDING') "
			+ "on duplicate key update collect_run.run_date = collect_run.run_date", nativeQuery = true)
	void insertIfAbsent(@Param("runDate") LocalDate runDate);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select r from CollectRun r where r.runDate = :runDate")
	Optional<CollectRun> findForUpdate(@Param("runDate") LocalDate runDate);

	List<CollectRun> findAllByOrderByRunDateDesc(Pageable pageable);
}
